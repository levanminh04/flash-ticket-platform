# Logic Redis cache cho API đọc Payment

Code Payment trên `dev/son`, ngày 2026-11-29. Chỉ cache dữ liệu hiển thị cho client, không dùng cache để quyết định thanh toán, hoàn tiền hoặc chi trả.

Flow: Controller GET → PaymentReadCacheService → Redis; miss/lỗi Redis → service transaction cũ → DTO → ghi payload có TTL.

## 1. Bốn đường đọc, không đổi nguồn nghiệp vụ

| API | TTL | Khi miss | Khi hit |
| --- | --- | --- | --- |
| GET `/api/v1/orders/{orderId}/payment` | 2 giây | Primary, kiểm buyer | Key riêng theo buyer |
| GET `/api/v1/admin/refunds` | 10 giây | Replica, giữ state/page/size | PageResponse có item RefundAdminView |
| GET `/api/v1/admin/events/{eventId}/refund-progress` | 5 giây | Replica | Trả snapshot đã cache |
| GET `/api/v1/events/{eventId}/reconciliation` | 30 giây | Primary, kiểm owner | Kiểm owner hiện tại trên primary rồi trả snapshot |

Controller giữ route, role, DTO và HTTP no-store; chỉ bốn GET đổi delegate. POST, internal financial-summary, IPN và return vẫn gọi service cũ, không qua cache. [PaymentController](../src/main/java/com/flashticket/payment_service/controller/PaymentController.java:68), [RefundController](../src/main/java/com/flashticket/payment_service/controller/RefundController.java:40), [FinanceController](../src/main/java/com/flashticket/payment_service/controller/FinanceController.java:43).

**Theo mẫu Shop App:** dependency constructor qua Lombok như ProductController; property field `@Value` như JwtTokenUtil. Đã đối chiếu trực tiếp hai class mẫu; đây không phải khảo sát toàn bộ Shop App. Giữ Java21/Boot4 và DTO của Payment, không đổi về version hoặc kiểu dữ liệu của mẫu.

## 2. Giữ generation trước khi đọc DB

[PaymentReadCacheService](../src/main/java/com/flashticket/payment_service/service/PaymentReadCacheService.java:55):

```java
var generationKey = keyPrefix + "order:" + orderId + ":generation";
var generation = redisService.get(generationKey);
if (generation == null) {
  redisService.setIfAbsent(generationKey, UUID.randomUUID().toString());
  generation = redisService.get(generationKey);
}
```

Token thiếu thì khởi tạo UUID bằng SET NX và đọc lại token thắng cuộc; nếu vẫn thiếu thì chỉ đọc source, không refill. Payload key gồm generation và buyer/actor được mã hóa URL-safe Base64; Base64 chỉ biểu diễn key, không phải mã hóa bảo mật. Refund list thêm state/page/size, đối soát thêm scope ADMIN/ORGANIZER.

Miss giữ nguyên token đã đọc trước DB. Nếu writer đổi G1 sang G2 trong lúc request đang đọc, request cũ chỉ ghi vào G1, không làm bẩn payload G2. Generation không TTL; payload có TTL cố định, hit không gia hạn và giữ `asOf`. [RedisService](../src/main/java/com/flashticket/payment_service/redis/service/RedisService.java:13) chỉ bọc năm thao tác chuỗi cần dùng; không scan/xóa toàn Redis.

**Khác Shop App:** thêm cache-aside và generation cho các đường đọc này thay vì CRUD trực tiếp như luồng mẫu đã đối chiếu; không tạo interface cache, cache DTO hoặc helper get-or-load generic.

## 3. Không để catch cache nuốt lỗi nghiệp vụ

[Miss payment](../src/main/java/com/flashticket/payment_service/service/PaymentReadCacheService.java:83):

```java
var response = paymentService.getPayment(orderId, null, buyerSubject);
if (dataKey != null) {
  try {
    redisService.set(dataKey, jsonMapper.writeValueAsString(response), paymentStatusTtl);
  } catch (DataAccessException | JacksonException ex) {
    log.warn("Payment status cache write unavailable: {}", ex.getClass().getSimpleName());
  }
}
```

Service source chạy qua Spring proxy và nằm ngoài catch Redis/Jackson: lỗi DB, buyer hoặc nghiệp vụ vẫn trả theo hợp đồng cũ. Read/delete Redis lỗi thì bỏ refill; serialize/SET lỗi không làm mất response DB thành công. JSON hỏng hoặc literal null chỉ xóa payload lỗi, không xóa generation. TTL ≤ 0 tắt namespace; payment có `requestId != null` bypass Redis, không coi requestId là HTTP Idempotency-Key.

**Khác Shop App:** Jackson3 ánh xạ DTO trực tiếp; [refund page](../src/main/java/com/flashticket/payment_service/service/PaymentReadCacheService.java:127) dùng JavaType tham số hóa để item không biến thành map. Không thêm serializer hoặc DTO cache riêng.

## 4. Đối soát hit vẫn kiểm quyền trên primary

[Nhánh hit](../src/main/java/com/flashticket/payment_service/service/PaymentReadCacheService.java:240):

```java
if (cached != null) {
  // Owner có thể đổi bởi finance-configured; lỗi guard không được trả payload cũ.
  financeService.checkReconciliationAccess(eventId, actorSubject, admin);
  return cached;
}
```

[Guard](../src/main/java/com/flashticket/payment_service/service/impl/FinanceServiceImpl.java:117) chạy `@Transactional` không readOnly nên router hiện có chọn primary: `finance.findById`, kiểm fee configuration và owner; không aggregate/ghi/khóa thêm. Vì finance-configured có thể đổi organizer, chỉ tách actor key chưa đủ: owner cũ phải bị 404 cả khi invalidation thất bại và payload cũ vẫn còn. Lỗi guard nằm ngoài catch cache, kể cả lỗi DB.

**Khác Shop App:** owner guard trên mỗi cache hit phục vụ luồng đổi owner đang được hỗ trợ, không phải validation dự phòng hoặc viết lại truy vấn báo cáo. Một SELECT primary trên hit là chủ ý.

## 5. Writer phát event trong TX, listener đổi token sau commit

[Listener payment](../src/main/java/com/flashticket/payment_service/service/PaymentReadCacheService.java:256):

```java
@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
public void invalidatePaymentCaches(PaymentChangedEvent event) {
  if (paymentStatusTtl.isPositive())
    invalidateGeneration(keyPrefix + "order:" + event.getOrderId() + ":generation");
  if (reconciliationTtl.isPositive())
    invalidateGeneration(
        keyPrefix + "event:" + event.getEventId() + ":reconciliation:generation");
}
```

| Event | Đường ghi chính | Namespace đổi generation |
| --- | --- | --- |
| PaymentChangedEvent | Attempt create/IPN, confirmation ACCEPTED | Order payment + event reconciliation |
| RefundChangedEvent | ensureRefund mới, retry FAILED, completeRefund | Order payment + mọi refund-list page + refund-progress + reconciliation |
| EventPaymentChangedEvent | Finance configuration, cancellation/selection, confirm/payout | Refund-progress + reconciliation |

Writer chỉ publish tại mutation, giữ replay/no-op guards và transaction/locks cũ. `save` chưa phải commit: rollback hoặc publish ngoài TX không chạy listener. Helper [invalidateGeneration](../src/main/java/com/flashticket/payment_service/service/PaymentReadCacheService.java:288) bắt lỗi riêng mỗi target để key lỗi không bỏ các key còn lại. Không đổi MANUAL ACK; lỗi Redis đã bắt không biến DB commit thành failure/negative ACK.

**Khác Shop App:** ApplicationEventPublisher/AFTER_COMMIT là cơ chế bổ sung được duyệt, không phải outbox/broker event. Callback không bền khi process crash; không có retry bền hoặc chống stampede.

## 6. Kiểm chứng và giới hạn

Full Maven `verify` trên Temurin21.0.13: **223 tests pass** (155 unit + 68 integration), 0 failures/errors/skipped; Spotless pass, SpotBugs0. Fixture disposable có Redis thật, PostgreSQL primary/standby và Rabbit; unit dùng Mockito, IT dùng Testcontainers/spy — các cơ chế test này khác mẫu Shop App đã đối chiếu. Final review là tự rà của tác giả, chưa độc lập.

SELECT/request cache tắt → warm hit: payment16→0, refund-list1→0, refund-progress5→0, reconciliation6→1. Số local có SQL witness overhead, không phải production SLO. Replica lag vẫn có thể refill dữ liệu cũ vào generation mới; thời điểm event kết thúc có thể chỉ phản ánh sau TTL nếu không có write; metadata không TTL có thể tích lũy. TTL tính từ SET, không phải trần độ cũ từ DB commit.

Biến env, cách chạy test, số đo và cách tắt bốn TTL: [TESTING.md](../TESTING.md). Redis health không tham gia readiness; chưa kiểm app/Redis/Eureka live, rollout hoặc tải production. Không sửa env/Secret thật hoặc topology trong phần triển khai local.
