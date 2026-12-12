# Flash Ticket — test tải k6

Bộ tải chạy HTTP trực tiếp với k6. Dùng Node.js 22 và k6 1.7.1. Cấu hình từ file .env ở root, theo nhóm K6 trong .env.example.

| Mode | Request |
| --- | --- |
| get-only | GET Event, Booking, User, Ticket, Payment theo mix 75/10/5/5/5. |
| booking-hold | POST tạo đơn giữ ghế. Bật thêm GET nền bằng K6_READ_RATE. |
| full-flow | Tạo đơn SEAT_MAP hoặc QUANTITY → tạo Payment → gọi mock VNPay → theo dõi Payment, Order và Ticket. Có thể bật GET nền. |

## Chuẩn bị fixture

Đặt JSON dưới test-results/k6/ hoặc đường dẫn private bên ngoài repo. Các token mang quyền BUYER test, đủ hạn cho toàn bộ lượt đo. Đơn GET xác thực đã hoàn tất và thuộc buyer tương ứng.

| Thuộc tính | Nội dung |
| --- | --- |
| origin | Cùng giá trị K6_BASE_URL. |
| events | Cho GET. Đúng 10 phần tử, mỗi phần tử có eventId và organizerSubject. |
| paidOrders | Cho GET. Mỗi phần tử có orderId, accessToken, expiresAt (epoch ms) và ticketIds. |
| booking | Cho QUANTITY: mode, eventId, ticketTypeId, quantity=1, unitPrice, currency, requestBudget và availableQuantity. Không cần fixture ghế. |
| seats | Cho SEAT_MAP: ghế còn trống theo thứ tự muốn phân bổ, có eventId, sectorId, ticketTypeId, seatId và seatLabel. Mỗi seatId xuất hiện một lần. |
| buyers | Cho 2 mode tạo đơn. Mỗi phần tử có accessToken, expiresAt (epoch ms) và email test. Buyer được chọn luân phiên, cần đủ hạn mức mua và token sống hết run/drain. |

Booking dùng lịch ramp theo bậc 10 → 25 → 50 → 75 → target, giữ mỗi bậc thấp 30 giây; target 100 giữ theo K6_STEADY_SECONDS. Với 100/s và steady 120 giây, lịch dài 340 giây, steady từ giây 190 đến 310, request budget 23.568 cộng thêm tối đa 50 đơn warm-up. Mỗi iteration là một order với một vé.
QUANTITY dùng một event test và một ticket type; SEAT_MAP vẫn dùng ghế duy nhất cho mỗi order. Không tái dùng fixture đã tiêu thụ.

## Chạy k6

1. Điền K6_BASE_URL, K6_FIXTURE_FILE, K6_WORKLOAD_MODE, K6_PURCHASE_MODE, K6_EVENT_ID, rate và số VU tương ứng trong file env.
2. Khi đo trên đích production, bật K6_ENABLE_PROD_LOAD trong .env cho khung giờ đã định. Hai mode tạo đơn còn cần K6_ENABLE_PROD_WRITES=true.
3. Chạy từ root.

~~~sh
node tests/load/run.mjs run [env-file]
~~~

GET-only giữ lịch cũ; hai mode ghi dùng ramp theo bậc và mặc định giới hạn 500 order/s. Xem số start, completed, lỗi theo stage và dropped iterations trong summary riêng của run.

Để tính tốc độ trong pha steady, điền K6_METRICS_FILE=test-results/k6/metrics.json để dùng đầu ra JSON gốc của k6. Cộng các điểm có phase=steady rồi chia cho thời lượng steady thực đo. Với transactions_completed, lọc thêm finished_phase=steady để đếm các lượt bắt đầu và hoàn tất đều trong pha này.

## Tuning outbox trong lượt tải local

Chỉ tăng relay khi số bản ghi pending trong DB outbox tăng theo thời gian; RabbitMQ queue trống không chứng minh relay đã theo kịp. Các biến dưới đây đã có trong `.env.example`, còn giá trị tuning chỉ đặt trong `.env` local của service:

| Service | Batch | Wave | Poll | Giá trị đã đo local |
| --- | --- | --- | --- | --- |
| Booking | `BOOKING_OUTBOX_BATCH_SIZE` | `BOOKING_OUTBOX_WAVE_SIZE` | `BOOKING_OUTBOX_POLL_INTERVAL` (Duration) | `32`, `32`, `PT0.1S` |
| Payment | `PAYMENT_OUTBOX_PUBLISH_BATCH_SIZE` | `PAYMENT_OUTBOX_WAVE_SIZE` | `PAYMENT_OUTBOX_POLL_DELAY` (ms) | `32`, `32`, `100` |
| Ticket | `TICKET_OUTBOX_BATCH_SIZE` | `TICKET_OUTBOX_WAVE_SIZE` | `TICKET_OUTBOX_POLL_DELAY` (Duration) | `32`, `32`, `100ms` |

Các giá trị trên chỉ là cấu hình môi trường local đã đo; không thay default ứng dụng hoặc cấu hình deploy. Runner đánh giá tốc độ steady quanh `K6_BOOKING_RATE` với sai số 1%, cùng điều kiện lỗi, p95, iteration bị drop, unfinished và backlog. Vì vậy có thể dùng cùng runner để đánh giá các bậc dưới 100/s.

Trong lượt tối ưu local Booking, `BOOKING_ACCEPT_PAYMENT_CONCURRENCY` được nâng từ 1 lên 2 để đo consumer `booking.accept-payment.q`; giữ connection pool Booking10. Màn hình kết quả thanh toán và full-flow k6 dùng polling backoff từ 2 giây đến tối đa5 giây, jitter±20%, giữ deadline hành trình và validation Order COMPLETED/ticket VALID.

## Mock VNPay cho full-flow

### Full-flow QUANTITY local

Tạo file phiên buyer test riêng có dạng
`{"buyers":[{"accessToken":"…","expiresAt":0,"email":"…@example.invalid"}]}`.
File env dùng để chuẩn bị cần K6_BASE_URL, K6_EVENT_ID, K6_PURCHASE_MODE=QUANTITY,
K6_BOOKING_RATE=100, K6_STEADY_SECONDS=120, K6_OIDC_ISSUER, K6_OIDC_CLIENT_ID,
K6_ORGANIZER_USERNAME và K6_ORGANIZER_PASSWORD. Credential chỉ nằm trong file env local.
Fixture kiểm tra event [Test] đã publish, mode, giá, purchase limit, sale window,
available quantity và buyer budget qua API; không ghi trực tiếp vào DB.

~~~sh
node tests/load/prepare-purchase-fixture.mjs <buyer-sessions.json> <fixture.json> [env-file]
~~~

Fixture và manifest được tạo mới, không ghi đè file cũ. Trỏ K6_FIXTURE_FILE tới fixture,
đặt K6_WORKLOAD_MODE=full-flow, K6_BOOKING_RATE=100, K6_STEADY_SECONDS=120,
K6_BOOKING_PREALLOCATED_VUS và K6_BOOKING_MAX_VUS theo thời gian giữ mỗi hành trình,
K6_READ_RATE=0 và ghi output vào
thư mục private riêng bằng K6_RUN_ID/K6_OUTPUT_DIR/K6_METRICS_FILE. Chạy inspect trước
khi phát tải. Warm-up tối đa 50 đơn phải dùng event/cohort riêng hoặc được trừ khỏi fixture
nghiệm thu; hai lượt nghiệm thu cần buyer và tồn kho mới.

Chạy mock trên **cùng máy với k6**. Mock nghe 127.0.0.1 và tự gọi IPN về K6_BASE_URL. Dùng file env riêng chứa K6_BASE_URL và hai cờ tải/ghi tương ứng cùng nhóm VNPAY_MOCK_* trong .env.example. Dùng merchant mock và khóa mạnh tạo riêng cho lượt test.

~~~sh
node tests/load/vnpay-mock.mjs /path/to/mock.env
~~~

Trong env của Payment Service dành cho lượt đo, dùng các cấu hình sẵn có.

| Biến Payment | Cấu hình cho lượt đo |
| --- | --- |
| VNPAY_PAYMENT_URL | Cùng giá trị K6_VNPAY_MOCK_URL, ví dụ http://127.0.0.1:18091/checkout. URL này được trả về cho k6. |
| VNPAY_TMN_CODE | Cùng merchant test của VNPAY_MOCK_TMN_CODE. |
| VNPAY_HASH_SECRET | Cùng khóa test của VNPAY_MOCK_HASH_SECRET trong env riêng của mock. |
| VNPAY_API_URL | Đích hoàn tiền riêng của môi trường test nếu môi trường chạy nhánh đó. Mock checkout chỉ mô phỏng IPN thanh toán, nên lượt đo này chỉ bao gồm đường mua vé. |

Mock kiểm chữ ký URL, chờ theo VNPAY_MOCK_DELAY_MIN_MS–VNPAY_MOCK_DELAY_MAX_MS rồi gửi IPN có chữ ký về Payment. VNPAY_MOCK_DUPLICATE_EVERY cho phép gửi lặp mỗi N giao dịch bằng cùng mã giao dịch. Để mock chạy cho đến khi k6 đã drain và các giao dịch test đang chờ đã được đối soát. Khôi phục cấu hình merchant sau lượt đo. Kết quả full-flow đo khả năng xử lý thanh toán và phát vé của Flash Ticket với VNPay mô phỏng.

Trên cụm prod, cấu hình đã xác nhận là bổ sung `vnpay.payment-url`, `vnpay.tmn-code` và `vnpay.hash-secret` vào bản sao `SPRING_APPLICATION_JSON` hiện tại của Payment. Đưa bản sao qua Secret tạm của Deployment để giữ nguyên các mục cấu hình Spring khác. Với chỉ các biến `VNPAY_*`, Payment đã trả URL sandbox trong lượt kiểm tra. Trước khi phát tải, kiểm tra đúng một đơn test và xác nhận Payment thành công, Order `COMPLETED`, vé `VALID`. Sau khi drain, khôi phục revision Payment đã ghi trước cửa sổ test, xác nhận rollout và URL sandbox rồi tháo Secret tạm.

## Payment-only throughput

Mode `payment-create` chỉ gọi POST payments. Dùng `K6_PAYMENT_FIXTURE_MODE=fresh` với từng order dùng một lần; `replay` gọi lại order và key cố định, không đại diện payment mới/s. Fixture chứa `origin`, `buyers[]` (token/expiry), `paymentOrders[]` (orderId/buyerIndex/requestKey/expiresAt/amount). `K6_PAYMENT_RATE` tối đa1000, steady tối đa300s, timeout tối đa30s, VU tối đa2000. Các giá trị nằm trong env-file; chạy inspect trước run. Fresh phải đủ budget cả warm/ramp/steady và hold còn hạn.

Với full-flow, `K6_FULL_FLOW_COMPLETION_TARGET=payment-start` đo order mới → tạo link Payment → mock nhận checkout. VU kết thúc sau checkout202, không polling/chờ vé. Chấm API có đủ tốc độ, dropped0, không lỗi Payment; không dùng SLO phát vé10s để đánh trượt. `completionTarget` và `asyncVerified=false` trong summary phân biệt rõ kết quả này. Sau tải phải đối soát IPN/charge/Booking/Ticket riêng; hoàn tất API chưa chứng minh vé đã phát. Giá trị mặc định `ticket` giữ bài full journey và SLO cũ.

`prepare-purchase-fixture.mjs` hỗ trợ Payment-only QUANTITY: fresh tạo đủ order cho toàn lịch; replay tạo tối đa100 order rồi giữ nguyên key khi gọi lại. Nếu đo trực tiếp Payment, đặt `K6_FIXTURE_BASE_URL` là Gateway để chuẩn bị event/order. Seed dùng API thật, giữ dữ liệu; token và hạn hold phải còn đủ sau khi seed xong. Không đủ thời gian seed thì giảm bài đo hoặc chuẩn bị fixture bằng quy trình có sẵn, không đổi fresh thành replay.

Runner lưu cả start/finish của Payment để báo interrupted và cửa sổ10s kể cả bị ngắt. `incomplete` phản ánh evidence thiếu; lỗi threshold với evidence đầy đủ vẫn là bài đo fail. Đối soát server commit khi client timeout cần query DB theo orderId; journal không tự chứng minh transaction server đã rollback.

Artifact có UUID riêng tư, không commit; không bật HTTP debug hoặc log token. Generator cạn RAM/VU phải ghi incomplete, không suy ra trần backend.

Booking/full-flow hỗ trợ K6_STEADY_SECONDS tối đa300 giây (5 phút giữ tải). Với100 đơn/s, ramp vẫn190 giây, steady190–490 giây và ramp-down30 giây, tổng520 giây; fixture phải chuẩn bị buyer mới đủ budget tự tính cho toàn bài, không tái dùng buyer đã mua hết quota.

## Profile thử nghiệm150 đơn/s,300s (12/12/2026)
Profile writer20/20/8, consumer4, cache100 đã bị loại vì lỗi ngay ở50–75 đơn/s. Lượt B20/P10/T5 sau đó đo đủ300s cũng fail; không dùng hai profile này như cấu hình đã đạt150.

Lượt kế tiếp thử writer Booking/Payment/Ticket30/30/5, read2/10/2, consumer chính2; giữ relay và cache20 của baseline. `LOCAL_LOAD_BOOKING_WRITE_POOL_SIZE` và `LOCAL_LOAD_PAYMENT_WRITE_POOL_SIZE` trong env-file được map sang `PG_WRITE_POOL_SIZE` tại override local. `PAYMENT_COMPLETED_CONCURRENCY` điều khiển listener hoàn tất, mặc định ứng dụng1.

PostgreSQL local thử `PG_WAL_COMPRESSION=lz4`, `PG_MAX_WAL_SIZE=4GB`, `PG_CHECKPOINT_TIMEOUT=15min`; Compose PostgreSQL hỗ trợ các biến này nhưng mặc định vẫn `off`/`1GB`/`5min`. Cần PostgreSQL có LZ4 và đủ dung lượng đĩa; giữ `fsync`, `synchronous_commit`, `full_page_writes`. Runtime đang chạy không tự nhận biến env mới: cần áp cấu hình PostgreSQL rồi kiểm `SHOW` trước lượt đo. Không dùng tăng pool/WAL như bằng chứng throughput; xem kết quả và giới hạn từng lượt trong improvement ledger.

### Discarded experiment (12/12/2026)
- Virtual threads plus unbounded admission were removed after Booking heap exhaustion. The next profile uses platform HTTP threads and no admission gate; keeps the verified due indexes.
- Cache jobs require idx_cache_invalidation_jobs_due(next_attempt_at,created_at,id) in each Booking/Payment/Ticket schema. DDL update creates the index; verify actual DB indexes before measuring.
