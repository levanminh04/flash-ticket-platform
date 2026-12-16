# Bàn giao tối ưu throughput Docker local

Ngày bàn giao: 16/12/2026. Phạm vi: kịch bản tải hỗn hợp hiện có của Flash Ticket, chạy Docker local; review cả API được phát tải và tác vụ nền của các luồng khác.

Luồng đo: **GET qua Gateway + tạo Order mới → tạo Payment → checkout VNPay mock → IPN có chữ ký → Booking chấp nhận → Ticket phát vé → Booking COMPLETED**.

**Kết quả cao nhất đã xác nhận: 430,033 GET thành công/s + 43,003 đơn COMPLETED/s đồng thời trong steady 300 giây, không lỗi/drop; khoảng 2,15× baseline 200,017 GET/s + 19,992 COMPLETED/s.** Mốc 440/44 dài bị drop nên không chọn làm mức ổn định. Đây là ngưỡng cao nhất trong các mốc đã thử, không phải cực đại tuyệt đối hoặc dự báo capacity AWS.

## 1. Mã đã bàn giao và cách đọc kết quả

- Commit code: [`89a093d`](https://github.com/levanminh04/flash-ticket-platform/commit/89a093d4b896e40cc8b9f2d3f42daa8c916cac16), gồm 40 file của task.
- Commit gộp nhánh: [`9a2616f`](https://github.com/levanminh04/flash-ticket-platform/commit/9a2616fa643198885e7d7b4c762b906f6f5e7f11), đã push `dev/son`, giữ các manifest datastore mới có trên nhánh đích.
- Baseline source: `6b7dd0b38d3eb43e7f02db4c2c0e72a8a756da27`. Các phép đo thực hiện trên worktree trước khi commit; không chạy lại capacity sau push. Merge không sửa code ứng dụng so với commit tối ưu.
- [CI của commit `9a2616f`](https://github.com/levanminh04/flash-ticket-platform/actions/runs/49682966461) đã success: Maven package cho 5 module thay đổi, CodeQL compile/analyze và kiểm tra deploy scripts/schema. Bước Maven ghi rõ **Package without tests**; CI xanh không thay kết quả broad suite/SpotBugs local còn lỗi ở mục 5 và không chứng minh đã deploy.

Code đã push gồm tối ưu Java, dependency, test hiện có, canonical SQL/index và hỗ trợ mock. Các giá trị JVM, pool, poll, route cache Gateway, PostgreSQL và VU dưới đây thuộc **profile benchmark local**, không tự trở thành default production chỉ nhờ push code. Env thật, JWT, fixture và raw log không được commit.

Các mốc là quá trình tìm cấu hình bằng chứng, gồm cả thử nghiệm thất bại. Không lấy chênh lệch giữa hai lượt khác trạng thái cache/dữ liệu để khẳng định riêng một thay đổi tạo ra hệ số tăng tốc.

## 2. Điều kiện đo và tiêu chí đạt

| Thành phần | Điều kiện |
| --- | --- |
| Phần cứng | Docker VM 12 logical CPU, khoảng 7,435 GiB RAM; giữ nguyên ở kết quả cuối |
| Bộ phát tải | k6 1.7.1 trong Docker; 501 buyer phát tải và 2 buyer phục vụ GET |
| GET mix | Event 75%, Booking availability 10%, User organizers 5%, Ticket buyer 5%, Payment status 5% |
| Lượt mua | Order mới, QUANTITY, một vé/đơn; không thay bằng Payment replay |
| Thời gian | Ramp start 20s, ramp up 60s, steady ngắn 120s hoặc dài 300s, ramp down 30s; một số warm/probe dùng 60s và được ghi riêng |
| DB | PostgreSQL 16; Booking/Payment/Ticket primary gom một process, logical reader riêng; Event primary riêng |
| Bảo vệ dữ liệu | Giữ fsync, synchronous_commit, full_page_writes ON; giữ unique/FK, lock, transaction, idempotency/inbox, lease/attempt fencing và publisher confirm |
| Pass capacity | Không lỗi read/booking/payment/checkout; không drop toàn lượt; đủ tốc độ nghiệp vụ, backlog hữu hạn, đúng tiền/vé/tồn kho và reader |

GET/s tính bằng số request thành công trong steady chia số giây steady. COMPLETED/s lấy timestamp nghiệp vụ trong DB trong cùng cửa sổ, có thể gồm đơn bắt đầu ở ramp. API tạo Order/link Payment không giữ VU chờ phát vé; độ trễ hoàn tất và backlog được báo riêng. Việc toàn bộ đơn hoàn tất **sau drain** chứng minh correctness của cohort, không thay cho tốc độ xử lý ổn định trong steady.

## 3. Các mốc tối ưu

### Mốc 0 — Chốt baseline và tìm nơi tiêu tốn tài nguyên

Baseline `fullfetch-origin200/20` đạt **200,017 GET/s + 19,992 COMPLETED/s**, 0 lỗi/drop, 3.524 checkout đúng tiền/vé. Đây là mốc so sánh 2×, không phải tuyên bố đã tìm được cực đại của bản gốc.

Review tĩnh thu 146 khai báo mapping/listener/scheduler: Event 42, Booking 30, Payment 25, User 24, Ticket 19, Assistant 6. Các API ngoài mix như Organizer/Admin CRUD, cancel/refund, reconciliation/payout, statistics, check-in, profile/media được rà tác động nền; không phát tải hoặc E2E toàn bộ 146 khai báo. Chỉ mua 40/s từng đạt 39,908 COMPLETED/s, còn đọc 400 + mua 1/s cũng đạt; khó khăn xuất hiện khi hai loại tải dùng chung tài nguyên.

### Mốc 1 — Giảm query nền và cache invalidation không cần thiết

Giãn khoảng poll của tác vụ không nằm trong đường mua thành công: Booking event cancellation 20s, Payment refund 20s, Event outbox 20s/cache invalidation 2s. Giữ business relay Booking/Payment/Ticket 100ms, tối đa 4 wave, drain budget 200ms; không tắt các outbox cần cho thanh toán/phát vé. Đây là poll/fixed delay, không phải mọi worker đều dùng cron expression.

Trong profile, buyer-order/Payment/Ticket cache TTL 0 đi thẳng DB; guard đã có ở từng service được tận dụng. Bổ sung guard cho hai service cache Booking để không ghi job đổi namespace khi cache đã tắt: [AvailabilityCacheService](../../../services/booking-service/src/main/java/com/flashticket/booking_service/availability/service/AvailabilityCacheService.java), [BuyerOrdersCacheService](../../../services/booking-service/src/main/java/com/flashticket/booking_service/order/service/BuyerOrdersCacheService.java).

```java
if (cacheTtl.isZero() || cacheTtl.isNegative()) return;
```

Job invalidation của cache đang bật vẫn đi cùng transaction nghiệp vụ; business outbox không bị bỏ. **Khác mẫu Shop App đã đối chiếu:** luồng Flash Ticket có invalidation outbox để chịu lỗi Redis và commit/rollback cùng dữ liệu; đây không phải CRUD chỉ gọi `save()` rồi kết thúc.

### Mốc 2 — Giảm dirty-check và flush dư trong Booking

Đánh dấu record [PurchaseSnapshot](../../../services/booking-service/src/main/java/com/flashticket/booking_service/dto/snapshot/PurchaseSnapshot.java) bất biến bằng Hibernate `@Immutable` sau khi đối chiếu các thành phần con. Order vẫn có thể nhận snapshot mới tại bước freeze; không biến cả entity Order thành bất biến.

Ở [OrderServiceImpl.createOrder](../../../services/booking-service/src/main/java/com/flashticket/booking_service/order/service/impl/OrderServiceImpl.java#L2155), QUANTITY dùng `save()` trước bước reserve để gom flush Order/items, purchase limit và receipt. Luồng inventory hiện có vẫn bảo đảm thứ tự SQL/FK; mode khác giữ `saveAndFlush()`.

```java
order =
    selection instanceof OrderSelection.QuantitySelection
        ? orderRepository.save(order)
        : orderRepository.saveAndFlush(order);
```

Không bỏ deadline, buyer limit, reservation hoặc rollback. Thử giảm còn một INSERT Order đã bị loại, không nằm trong bản giữ lại. **Khác Shop App:** điều chỉnh này phụ thuộc thứ tự flush/khóa của luồng giữ vé; `save()` không đồng nghĩa đã commit hoặc đã an toàn để gửi message.

### Mốc 3 — Giảm decode lặp và gom cache miss Event

[EventPublicCacheService](../../../services/event-service/src/main/java/com/flashticket/event_service/application/EventPublicCacheService.java) giữ cache DTO đã decode bằng Caffeine, weight tối đa 4 MiB, expire-after-access 30s. Chỉ tái sử dụng DTO khi Redis vừa trả đúng JSON; Redis miss/lỗi không được phục vụ từ L1. Giới hạn weight là ước lượng, không phải giới hạn RSS JVM.

Các request list/home miss cùng key và generation dùng chung `CompletableFuture`; lần đọc đầu thực hiện DB, các lần sau đợi kết quả. Future được xóa trong `finally`, lỗi không được giữ làm cache. Double-check Redis trước truy vấn DB tránh request sau đọc lại khi request trước vừa SET xong.

Đồng thời tái sử dụng Pattern ở [EventContext](../../../services/event-service/src/main/java/com/flashticket/event_service/observability/EventContext.java) và bật compression trong env local. Mốc singleflight 400/40 chỉ đạt 260,675 GET/s, 33,842 COMPLETED/s, 2.882 drop và còn lỗi; sau gzip đạt 378,725 GET/s, 26,017 COMPLETED/s, 2.656 drop. **Chưa đạt mục tiêu**, dù các chi phí decode/network đã được xử lý.

**Khác Shop App:** cache chia sẻ kết quả đồng thời và generation Redis là cơ chế bổ sung cho fan-in đọc lớn; không phải lớp service/repository CRUD thông thường. Không thêm interface hay framework storage mới.

### Mốc 4 — Cache response public ở Gateway, giữ đúng security/correlation

Thêm dependency cache/Caffeine để dùng filter chuẩn `LocalResponseCache`. Profile chỉ áp cache 1s/16 MiB cho GET Event public; global cache false. Không áp cho availability, Payment/IPN, dữ liệu cá nhân, Organizer/Admin. Security WebFilter vẫn kiểm JWT trước route cache.

[CorrelationIdFilter](../../../infrastructure/api-gateway/src/main/java/com/flashticket/api_gateway/web/CorrelationIdFilter.java) phân biệt cache hit với response upstream qua attribute của Gateway. Cache hit trả request/correlation ID hiện tại; cache miss/error giữ correlation backend, kể cả body lỗi. Không phát lại ID đã cache từ request khác.

Mốc edge-cache 400/40: **398,450 GET/s + 33,967 COMPLETED/s**, 0 lỗi API nhưng 226 drop, nên chưa pass. Probe đã kiểm gzip/identity cùng JSON, ID riêng từng request, hết TTL gọi upstream, JWT sai 401 và owner/other/anonymous 200/404/401.

### Mốc 5 — Giảm allocation/CPU trong Payment

- [ContractCodec](../../../services/payment-service/src/main/java/com/flashticket/payment_service/dto/common/ContractCodec.java): tái sử dụng regex và metadata `RecordComponent[]`; vẫn kiểm từng giá trị/quan hệ dữ liệu.
- [WireMoneyValidator](../../../services/payment-service/src/main/java/com/flashticket/payment_service/dto/common/WireMoneyValidator.java), [WireVersionValidator](../../../services/payment-service/src/main/java/com/flashticket/payment_service/dto/common/WireVersionValidator.java): Pattern bất biến, Matcher riêng; giữ canonical, positive/allowZero và bigint range.
- [VNPayUtil](../../../services/payment-service/src/main/java/com/flashticket/payment_service/util/VNPayUtil.java): dùng `HexFormat` thay vòng lặp `String.format`, tái sử dụng giá trị URL-encode; giữ nguyên chuỗi ký/HMAC.
- [PaymentWorker](../../../services/payment-service/src/main/java/com/flashticket/payment_service/worker/PaymentWorker.java): cho phép giới hạn wave tới 100 thay 32, default 16 không đổi; giữ lease, confirm, retry và finalize.

Mốc payment-hex 400/40 đạt 391,258 GET/s + 22,858 COMPLETED/s, 1.169 drop; không kết luận micro-optimization này tự giải quyết throughput. Các guard chữ ký và tamper được kiểm bằng test hiện có.

### Mốc 6 — Dùng UUIDv7 cho ID mới sau khi đo I/O index

Snapshot chẩn đoán có INSERT Charge khoảng 12,73ms/call và INSERT Ticket 11,09ms/call, phần đáng kể là block read. Giữ mọi constraint, chỉ dùng `uuid-creator 6.1.1`/`UuidCreator.getTimeOrderedEpoch()` cho ID mới đã chọn trong [Charge](../../../services/payment-service/src/main/java/com/flashticket/payment_service/entity/Charge.java), [PaymentService](../../../services/payment-service/src/main/java/com/flashticket/payment_service/service/PaymentService.java), [PaymentSagaServiceImpl](../../../services/payment-service/src/main/java/com/flashticket/payment_service/service/impl/PaymentSagaServiceImpl.java) và [TicketService](../../../services/ticket-service/src/main/java/com/flashticket/ticket_service/application/TicketService.java).

Không rewrite UUID lịch sử; UUIDv4 cũ vẫn hợp lệ. Không đổi QR entropy/nonce/mã hóa. Booking đã dùng UUIDv7 ở mã nền nên không nhận đó là tối ưu mới của task. Đây là dependency/cách sinh ID khác mẫu `Long` của luồng Shop App đã đọc, nhằm giảm tính ngẫu nhiên của key chèn B-tree.

Mốc UUIDv7 400/40 đạt 378,275 GET/s + 32,450 COMPLETED/s, 2.782 drop. INSERT Ticket từng giảm còn 2,99ms/call trong snapshot sau, nhưng hai phép đo khác điều kiện JFR/warm; không quy thành hệ số capacity riêng.

### Mốc 7 — Thêm index đúng cho finalize outbox

Payment finalize có khoảng 2,599 triệu shared-buffer hit/19.800 message; Booking sau đó lộ cùng dạng vấn đề. Query theo message_id lại đi qua index pending có cột đầu khác, dẫn tới đọc nhiều buffer.

Thêm partial index `outbox_unpublished_message_idx(message_id) WHERE published_at IS NULL` cho Booking/Payment, đồng bộ canonical [20-booking.sql](../../../docs/architecture/data/postgres/20-booking.sql) và [30-payment.sql](../../../docs/architecture/data/postgres/30-payment.sql). Không drop index cũ hoặc unique/FK. Probe rollback Payment giảm 3.996→603 buffer hit.

Mốc chỉ index Payment 400/40 không lỗi/drop, nhưng **38,675 COMPLETED/s** vẫn chưa đủ. Mốc hai index sau khôi phục mock, steady 300s, đạt 400,003 GET/s + 39,927 COMPLETED/s nhưng còn **6 drop**, nên vẫn không pass. Đối soát 14.024 checkout đúng sau drain không xóa được failure capacity.

### Mốc 8 — Dùng CTID của tuple vừa khóa để tránh scan lặp

Probe batch 32 trong 200 pending cho thấy planner ước lượng thấp và UPDATE quét pending lặp 32 lần. Chỉ thêm array ID không giải quyết được plan. Sửa body query `markPublishedClaims` hiện có tại [Booking repository](../../../services/booking-service/src/main/java/com/flashticket/booking_service/messaging/repository/OutboxMessageRepository.java) và [Payment repository](../../../services/payment-service/src/main/java/com/flashticket/payment_service/repository/OutboxMessageRepository.java): CTE khóa row lấy thêm `m.ctid AS row_tid`, UPDATE bằng tuple đó trong **cùng statement**.

```sql
WHERE m.ctid=l.row_tid AND m.message_id=l.message_id AND m.message_id=c.id
  AND m.attempts=c.attempts AND m.published_at IS NULL
```

Probe Booking giảm 3.463→462 buffer hit, 4,283→1,188ms; Payment 3.613→685 hit, 8,865→3,680ms; plan dùng TidScan. Giữ thứ tự khóa, message ID, attempts/published-null và publisher confirm; stale attempt không được đánh dấu published. Không lưu CTID hoặc đưa nó lên message.

**Khác Shop App:** native PostgreSQL/CTID và CTE khóa là ngoại lệ phụ thuộc DB cho batch finalize đã có; không thay toàn bộ repository bằng JDBC và không dùng CTID làm định danh bền vững. Probe plan là bằng chứng giảm việc trong query, không tự chứng minh đạt 2× ở luồng mua.

### Mốc 9 — Khôi phục sau Docker gián đoạn, loại cấu hình không hiệu quả

Có lượt đo bị Docker EOF, thiếu summary hoàn tất; không dùng làm capacity. Sau reset phải dựng lại benchmark, kiểm WAL recovery, phục hồi mock/reader và đối soát lại. Redis AOF được sao lưu trước khi repair; không sửa volume demo. Dữ liệu cohort bị gián đoạn có đơn EXPIRED/refund được báo đúng trạng thái, không sửa thành COMPLETED để làm đẹp kết quả.

Profile autovacuum phục hồi từng lấy nhầm nhánh của thử nghiệm đã loại; đã sửa lại 6 outbox primary/reader về reloptions mặc định và khôi phục WAL LZ4. Reader commit_delay thực tế 0µs, không phải 2.000µs như ghi chú cũ. Một lần Gateway healthy routing không theo kịp backend đã cần recreate Gateway/mock trong môi trường benchmark; health UP đơn lẻ không thay kiểm HTTP/full-flow.

| Thử nghiệm không giữ | Kết quả tiêu biểu | Kết luận/hoàn nguyên |
| --- | --- | --- |
| Tăng primary lên 2.560 MiB | 400/40: 337,892 GET/s, 20,275 COMPLETED/s, 7.435 drop và lỗi | Trả primary/reader 1152/384 MiB; tăng RAM cục bộ không giải quyết tranh chấp toàn VM |
| k6 native Windows | 400/40: 369,825 GET/s, 16,883 COMPLETED/s, 2.034 drop | Trả generator về Docker; tách placement không được tính là source gain |
| commit_delay 5ms | Warm 200/20 còn 432 drop, dừng trước 400/40 | Trả primary 2ms, reader 0; không tắt durability |
| Availability TTL 0 | 400/40: 273,783 GET/s, 15,842 COMPLETED/s, 17.113 drop; cache-job delta thực sự 0 | Trả TTL 2s; ít job hơn không đồng nghĩa tốt hơn khi DB đọc chịu thêm tải |
| Autovacuum outbox 1%/threshold riêng | 450/45: 333,925 GET/s, 22,967 COMPLETED/s, 9.876 drop và lỗi | RESET reloptions; không giữ thay đổi này |
| RAM 2048/768 + VU 512/128 | 400/40 dài: 395,253 GET/s, 39,433 COMPLETED/s, 1.584 drop, một lỗi Payment | Trả RAM 1152/384 và VU 256/80 tại mốc đó; VU cuối 288/112 là thử nghiệm khác về sau |
| Tăng consumer, thay GC/tắt swap hàng loạt | Không tạo được mức hỗn hợp đủ ổn định | Giữ cấu hình từng service theo profile cuối; không coi mọi thử nghiệm là tối ưu |

Mock được bổ sung `VNPAY_MOCK_BIND_HOST` để có thể bind 0.0.0.0 **bên trong Docker**, trong khi host chỉ publish 127.0.0.1:18091; callback local, signed IPN và checkout async 202 giữ nguyên. Hai negative bind guard và full-flow host smoke đã pass. Source: [vnpay-mock.mjs](../../../tests/load/vnpay-mock.mjs), hướng dẫn [tests/load/README.md](../../../tests/load/README.md).

### Mốc 10 — Tìm Full GC User và vượt mục tiêu 400/40

Sau hoàn nguyên, các mốc 300/30, 350/35 và 375/37 ngắn qua, nhưng 375/37 dài gặp 299 GET error đều ở route User organizers, 285 drop; toàn bộ đơn mua vẫn đúng. hsperf ghi nhận Serial Full GC User kéo dài 11,0636s gần giai đoạn sự cố; không có restart/OOM và Eureka chỉ một instance đúng. Tương quan thời gian có giới hạn, không coi đây là nguyên nhân của mọi failure trước đó.

Chỉ đổi User sang `-XX:+UseG1GC`, giữ image/heap 320 MiB/container 640 MiB. Bài 375/37 dài sau đó đạt 375,023 GET/s + 37 COMPLETED/s, 0 lỗi/drop, 12.989 checkout đúng; bài 400/40 dài đạt **400,03 GET/s + 39,987 COMPLETED/s**, 0 lỗi/drop, 14.024 checkout đúng. User không Full GC ở các lượt này.

Controller lượt 400/40 từng timeout vì Rabbit Management API giữ số cũ 6 unacked; `rabbitmqctl list_queues` và `list_channels` trực tiếp đều 0. Không purge/restart/ACK thủ công. Giữ lỗi controller trong lịch sử, chạy lại guard độc lập đầy đủ; helper sau đó dùng broker trực tiếp khi quiescent, vẫn dùng Management API lấy mẫu khi đang đo.

### Mốc 11 — Cấp sẵn VU rồi xác nhận ngưỡng 430/43

440/44 trên VU 256/80 có 109 drop; k6 phải tăng số VU cấp phát 336→355 giữa lượt. Theo cơ chế arrival-rate của k6, khởi tạo VU động có thể gây thêm CPU/RAM. Chỉ đổi cấp sẵn thành **288 đọc/112 mua**, giữ max 1280/500; `k6 inspect` xác nhận các option khác giữ nguyên, runner SHA-256 không đổi.

| Mốc trên profile cuối | Steady | GET OK/s | COMPLETED/s | Drop | Kết luận |
| --- | ---: | ---: | ---: | ---: | --- |
| 440/44 ngắn | 120s | 440,050 | 44,000 | 0 | Qua lượt ngắn, chưa xác nhận dài |
| 460/46 ngắn | 120s | 459,575 | 45,925 | 55 | Không đạt |
| 450/45 ngắn | 120s | 449,642 | 44,400 | 48 | Không đạt cả zero-drop lẫn guard business 99% target |
| 440/44 dài | 300s | 439,537 | 43,937 | 147 | Không chọn mức 440 |
| **430/43 dài** | **300s** | **430,033** | **43,003** | **0** | **Mức cao nhất đã xác nhận** |

Các lượt trong bảng không lỗi API; những lượt có drop vẫn fail. Việc tăng preallocated VU là tuning bộ phát tải, không quy thành lợi ích riêng của code ứng dụng. Ngưỡng đã khoanh với bước 10 GET/s + 1 mua/s, không thử vô hạn để khẳng định cực đại tuyệt đối.

## 4. Profile cuối cần giữ khi chạy lại

| Nhóm | Giá trị cuối ở local |
| --- | --- |
| JVM | Gateway heap 512 MiB/container 896 MiB; Booking/Payment/Ticket/Event/User heap 320 MiB/container 640 MiB; swap tối đa 2× memory |
| GC | Gateway/Booking/Payment/Event/User có G1GC trong env; Ticket không thêm cờ GC ở profile cuối |
| Write/read pool | Booking 16/2, Payment 18/2, Ticket 9/2; Event 1/4, User 5/2 |
| Consumer | Booking accept/result 4/4; Payment completed/decision/issuance 3/4/4; Ticket issuance 4 |
| Booking cache | `BOOKING_AVAILABILITY_CACHE_TTL=PT2S`, `BOOKING_BUYER_ORDERS_CACHE_TTL=PT0S` |
| Payment cache | Status, refund-list, refund-progress, reconciliation TTL đều PT0S |
| Ticket cache | `TICKET_BUYER_TICKETS_CACHE_TTL=PT0S` |
| Poll ngoài nhánh mua | `BOOKING_EVENT_CANCELLATION_POLL_INTERVAL=PT20S`, `PAYMENT_REFUND_POLL_DELAY=20000`, `EVENT_OUTBOX_POLL_DELAY=20s`, `EVENT_CACHE_INVALIDATION_POLL_INTERVAL=PT2S` |
| Business relay | Booking PT0.1S; Payment 100ms; Ticket 100ms; max 4 wave/drain budget PT0.2S; wave Booking/Payment/Ticket 32/100/32 |
| Event/Gateway | Event compression true; Gateway route Event public TTL 1s/16 MiB, global cache false; có thể thêm tối đa khoảng 1s stale public data |
| Primary/reader | Memory 1152/384 MiB, shared_buffers 192/64 MiB; commit_delay 2000/0µs, siblings 2/5, max WAL 1536/512 MiB |
| PostgreSQL | WAL LZ4; fsync/synchronous_commit/full_page_writes ON; reloptions 6 outbox mặc định, autovacuum vacuum/analyze scale factor 0,2/0,1 |
| VU và tải | Cấp sẵn read/booking 288/112, max 1280/500; target 430 GET/s + 43 lượt mua mới/s |

Canonical SQL mới không tự chạy lại trên DB đang có. Hai partial index cần được đưa vào quy trình migration của môi trường đích nếu muốn áp tương đương; tài liệu này không thực hiện DDL production. Logical reader đã bỏ replication operational outbox/cache-job của ba DB nghiệp vụ, vẫn nhận dữ liệu tiền/vé/đơn. Logical replication không tự đồng bộ DDL/sequence và không phải physical failover.

Không chuyển bảng tiền/vé sang DB khác để đạt số đo. Không drop dữ liệu nghiệp vụ/constraint; các đơn fixture chưa thu tiền trong lượt lỗi được hủy qua API buyer sau khi lưu đối soát, không hủy charge đã thu hoặc sửa thành COMPLETED.

## 5. Đối soát và kiểm chứng bàn giao

Lượt cuối `resume-frontier-final-430-43-long` có 129.010 GET thành công, 12.900 Order201 và 12.901 COMPLETED trong steady. Toàn cohort gồm **15.059 checkout**, tất cả COMPLETED; mỗi đơn một charge đúng amount/attempt và một vé VALID. Toàn cohort reader khớp số order phân biệt và dữ liệu nghiệp vụ.

Cohort pending đầu/cuối **70→70**, đỉnh 113; bucket 15s thấp nhất 40,133 COMPLETED/s. p95 API mua 517ms; p95/p99 Order→COMPLETED 2934,58/3515,71ms. Tồn kho sau lượt tải 358.446 purchased khớp allocation, held 0, không âm/vượt/mismatch. Broker trực tiếp 30 queue/DLQ rỗng, outbox và active order 0. Bảy app log đã thu không WARN/ERROR, mock không IPN failed/not-ACK.

| Kiểm chứng | Kết quả và giới hạn |
| --- | --- |
| Booking | 18 test cache + 6 PostgreSQL/Rabbit guard pass |
| Payment | 90 test pass, gồm 13 PaymentFlow + 10 RefundFlow + 8 FinanceFlow integration |
| Ticket | 96 test pass, trong đó 32 PostgreSQL integration |
| Tổng cuối | **210 test trọng yếu pass**, không skip trong các lượt này |
| Gateway/Event trước đó | Gateway 122 test + static pass; Event 28 test trọng yếu pass |
| Smoke cuối | 202→COMPLETED, đúng charge/vé; Payment và Ticket owner 200/other 404/anonymous 401; reader COMPLETED |
| Cache probe | 20 request/20 request ID riêng; correlation, gzip/identity, JWT sai 401, expiry và 404-correlation đúng |
| Reader cuối | 5 subscription enabled/worker chạy, relation ready; không tăng apply/sync error trong cửa sổ kiểm tra 10s |
| Định dạng | Spotless pass cho 8/14/2 file Booking/Payment/Ticket thuộc task; `git diff --check` pass |

**Full suite và static toàn repository chưa xanh.** Broad suite có Booking 7 fail + 35 error/467 test, Payment 11 fail + 12 error/164 test, Ticket 5 fail + 16 error/254 test. Chạy các class lỗi trên HEAD baseline cho 42/23/21 case lỗi khớp tên, loại và normalized message/root cause, không có lỗi mới trong phép so sánh. Payment baseline chỉ nhận hai file test client tương thích để vượt lỗi compile factory method cũ; application source vẫn nguyên HEAD. Event full 198 test còn 4 fail + 11 error đã tái hiện trên HEAD.

Full Spotless cũng fail trên HEAD; chỉ format file của task. SpotBugs riêng có **Booking 2, Payment 124, Ticket 7** cảnh báo ở cả candidate và baseline; XML so theo type/priority/class/method/field/signature/local-variable, bỏ số dòng, không có cảnh báo mới/mất. Có một filter EI_EXPOSE_REP2 hẹp cho field constructor EventController, đã commit và công khai; không thêm suppression hàng loạt cho các cảnh báo nền trên.

Reader giữ apply_error_count tích lũy 1 ở mỗi Booking/Payment/Ticket, Event/Keycloak 0; không reset để làm số đẹp. Không tăng ở kiểm tra cuối; cohort và smoke đã đồng bộ. Harness từng đọc nhầm pg_subscription là catalog theo DB; đã sửa lọc subdbid và chạy lại postcheck, không sửa dữ liệu để vượt gate.

## 6. Chạy lại, dọn disk và phần còn giới hạn

1. Dùng source tương ứng commit đã bàn giao, giữ Docker VM 12 CPU/7,435 GiB và benchmark project/volume riêng. Nạp cấu hình bằng env-file; không dùng volume demo hoặc production.
2. Đối chiếu profile ở mục 4, index và logical reader. Các file Compose/env/fixture đang có ở `.local-benchmark/` trên máy đã đo; chúng chứa thông tin riêng nên không được đưa lên Git. Tài liệu này không phải bộ bootstrap độc lập cho máy trống.
3. Refresh 501 phiên ngoài cửa sổ đo; kiểm backend healthy, đủ route HTTP và một smoke mua vé hoàn tất, đúng tiền/vé/ownership/reader. Không chỉ dựa health UP.
4. Warm, sau đó chạy runner `.local-benchmark/load/load-continue.js` với 430/43, VU 288/112 và steady 300s. Không build, đổi runtime, refresh token hoặc chạy JFR nặng trong capacity.
5. Lưu summary/meta/timing; tính rate theo count/timestamp đúng steady. Theo dõi timeline backlog rồi drain; đối soát toàn cohort charge/attempt/amount/vé, stock, reader và broker trực tiếp. Không bỏ qua lỗi/drop ở ramp.
6. Cleanup trong finally sau mỗi lượt, kể cả fail; kiểm ít nhất 8 GiB trống ở C và D trước lượt tiếp theo. Chỉ dọn helper đã dừng và image task không còn dùng, không prune toàn máy hoặc xóa volume nghiệp vụ. Helper stream dùng logging driver none để tránh lưu log trùng.

Đã xóa DB Ticket disposable cùng đúng anonymous test volume sau khi kiểm label/mount và quyền sở hữu; giữ benchmark/demo và bằng chứng. Sau dọn cuối C còn khoảng **42,1 GiB**, D **86,5 GiB**; không còn k6 đang phát tải. Các container benchmark được giữ.

Raw evidence nằm cục bộ trong `.local-benchmark/results/`, đáng chú ý: `resume-frontier-final-430-43-long-{meta,summary,business,reader-business,independent-postchecks}.json`, `review-final-focused-static-checks.json`, `review-final-spotbugs-baseline-comparison.json`, `review-final-runtime-20261216*.json`. Profile không secret và nhật ký chi tiết nằm ở thư mục `docs/evidence/k6/` của worktree trên máy; các file này không thuộc commit code hoặc commit tài liệu bàn giao. SHA runner cuối: `41d1bd3d46aff6da7beb656818c8aa34b61497eeefa97e7b334c54ae56836c24`.

Việc push không chứng minh CI/CD đã xanh hoặc runtime AWS đã chạy profile này. Không deploy trực tiếp trong task bàn giao. Kết quả 5 phút chưa thay kiểm thử soak dài hạn, workload ghế ngồi/voucher/refund/cancel đồng thời hoặc phần cứng AWS.

## 7. Nguồn và đối chiếu convention

Đã đọc trực tiếp `services/impl/OrderService.createOrder` và `repositories/OrderRepository` trong nguồn Shop App Java mẫu trên máy: giữ phong cách service gọi repository trực tiếp và không tạo thêm tầng. Các khác biệt quan trọng được ghi tại mốc tương ứng: Hibernate immutable/flush, cache đồng thời, native PostgreSQL/CTID và UUIDv7; không suy rằng toàn Shop App thiếu các cơ chế này chỉ từ hai file đã đọc. Tài liệu chỉ giải thích implementation, không thêm class/method Java hoặc test/script mới vào repository.

- [k6 arrival-rate VU allocation](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/arrival-rate-vu-allocation/): cơ sở thử cấp sẵn VU.
- [k6 dropped iterations](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/dropped-iterations/): drop vẫn là failure, dù số đơn sau drain đúng.
- [Gateway LocalResponseCache](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/gatewayfilter-factories/local-cache-response-filter.html): dùng filter chuẩn cho route public.
- [PostgreSQL 16 system columns](https://www.postgresql.org/docs/16/ddl-system-columns.html): giới hạn sử dụng CTID.
- [PostgreSQL 16 WAL settings](https://www.postgresql.org/docs/16/runtime-config-wal.html): group commit/compression và durability.
- [uuid-creator](https://github.com/f4b6a3/uuid-creator), [RFC 9562](https://www.rfc-editor.org/rfc/rfc9562.html): cách sinh UUIDv7 cho ID mới.
