# Payment — kiểm thử Redis client-read cache

## Phạm vi

Redis chỉ cache dữ liệu hiển thị. PostgreSQL và service nghiệp vụ vẫn quyết định thanh toán/hoàn tiền/đối soát/chi trả.

| API | TTL | Cache miss | Cache hit |
| --- | --- | --- | --- |
| GET `/api/v1/orders/{orderId}/payment` | 2s | primary, buyer guard, REPEATABLE_READ | payload theo buyer subject |
| GET `/api/v1/admin/refunds` | 10s | replica, readOnly | payload theo state/page/size |
| GET `/api/v1/admin/events/{eventId}/refund-progress` | 5s | replica, readOnly | payload theo event |
| GET `/api/v1/events/{eventId}/reconciliation` | 30s | primary, owner guard, REPEATABLE_READ | primary owner SELECT trước khi trả payload |

JWT/role/security header không đổi. Status GET có `requestId` khác null bỏ qua cache, giữ inbox legacy. Không cache errors, VNPay IPN/return, POST hoặc internal financial-summary. Các luồng đó tiếp tục dùng service cũ.

## Cấu hình

Xem [.env.example](.env.example). Chỉ nạp env-file qua cơ chế dự án hiện có, không dùng CLI/JVM/env tạm để bù cấu hình thiếu; không dùng credential live cho test fixture.

- `REDIS_HOST`, `REDIS_PASSWORD`: phải được chuẩn bị đúng môi trường; template để trống bí mật.
- `REDIS_PORT=6379`, `REDIS_USERNAME` optional, `REDIS_DATABASE=0`.
- `PAYMENT_REDIS_CONNECT_TIMEOUT=PT0.2S`, `PAYMENT_REDIS_COMMAND_TIMEOUT=PT0.2S`.
- `PAYMENT_READ_CACHE_KEY_PREFIX`: dev/prod/test tách namespace.
- `PAYMENT_STATUS_CACHE_TTL=PT10S`, `PAYMENT_REFUND_LIST_CACHE_TTL=PT10S`, `PAYMENT_REFUND_PROGRESS_CACHE_TTL=PT5S`, `PAYMENT_RECONCILIATION_CACHE_TTL=PT30S`.
- `management.health.redis.enabled=false`: Redis không kéo aggregate health/Eureka xuống chỉ vì optional cache. Không disable DB/Rabbit health.

Rollback cache bằng bốn TTL `PT0S` trong cấu hình được quản lý và reload/redeploy theo quyền riêng. Read/listener đều bỏ Redis; không FLUSHDB/KEYS/SCAN hoặc xóa dữ liệu nghiệp vụ. Đổi file template không đồng nghĩa đã apply/rollout.

### Key và consistency

Ví dụ với prefix `flash-ticket:dev:payment:client-read:v1:` và ID giả:

```text
order:<orderId>:generation
order:<orderId>:data:<generationUuid>:buyer:<base64url-subject>
refunds:generation
refunds:data:<generationUuid>:state:FAILED:page:0:size:20
event:<eventId>:refund-progress:generation
event:<eventId>:refund-progress:data:<generationUuid>
event:<eventId>:reconciliation:generation
event:<eventId>:reconciliation:data:<generationUuid>:actor:<base64url-subject>:scope:ORGANIZER
```

Các suffix trên nối trực tiếp sau prefix. Base64url UTF-8 không padding là phân vùng key, không phải mã hóa bảo mật. Không log subject, payload, paymentUrl hoặc credentials từ Redis.

- Payload TTL cố định từ SET; hit giữ nguyên `asOf`, không gia hạn.
- Generation UUID không TTL. Metadata mất thì SET NX UUID mới và GET token thắng; không phục hồi token cũ. Metadata có thể tích lũy, chưa có cleanup job.
- Reader giữ token trước DB; writer commit đổi token thì reader cũ chỉ refill namespace cũ.
- Invalidation AFTER_COMMIT đồng bộ, từng key tự bắt Redis DataAccessException. Rollback/no transaction không invalidate.
- Không bảo đảm callback bền qua crash, không stampede lock, không read-after-write tức thời. TTL giới hạn tuổi payload từ SET, không phải độ cũ từ lúc DB commit. Replica lag có thể refill dữ liệu cũ vào generation mới.
- `eligibleForReconciliation` còn phụ thuộc đồng hồ qua `eventEndsAt`; không có write thì chờ TTL. POST luôn kiểm DB/thời gian thật.

## Chạy kiểm thử

Yêu cầu JDK21 (Enforcer `[21,22)`), Docker sẵn sàng cho integration. Không đổi PATH/JAVA_HOME hoặc skip Enforcer để né Java sai. Dùng runtime21 đã có của dự án; wrapper mặc định Java khác thì chọn executable/runtime đúng trước khi chạy.

Từ repository root, khi wrapper đang dùng JDK21:

```powershell
.\services\payment-service\mvnw.cmd -f services/payment-service/pom.xml "-Dtest=PaymentReadCacheServiceTests,PaymentControllerTest,PaymentServiceTest,CinemaVNPayServiceTest,PaymentJwtSecurityTest,PaymentServiceApplicationTests" test
```

```powershell
.\services\payment-service\mvnw.cmd -f services/payment-service/pom.xml "-Dit.test=PaymentReadCacheIT" verify
```

```powershell
.\services\payment-service\mvnw.cmd -f services/payment-service/pom.xml verify
```

File `PaymentQueryControllerTest.java` khai báo class `PaymentControllerTest`; file `PaymentQueryServiceTest.java` khai báo `PaymentServiceTest`. Maven selector dùng class name.

Default test YAML đặt bốn TTL0 và health Redis=false, không cần Redis live và không che SELECT witness của routing tests cũ. `PaymentReadCacheIT` bật TTL2/10/5/30 và sở hữu Redis7.4-alpine disposable qua Testcontainers; dùng PaymentPostgresFixture primary/physical standby PostgreSQL16.15 + Rabbit4.3.6 disposable, không extends fixture final và không thay API fixture.

- Mỗi test reset DB fixture, prefix UUID riêng, reset spy và TTL; không FLUSHDB.
- Không class-level transaction: commit/rollback của service proxy phải chạy thật.
- Không chạy các fixture reset song song. Pause Redis/WAL chỉ trên container disposable và luôn resume trong finally.
- Redis mapped host port do Testcontainers quản lý, không sửa cổng dịch vụ. Fixture DB/Rabbit reuse mapping sẵn có; collision thì báo, không tự đổi service port.
- Test report: `services/payment-service/target/surefire-reports`, `target/failsafe-reports`. Logs/thông tin nhạy cảm không được đưa vào Git.

Tài liệu đọc code và các điểm khác mẫu Shop App: [Logic Redis cache cho API đọc Payment](docs/payment-client-read-redis-cache.md).

## Bằng chứng lượt 2026-11-29 — hoàn tất kiểm chứng local

- Base khảo sát/triển khai `a38b938`, branch `dev/son`; kết quả dưới đây là kiểm chứng local trước publish, không phải kết quả CI/deploy. Các commit Event/Ticket xuất hiện sau baseline không đổi source Payment đã verify.
- Wrapper distribution Maven3.9.16. Runtime mặc định Java23; đã chạy trực tiếp executable Temurin21.0.13 với cùng wrapper distribution và `.mvn/jvm.config` exports, không đổi env ứng dụng/PATH/JAVA_HOME. Docker server28.0.4.
- Unit focused: 45 tests, 0 failures/errors/skipped (cache11/controller1/context5/security9/VNPay15/query4). Lượt restore cache/controller12 tests pass.
- Mutation bỏ early return A1 hit: T2 fail `Wanted1/Actual2`; đã khôi phục và chạy xanh lại. RED cấu trúc ban đầu thiếu facade/Redis trước implementation được ghi riêng, không coi là RED assertion.
- Focused run `-Dit.test=PaymentReadCacheIT verify`: **155 unit + 9 cache IT, 0 failures/errors/skipped**. Chứng minh TTL thật, commit/rollback/no-TX, hook payment/refund/cancellation/payout, owner revocation khi Redis invalidation lỗi và standby lag, JWT/HTTP/no-store, Redis pause/network fallback, ACK sau commit dù listener cache lỗi.
- Lượt focused `verify` exit1 ở **Spotless** do phần test T8 bổ sung sau format; đã format đúng file và chạy lại full module, không bỏ gate hoặc đổi test để che lỗi. SpotBugs trước đó phát hiện known-null requestId; miss A1 truyền literal null tương đương sau nhánh bypass, không thêm suppression.
- **Full module `verify`: BUILD SUCCESS, exit0, 05:11 phút.** Lệnh thực chạy từ repo root: `bash services/payment-service/target/cache-maven.sh verify`; helper local trong target dùng đúng JDK21/wrapper distribution nói trên, không phải source cần commit. Surefire: **155 tests / 28 suites**; Failsafe: **68 tests / 8 suites**; tổng **223 tests, 0 failures, 0 errors, 0 skipped**. Không dùng test selector hoặc skip checks trong lượt cuối.
- Tám integration suites: EntityMappingTest14, PaymentReadCacheIT9, PaymentReportReplicaRoutingIT7, PaymentTwoInstanceIT4, PaymentReadRepositoriesTest5, FinanceFlowIntegrationTest8, PaymentFlowIntegrationTest11, RefundFlowIntegrationTest10. V4/V5 được bao phủ trong full V6, không ghi là đã chạy hai command riêng.
- Spotless pass (185 Java files, 0 cần sửa); SpotBugs **BugInstance size0**; JaCoCo chạy theo lifecycle hiện có. Logs focused ở `target/cache-full-it.log`, full ở `target/cache-module-verify.log`; XML tại `target/surefire-reports/` và `target/failsafe-reports/` (local artifacts, không Git).
- **Final review: self-review (no subagent tool).** Tự rà riêng sau full verify: năm Review Focus trong plan, cache/guard/error boundaries, writer hooks và scope diff; không phát hiện Critical/Important trong phạm vi đã rà. Đây không phải review độc lập và không chứng minh mọi lỗi tiềm ẩn đã được loại bỏ.

### SQL và latency full verify cuối (local, có witness)

| API | Cold SELECT | Warm SELECT | Cache disabled SELECT | Cache ON p50/p95 ms | Cache OFF p50/p95 ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| A1 status | 16 | 0 | 16 | 3.655 / 5.614 | 49.414 / 59.319 |
| A2 refund list (empty) | 1 | 0 | 1 | 2.668 / 3.869 | 4.800 / 6.031 |
| A3 refund progress | 5 | 0 | 5 | 3.409 / 5.912 | 13.513 / 18.653 |
| A4 reconciliation | 6 | 1 | 6 | 7.066 / 8.342 | 16.732 / 19.512 |

50 measured requests/mode/API, warm-up20. Throughput ON/OFF req/s: A1 259.29/20.72; A2 361.00/205.64; A3 272.42/71.46; A4 140.69/60.10. Số thay đổi giữa các lượt: focused run trước đó A2 empty-page giảm DB nhưng latency không cải thiện rõ; không khẳng định cache luôn nhanh hơn. A1 16 SELECT là JPA graph/query hiện có, task không refactor fetch/query để làm số đẹp. A4 warm còn 1 SELECT primary để kiểm owner hiện tại. Đây không phải benchmark production; số có SQL witness overhead và phụ thuộc máy.

### Cách đọc số đo

`CACHE_SQL`: số statement JPA quan sát bằng StatementInspector trên cùng request thread; cold/disabled phải có SQL, warm A1/A2/A3=0; A4 còn một owner SELECT primary không aggregate.

`CACHE_BENCH`: warm-up20 + measured50, workload fixture bất biến, ghi cache mode, payloadReads, JPA SELECT count, p50/p95 và throughput. `payloadReads` đếm lần đọc key payload, **không tự coi tất cả là hit** nếu payload hết TTL. SQL witness tạo thêm JDBC work, nên latency/throughput chỉ là local có instrumentation, không SLO production hoặc load test đại diện. Không fail vì threshold latency tùy ý.

## Chưa kiểm và ngoài scope

Không production PING, smoke app live, Eureka registry live, tải thực tế, nhiều process cache cùng lúc hoặc rollout Kubernetes. Không đổi Secret/env thật, schema, grants/ACL, ports, Redis standalone/Rabbit topology, Pod/HPA, routing hoặc nghiệp vụ.
