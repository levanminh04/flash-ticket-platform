# Logic Redis cache danh sách vé

Code Ticket trên nhánh `dev/son`, ngày 29/11/2026. Chỉ cache
`GET /api/v1/orders/{orderId}/tickets`; QR JSON/PNG vẫn `no-store`.
Flow: JWT subject → cache buyer/order → miss gọi service đọc replica → DTO → Redis TTL10s.

## 1. Entry point và transaction

[TicketApiController.java:29](../src/main/java/com/flashticket/ticket_service/web/TicketApiController.java#L29)
chuyển list sang `TicketListCacheService`; các API khác vẫn gọi `TicketOperations`.
Dependency qua constructor; cấu hình `@Value` trên field theo hình dạng
`OrderService`/`JwtTokenUtil` của Shop App đã đối chiếu, không đổi version/framework Ticket.

[TicketListCacheService.java:38](../src/main/java/com/flashticket/ticket_service/application/TicketListCacheService.java#L38):

```java
if (buyerSubject == null
    || buyerSubject.isBlank()
    || cacheTtl.isZero()
    || cacheTtl.isNegative()
    || TransactionSynchronizationManager.isActualTransactionActive()) {
  return operations.listTickets(orderId, buyerSubject);
}
```

TTL không dương, thiếu identity hoặc đang có outer transaction thì bypass Redis.
Không dùng cache để đọc/ghi dữ liệu chưa commit. Khi miss, gọi service proxy hiện có:
owner/completeness vẫn kiểm trong `readOnly + REPEATABLE_READ`, routing sang replica.
Hit không mở transaction DB và không kiểm owner lại bằng SQL; key lấy subject JWT
đã xác thực, dựa trên nghiệp vụ hiện tại không chuyển chủ sở hữu vé.
**Khác Shop App:** thêm cache-aside trước service; không viết lại SQL cũ thành ORM.

## 2. Key, payload và reader chạy đồng thời với invalidation

[TicketListCacheService.java:47](../src/main/java/com/flashticket/ticket_service/application/TicketListCacheService.java#L47):

```text
buyerKey = prefix + Base64URLWithoutPadding(UTF8(subject))
generation = buyerKey + ":generation"                 # UUID, không TTL
payload = buyerKey + ":data:" + generation + ":order:" + orderId
```

Prefix mặc định `flash-ticket:dev:ticket:buyer-tickets:v1:`; đặt prefix riêng từng môi trường.
Thiếu generation → `SET NX` UUID rồi đọc lại token thắng cuộc, không dùng token tự đoán.
Payload là JSON `TicketViews.TicketList` hiện có, không chứa QR/ciphertext/email.
PENDING/FAILED thành công cũng cache; null hoặc exception nghiệp vụ không cache.
Base64 chỉ encode key, không mã hóa danh tính; không log key/subject/payload.

[TicketListCacheService.java:83](../src/main/java/com/flashticket/ticket_service/application/TicketListCacheService.java#L83):

```java
var tickets = operations.listTickets(orderId, buyerSubject);
if (dataKey != null && tickets != null) {
  try {
    // Reader cũ chỉ ghi generation lấy trước DB, không nạp lại namespace mới sau invalidate.
    redisService.set(dataKey, jsonMapper.writeValueAsString(tickets), cacheTtl);
  } // Đoạn trích rút gọn, catch được mô tả ở mục lỗi.
}
```

Key được giữ từ trước khi đọc DB. Nếu writer đổi generation trong lúc reader đọc,
reader chỉ ghi namespace cũ; không ghi snapshot cũ vào generation mới.
Payload TTL10s cố định, hit không gia hạn; không scan/xóa hàng loạt key.
**Khác Shop App:** generation UUID chống late-reader repopulation, JSON dùng Jackson3
và reuse response record của Ticket thay vì tạo DTO/Lombok mới chỉ để cache.

## 3. Invalidation chỉ sau commit

[TicketListCacheService.java:97](../src/main/java/com/flashticket/ticket_service/application/TicketListCacheService.java#L97):

```java
@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = false)
public void invalidateBuyerTicketsCache(BuyerTicketsChangedEvent event) {
```

Callback đồng bộ đổi generation buyer thành UUID mới, không TTL. Rollback hoặc publish
ngoài transaction không chạy listener; Redis lỗi được catch vì DB đã commit.
**Khác Shop App:** Spring transaction-bound event thay vì xóa cache trực tiếp trước commit.
Không Redis transaction/async/CDC hoặc durable invalidation outbox.

| Luồng trong [TicketService](../src/main/java/com/flashticket/ticket_service/application/TicketService.java) | Khi publish trong transaction |
| --- | --- |
| `issue`, dòng 293 | PENDING chuyển COMPLETED/FAILED; replay terminal không invalidate |
| `checkIn`, dòng 600 | UPDATE VALID→USED thực sự đổi một row; dùng holder, không organizer |
| `voidCancelled`, dòng 667 | Publish một lần mỗi holder khác nhau trong batch; trả số vé đổi |

VOID giữ UPDATE/locks/SKIP LOCKED/batch cũ, thêm `RETURNING holder_subject` để không query
owner riêng. **Khác Shop App:** ngoại lệ PostgreSQL JDBC/RETURNING đã duyệt, không JPQL.
Inbox/outbox và các guard nghiệp vụ tiếp tục theo transaction cũ.

## 4. Lỗi và vận hành

Redis GET/init/delete lỗi → đọc DB một lần, không thử SET thêm trong request đó.
JSON hỏng/null → xóa đúng payload rồi đọc DB, giữ generation.
SET/serialize lỗi → vẫn trả DTO DB; lỗi DB/owner/counts không bị catch thành cache miss.
Listener Redis lỗi → giữ kết quả nghiệp vụ đã commit. Log chỉ operation và error type.

[application.yaml:59](../src/main/resources/application.yaml#L59) dùng Boot Redis auto-config,
connect/command timeout200ms từng operation; tổng request không được bảo đảm tối đa200ms.
Redis health contributor tắt vì cache tùy chọn, writer health cũ giữ nguyên.
Env template [.env.example](../.env.example) có REDIS_HOST/PORT/PASSWORD và TTL/prefix;
phải cấp env runtime trước rollout. TTL0 tắt cache/listener, không chữa thiếu config startup.
Replica lag/crash trước listener/invalidation lỗi có thể trả dữ liệu cũ; TTL10s không là
SLA độ cũ tính từ commit. Chưa có chống stampede hoặc cleanup generation không TTL.

## 5. Kiểm chứng và giới hạn

- JDK21 full fast `verify`: **250 tests**, 0 failures/errors/skips.
- Combined `TicketPostgresIT,TicketReadWriteRoutingIT,TicketSagaBrokerIT,TicketRedisCacheIT`:
  **48 tests mỗi lượt**, hai JVM mới liên tiếp trên cùng fixture, 0 failures/errors/skips.
- Cả ba lượt BUILD SUCCESS, Spotless124 files clean, SpotBugs0 finding/error.
- DB test reset riêng schema một lần/JVM để chạy lại không trùng domain. Redis functional
  client dùng2s + PING; production/config test và client outage vẫn200ms. Test này không
  chứng minh production200ms ổn định; đã từng quan sát timeout/fallback với budget đó.
- Sample100call chỉ chứng minh mock business calls100→0 khi warm, không là throughput/p95
  HTTP hoặc DB thật. User đã bỏ benchmark; không thêm method benchmark đã đề xuất.
- Fixture local/credentials đã dọn. Chưa push/deploy; không dùng kết quả local làm proof live.

Xem [TESTING.md](../TESTING.md) để đối chiếu kết quả và lịch sử lỗi đã sửa.
