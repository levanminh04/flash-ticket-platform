# Giải thích tối ưu luồng outbox và phát vé

Tài liệu này giải thích phần đã triển khai trên worktree `claude/full-flow-throughput`, dựa theo source hiện tại. Phạm vi gồm relay outbox của Booking/Payment/Ticket, lock finance của Payment và ghi vé theo chunk ở Ticket.

**Flow:** claim một wave và commit lease → map/send message và chờ broker confirm ngoài transaction claim → mark thành công hoặc hẹn retry theo từng row. Riêng Ticket issuance gom insert thành chunk tối đa 64 nhưng giữ nguyên transaction phát vé.

## 1. Outbox: claim trước, gửi sau, cập nhật theo kết quả

[Booking worker, dòng 71](../../../services/booking-service/src/main/java/com/flashticket/booking_service/messaging/BookingOutboxWorker.java:71) chỉ claim một wave, giới hạn bởi batch và wave-size. [Query claim Booking, dòng 28](../../../services/booking-service/src/main/java/com/flashticket/booking_service/messaging/repository/OutboxMessageRepository.java:28) lấy các row đến hạn theo thứ tự, bỏ qua row đang khóa bằng `FOR UPDATE SKIP LOCKED`.

```java
var claimedMessages =
    messagingService.claimBookingMessages(
        Math.min(100, Math.min(batchSize, waveSize)), claimLease);
```

[Claim Booking, dòng 28](../../../services/booking-service/src/main/java/com/flashticket/booking_service/messaging/service/impl/MessagingServiceImpl.java:28) chạy `REQUIRES_NEW`: tăng attempt bằng `Math.addExact`, ghi lease vào `nextAttemptAt`, rồi trả các row đã claim. Việc claim commit trước khi worker gọi Rabbit; nếu attempt overflow thì transaction claim rollback thay vì cấp claim dở dang.

Worker chuyển mỗi row thành Envelope, gửi persistent message, bỏ các Java type headers nội bộ, rồi mới chờ confirm. Chỉ ACK không bị return mới được mark published; NACK/return, lỗi gửi hoặc timeout được lên lịch retry. Mark/retry có transaction riêng và kiểm attempt đã claim, nên owner cũ không ghi đè claim mới. Nếu tiến trình dừng sau broker ACK nhưng trước DB mark, lần sau có thể gửi lại cùng business `messageId`; đây là at-least-once, không phải exactly-once.

**Khác Shop App:** đối chiếu với mẫu `OrderService.createOrder` trong Shop App, nơi service xử lý một nghiệp vụ DB trực tiếp. Outbox relay này tách transaction claim khỏi broker I/O và transaction completion để không giữ row lock trong lúc chờ broker.

### Payment và Ticket dùng cùng ranh giới, với phần hoàn tất riêng

[PaymentWorker.publishOutbox, dòng 78](../../../services/payment-service/src/main/java/com/flashticket/payment_service/worker/PaymentWorker.java:78) lấy một bounded wave, gửi cả wave rồi thu confirm theo deadline của từng attempt. Sau đó từng row được mark hoặc hẹn retry; lỗi DB ở completion không bị ghi nhầm thành lỗi broker. [Claim Payment, dòng 19](../../../services/payment-service/src/main/java/com/flashticket/payment_service/service/impl/MessagingServiceImpl.java:19) dùng native `SKIP LOCKED`, giới hạn claim tối đa 100 và fencing theo attempt.

[TicketOutboxPublisher.publishBatch, dòng 74](../../../services/ticket-service/src/main/java/com/flashticket/ticket_service/worker/TicketOutboxPublisher.java:74) cũng claim một wave bằng transaction `TransactionTemplate`, rồi gửi/thu confirm và mới cập nhật DB. Cả ba relay giữ ổn định message ID nghiệp vụ khi retry, nhưng correlation ID broker được tạo riêng cho mỗi lần gửi.

**Cấu hình:** wave mặc định 16, giới hạn tối đa 32; batch vẫn là trần bổ sung. Claim lease mặc định là 2 phút ở Booking ([YAML, dòng 52](../../../services/booking-service/src/main/resources/application.yaml:52)) và Payment ([PaymentWorker, dòng 52](../../../services/payment-service/src/main/java/com/flashticket/payment_service/worker/PaymentWorker.java:52)), 30 giây ở Ticket ([YAML, dòng 127](../../../services/ticket-service/src/main/resources/application.yaml:127)). Wave size được cấu hình tại [Booking YAML, dòng 51](../../../services/booking-service/src/main/resources/application.yaml:51), [PaymentWorker, dòng 46](../../../services/payment-service/src/main/java/com/flashticket/payment_service/worker/PaymentWorker.java:46) và [Ticket YAML, dòng 124](../../../services/ticket-service/src/main/resources/application.yaml:124). Mẫu biến batch/wave ở [`.env.example`](../../../.env.example); mẫu lease riêng của Ticket ở [ticket-service `.env.example`](../../../services/ticket-service/.env.example).

**Giới hạn deadline:** deadline confirm dùng `System.nanoTime()` và lease budget còn lại được kiểm trước khi gửi. Future timeout không thể giới hạn một `send()` đồng bộ bị chặn ở network/client; đó vẫn là phần cần đo trong cấu hình vận hành. Timeout/interrupt chưa có confirm không được coi là published; lease cho phép lần sau thu hồi và thử lại.

## 2. Payment: chia sẻ finance marker, giữ khóa ghi độc quyền

[Repository finance](../../../services/payment-service/src/main/java/com/flashticket/payment_service/repository/EventFinanceSnapshotRepository.java:11) bổ sung truy vấn `PESSIMISTIC_READ` cho Saga; truy vấn `PESSIMISTIC_WRITE` hiện có vẫn được giữ cho writer. Bốn luồng Saga đọc scalar `eventId` từ order snapshot trước khi lấy marker SHARE, rồi tiếp tục khóa snapshot/Saga theo order như trước. Ví dụ [recordPaymentDecision, dòng 73](../../../services/payment-service/src/main/java/com/flashticket/payment_service/service/impl/PaymentSagaServiceImpl.java:73):

```java
var observedEventId = snapshots.findEventIdByOrderId(orderId).orElseThrow();
var eventMarker = finance.findForProcessingByEventId(observedEventId);
var snapshot = snapshots.findForUpdateByOrderId(orderId).orElseThrow();
```

Các Saga cho những order khác nhau cùng event có thể cùng giữ SHARE marker; writer vẫn yêu cầu WRITE nên tiếp tục loại trừ SHARE. Nếu marker không tồn tại, các nhánh Optional/absence cũ vẫn chạy; code không tự tạo hoặc backfill marker.

**Khác Shop App:** thay vì CRUD đơn giản kiểu `findById` rồi `save`, đây là phối hợp khóa giữa nhiều transaction Saga. SHARE chỉ làm giảm cạnh tranh trên marker; không thay khóa theo order, không khóa một row chưa tồn tại và không tự bảo đảm toàn bộ xử lý Saga.

## 3. Ticket: gom insert, không đổi transaction hay quyền vé

[TicketService.issue, dòng 245](../../../services/ticket-service/src/main/java/com/flashticket/ticket_service/application/TicketService.java:245) vẫn tạo ticket ID, QR ciphertext/hash, ordinal, seat và display snapshot theo đúng từng item. Thay đổi là gom 13 bind values vào danh sách và gọi `JdbcTemplate.batchUpdate` mỗi 64 vé, sau đó flush phần còn lại. Tất cả chunk vẫn chạy trong transaction issuance hiện có, cùng với cập nhật issuance, delivery job, inbox và result outbox.

Sau insert, [verifyCounts, dòng 345](../../../services/ticket-service/src/main/java/com/flashticket/ticket_service/application/TicketService.java:345) chạy một grouped query theo `order_item_id`. Map kết quả được đối chiếu với mọi item kỳ vọng; item thừa, thiếu, count sai hoặc tổng vé không khớp đều trả `INCOMPLETE_ISSUANCE`. Cơ chế này được gọi cho issuance mới, replay đã hoàn thành và danh sách vé; không dựa vào update count của JDBC batch làm bằng chứng đầy đủ.

**Khác Shop App:** đây là JDBC batch và truy vấn grouped có chủ đích thay vì từng `save` CRUD trong service. Không thêm bảng/schema, không chia transaction theo chunk, không thay thứ tự vé/ghế hoặc quyền đọc QR. Với đơn chỉ có một vé, batching không hứa giảm latency đáng kể.

## 4. Bằng chứng và giới hạn

Các full gates cuối đã chạy trên worktree với JDK 21: Booking 643 test; Payment 239; Ticket 254 fast test và 50 PostgreSQL/routing/broker fixture test. Tất cả không failure/error/skip; Spotless đạt và SpotBugs báo 0. Fixture Ticket cuối đã được cleanup bằng script sở hữu fixture.

Đây là bằng chứng kiểm thử, không phải kết quả benchmark. Chưa đo throughput/capacity, chưa chạy activation hoặc deploy; chưa chứng minh giới hạn thời gian của synchronous broker send hoặc rollout mixed-version ngoài phạm vi các fixture hiện có.
