# Cache invalidation transactional outbox

Thay đổi theo spec v0.2/plan v1.0 và quyết định tích hợp ngày 2026-12-02: user chốt giữ Booking business relay theo lô từ origin (`efd67f6`), không đưa relay đơn local vào commit. Business lease giữ 2 phút; cache lease riêng 30s. Bốn script ở đây chỉ **chuẩn bị**, không tự thực thi khi application khởi động. Không thêm Flyway/Liquibase hoặc thay ddl-auto hiện có.

## Phạm vi và thứ tự activation

1. Khi có phê duyệt DDL/GRANT riêng, xác minh cluster/host, database, effective role, schema, revision và kế hoạch rollback của đúng service. Không lấy tên file làm bằng chứng đang ở đúng đích.
2. Mỗi migrator chạy script của chính owner với psql `ON_ERROR_STOP=1`. `booking.sql` → booking_db/booking_schema/booking_owner; `payment.sql` → payment_db/payment_schema/payment_owner; `ticket.sql` → ticket_db/ticket_schema/ticket_owner; `event.sql` → event_db/event_schema/event_owner. Script không tự đổi database/host.
3. Bảng/index/ACL phải tồn tại **trước image mới**. Mỗi script fail-fast nếu object đã có hoặc role/schema thiếu; đối chiếu drift, không thêm IF NOT EXISTS để che sai khác. Không chạy bootstrap baseline cũ trên DB có dữ liệu.
4. Quyền SELECT/INSERT/UPDATE/DELETE chỉ bảng `tbl_cache_invalidation_jobs` của app cùng owner; không thêm quyền business table/reader/cross-owner, không đổi runtime SET ROLE owner. Nếu môi trường dùng role khác baseline, dừng để duyệt ACL chính xác thay vì đoán.
5. Deploy/config theo phê duyệt riêng. Đối chiếu effective config/env forwarding; `.env.example` chỉ template, không tự cập nhật deployment. Giữ port/pool/resources/HPA/Redis/Rabbit/read-write routing hiện có.

## Contract xử lý

- Business event → BEFORE_COMMIT → enqueue MANDATORY cùng transaction. DB job lỗi phải rollback mutation, không catch như Redis best-effort. Không có Redis I/O trên thread commit.
- Scheduler chỉ submit một runnable/Pod. Executor claim một job/TX writer ngắn, SET Redis ngoài TX, rồi finalize bằng TX ngắn khác. Lease mặc định 30s, page size 1, batch 20, poll 200ms; retry 1/2/4/... tối đa 300s. Có thể chờ row lock, không SKIP LOCKED/zero-wait.
- Attempts tăng khi claim, checked overflow; finalizer lock/load row mới và kiểm attempt. Không merge entity claim. Lease không hủy I/O cũ và không tạo exactly-once.
- Mỗi SET sinh UUID mới/no TTL generation. Một key lỗi vẫn thử keys còn lại; job retry toàn bộ. Không lưu/replay token cũ, không drop vì quá số retry. Thành công xóa job, pending giữ vô hạn.
- Worker-disabled vẫn enqueue. Ticket outbox/worker cần business-enabled, không phụ thuộc workers-enabled của SMTP/business relay. Không đổi flags đó chỉ để activation.
- Schema chứa full generation keys, có thể bao gồm subject encode. Không log keys/JSON/subject/payload/credential hoặc raw exception message. Log chỉ jobId, attempt, errorCode, exception class.

## Quan sát và giới hạn

- Theo dõi count/oldest-created-at của bảng pending, attempts/next_attempt_at/error code qua kênh DB owner đã được duyệt; log Redis/DB failure và Hikari active/pending/acquire duration/DB locks hiện có. Không tự mở endpoint management hoặc thêm harness/instrumentation mới.
- Không coalesce theo generation key: tránh hot row nhưng tăng DB writes. Async delay + replica lag + thời gian query + payload TTL không có hard freshness bound/read-your-writes.
- Redis outage không rollback mutation đã commit. Job insert/flush/commit lỗi lại làm mutation rollback để không mất nghĩa vụ.
- Compile production không chứng minh JSON/JPQL runtime, atomic JDBC/JPA rollback Venue, concurrent reclaim hoặc physical connection release dưới dependency chậm. Chỉ báo đạt case có bằng chứng quan sát trực tiếp.
- Không thêm/sửa/xóa file test hoặc fixture, không unit test/suite thay thế, không sửa/tắt CI. Test hiện có có thể cần constructor/listener API cũ: chưa kiểm test-compile, không giữ compatibility API production chỉ để che lỗi test.
- Không fault injection, dừng Redis/Rabbit, sửa dữ liệu dùng chung hoặc chạy runtime mutation khi chưa được duyệt đúng môi trường/thao tác.

## Rollback và recovery

- **Không xóa bảng hoặc pending jobs.** Image cũ không tiêu thụ bảng job riêng; business relay cũ không claim cache jobs. Roll-forward xử lý backlog; runner riêng nếu cần phải được duyệt, không nằm trong task này.
- Mixed old/new image cùng prefix dùng UUID mới cho mỗi invalidate; mutation qua image cũ vẫn có failure window cũ. Rollback image không giữ bảo đảm durable cho mutation mới chạy code cũ.
- Booking business relay giữ messageId; lease được lưu vào next_attempt_at tương thích due time cũ. Không reset attempts/lease/delete pending message. Chờ worker mới dừng/lease hoặc chấp nhận at-least-once theo quy trình được duyệt.
- Prefix mới ở task sau phải có contract backlog riêng. Không sửa keys pending để giả hoàn tất và không tắt producer nhằm che backlog.
- Upload Venue vẫn có thể để lại ảnh orphan khi SQL/job rollback; không thêm workflow compensation ngoài scope.

## Trạng thái thực hiện

- SQL/GRANT trên DB thật: **NOT RUN**.
- Deploy/activation/runtime/fault injection: **NOT RUN**.
- Production compile sau pull/tích hợp trên `efd67f6`: **Booking, Payment, Ticket, Event đều BUILD SUCCESS** trên Temurin 21.0.13/Maven 3.9.16, kết thúc 21:43:33 +07:00 ngày 2026-12-02. Scoped Spotless check đạt đúng 23 Java files (6/5/5/7), không test-compile/chạy test; `git diff --check` đạt. Ba Java relay được giữ nguyên từ origin, không thuộc delta commit này.
- Static self-review đã rà transaction/proxy/fencing/UUID retry/flags/Venue; không reviewer độc lập. Kết quả và giới hạn chi tiết ở `docs/java-workflow/plans/2026-12-02-connection-pool-durable-outbox-plan.md` §8, không suy README là bằng chứng runtime.
