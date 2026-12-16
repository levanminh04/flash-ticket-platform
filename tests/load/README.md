# Flash Ticket — test tải k6

Bộ tải chạy HTTP trực tiếp với k6. Dùng Node.js 22 và k6 1.7.1. Cấu hình từ file .env ở root, theo nhóm K6 trong .env.example.

| Mode | Request |
| --- | --- |
| get-only | GET Event, Booking, User, Ticket, Payment theo mix 75/10/5/5/5. |
| booking-hold | POST tạo đơn giữ ghế. Bật thêm GET nền bằng K6_READ_RATE. |
| full-flow | Tạo đơn → tạo Payment → gọi mock VNPay → theo dõi Payment, Order và Ticket. Có thể bật GET nền. |

## Chuẩn bị fixture

Đặt JSON dưới test-results/k6/ hoặc đường dẫn private bên ngoài repo. Các token mang quyền BUYER test, đủ hạn cho toàn bộ lượt đo. Đơn GET xác thực đã hoàn tất và thuộc buyer tương ứng.

| Thuộc tính | Nội dung |
| --- | --- |
| origin | Cùng giá trị K6_BASE_URL. |
| events | Cho GET. Đúng 10 phần tử, mỗi phần tử có eventId và organizerSubject. |
| paidOrders | Cho GET. Mỗi phần tử có orderId, accessToken, expiresAt (epoch ms) và ticketIds. |
| seats | Cho 2 mode tạo đơn. Danh sách ghế còn trống theo thứ tự muốn phân bổ, có eventId, sectorId, ticketTypeId, seatId và seatLabel. Mỗi seatId xuất hiện một lần. |
| buyers | Cho 2 mode tạo đơn. Mỗi phần tử có accessToken, expiresAt (epoch ms) và email nhận vé test. Buyer được chọn luân phiên, cần đủ hạn mức mua. |

Tại target R lượt đặt/s, số ghế tối thiểu cho toàn bộ lượt là
(45 + K6_STEADY_SECONDS) × R + 45 × min(R, 5) + 5. Mỗi iteration dùng một ghế.
Dùng fixture ghế mới cho lượt tiếp theo hoặc kiểm tra ghế đã về trạng thái khả dụng.
Email của đơn test phải đi tới hộp thư test. Mỗi lượt đo dùng dữ liệu đồ án dành riêng cho nó.

## Chạy k6

1. Điền K6_BASE_URL, K6_FIXTURE_FILE, K6_WORKLOAD_MODE, rate và số VU tương ứng trong .env.
2. Khi đo trên đích production, bật K6_ENABLE_PROD_LOAD trong .env cho khung giờ đã định. Hai mode tạo đơn còn cần K6_ENABLE_PROD_WRITES=true.
3. Chạy từ root.

~~~sh
node tests/load/run.mjs
~~~

GET-only tăng đến 100 GET/s trong 10 giây, giữ 10 giây, rồi tăng dần theo các đoạn tối đa 500 GET/s trong 120 giây. Pha giữ tải chạy theo K6_STEADY_SECONDS, sau đó hạ về 0 trong 15 giây. Hai mode ghi dùng các pha 10/10/60 giây và hạ tải trong 30 giây. Giới hạn mỗi lượt là 5.000 GET/s và 500 lượt bắt đầu đặt/s. Xem số request, p95/p99, error rate và dropped iterations trong kết quả k6. read_ok đếm GET thành công, booking_accepted đếm đơn giữ ghế thành công, transactions_completed đếm lượt thanh toán đúng attempt, order COMPLETED và đủ vé VALID.

Để tính tốc độ trong pha steady, điền K6_METRICS_FILE=test-results/k6/metrics.json để dùng đầu ra JSON gốc của k6. Cộng các điểm có phase=steady rồi chia cho thời lượng steady thực đo. Với transactions_completed, lọc thêm finished_phase=steady để đếm các lượt bắt đầu và hoàn tất đều trong pha này.

## Mock VNPay cho full-flow

### Bài 100 đơn/s trên event 70fe3b1e

Giữ đích 100 lượt bắt đầu đặt/s trong 30 giây. Bài cần 7.730 ghế trống theo
lịch tăng và hạ tải, cùng ít nhất 1.289 buyer test riêng biệt chưa mua vé ở
event này. Hạn mức hiện tại là 6 vé mỗi buyer. File phiên đăng nhập có dạng
`{"buyers":[{"accessToken":"…","expiresAt":0,"email":"…@example.invalid"}]}`,
trong đó `expiresAt` là thời điểm hết hạn thực tế theo epoch ms.

~~~sh
node tests/load/prepare-purchase-fixture.mjs <buyer-sessions.json> <fixture.json>
~~~

Trỏ `K6_FIXTURE_FILE` tới file vừa tạo, đặt `K6_WORKLOAD_MODE=full-flow`,
`K6_BOOKING_RATE=100`, `K6_STEADY_SECONDS=30` và `K6_READ_RATE=0`.
Chạy `node tests/load/run.mjs inspect` trước khi phát tải để kiểm tra fixture.
Mỗi lượt cần làm mới phiên buyer và kiểm tra số ghế khả dụng.

Chạy mock trên **cùng máy với k6**. Mock nghe 127.0.0.1 và tự gọi IPN về K6_BASE_URL. Dùng file env riêng chứa K6_BASE_URL và hai cờ tải/ghi tương ứng cùng nhóm VNPAY_MOCK_* trong .env.example. Dùng merchant mock và khóa mạnh tạo riêng cho lượt test.

Nếu mock chạy trong Docker còn k6 chạy trên host, đặt `VNPAY_MOCK_BIND_HOST=0.0.0.0` trong env của mock và publish cổng Docker tại `127.0.0.1:18091:18091`. Tùy chọn này yêu cầu callback local, giữ phản hồi checkout 202 và xử lý IPN bất đồng bộ; mặc định mock vẫn chỉ nghe loopback. Không publish mock ra địa chỉ host công cộng.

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

## Mixed load: 2.000 GET/s + 200 lượt mua/s, steady 5 phút

Copy `tests/load/mixed.env.example` thành `test-results/k6/mixed.env` riêng của lượt đo.
Rate mua là lượt bắt đầu hành trình mỗi giây; không phải tổng HTTP request hoặc số vé hoàn tất mỗi giây.
Đích steady là 300 giây; ramp ban đầu 80 giây, ramp-down 30 giây, graceful drain tối đa 120 giây.
Hai scenario cùng bắt đầu và cùng pha steady. GET nền giữ mix service 75/10/5/5/5.
Polling Payment/Order/Ticket trong hành trình mua là traffic bổ sung ngoài 2.000 GET/s.

File ví dụ mặc định tắt quyền phát tải production/ghi. Chỉ bật `K6_ENABLE_PROD_LOAD=true`
và `K6_ENABLE_PROD_WRITES=true` trong file private khi đã chuẩn bị fixture, mock và cửa sổ chạy.
Runner nhận `--env-file`; đường dẫn env/fixture/metrics được resolve từ root repository,
không cần sửa `.env` của session tối ưu khác.

Fixture mixed cần đủ `events`, `paidOrders` cho GET và `seats`, `buyers` cho ghi.
GET fixture chứa đúng 10 event và các đơn test đã hoàn tất, token còn hạn.
Không dùng các đơn mới đang mua làm dữ liệu GET nền cố định. Bài hiện dùng SEAT_MAP.
Với lịch ramp này cần ít nhất 69.230 ghế còn trống và 11.539 buyer riêng nếu hạn mức
thực tế là 6 vé/buyer; `K6_PURCHASE_LIMIT` chỉ tính ngân sách fixture, không thay hạn mức server.
Token phải còn hạn ít nhất toàn bộ lịch chạy cộng drain (530 giây), nên chuẩn bị thêm dư địa.

```sh
node tests/load/prepare-purchase-fixture.mjs test-results/k6/buyer-sessions.json test-results/k6/mixed-fixture.json --env-file test-results/k6/mixed.env --read-fixture test-results/k6/read-fixture.json
node tests/load/run.mjs inspect --env-file test-results/k6/mixed.env
node tests/load/run.mjs --env-file test-results/k6/mixed.env
```

Lệnh prepare đọc API event/availability; inspect chỉ nạp và kiểm cấu hình k6, không phát tải.
Mock VNPay vẫn chạy riêng trên cùng máy phát tải theo phần hướng dẫn bên trên.
Không chạy production trước khi merchant/mock và delivery mock được cấu hình qua CD.
Không đưa fixture chứa token hoặc private env vào Git.

`K6_*_PREALLOCATED_VUS` là số VU khởi tạo; `K6_*_MAX_VUS` là trần mở rộng.
Trần ví dụ 20.000/scenario chỉ là ngân sách cấu hình, không phải số VU cần dùng hay bảo đảm
máy phát tải đáp ứng. Theo dõi CPU/RAM máy phát tải và `dropped_iterations`.
Bài full-flow hiện giữ VU trong lúc poll kết quả; nếu cần đo throughput đồng bộ độc lập,
phải gộp với thay đổi tách đối soát bất đồng bộ của session tối ưu trước khi kết luận sức tải.

Các metric cần đọc riêng:
- `booking_errors`: lỗi API tạo đơn/giữ ghế.
- `payment_errors`: lỗi tạo payment/link thanh toán sau khi tạo đơn thành công.
- `purchase_api_latency`: từ bắt đầu tạo đơn tới phản hồi tạo payment, lọc `success=true` khi tính latency thành công.
- `full_flow_errors`, `journey_latency`, `transactions_completed`: kết quả phát vé và độ trễ toàn hành trình.
- `read_errors`, `read_ok`, `dropped_iterations`: GET nền và khả năng phát đủ tải.

Không đổi tên các lỗi đối soát thành thành công khi replica chậm; hết deadline vẫn được ghi lỗi.
Lưu riêng thông lượng API accepted và số đơn/vé thực hoàn tất; không gọi 200 lượt bắt đầu/s là 200 vé hoàn tất/s.

Các file này đang được sửa song song ở session tối ưu. Khi merge, đối chiếu lại schedule,
ngân sách fixture, cách tạo idempotency key và contract đối soát; không chép đè nguyên thư mục.

### Cấu hình checkout mock ở production cho đợt mixed load

ConfigMap Payment trong branch này trả `http://127.0.0.1:18091/checkout`;
`SPRING_APPLICATION_JSON.vnpay` tham chiếu các biến URL/merchant/hash secret để
đồng bộ cấu hình với env mà CD cấp. Kích hoạt sau khi merge/deploy Payment.
Khởi động `vnpay-mock.mjs` trên chính máy chạy k6, với cùng `VNPAY_TMN_CODE` và
`VNPAY_HASH_SECRET` của Payment được điền tương ứng vào `VNPAY_MOCK_TMN_CODE` và
`VNPAY_MOCK_HASH_SECRET` trong file private. Không đổi/chia sẻ khóa trong Git hoặc log.
Mock env cũng cần `K6_BASE_URL`, hai cờ cho phép production/ghi và `K6_VNPAY_MOCK_URL`
như file mixed load. URL loopback do k6 mở; Payment server không gọi loopback này.

Đây là checkout cho máy phát tải; trình duyệt trên máy khác sẽ không truy cập mock đó.
Mock gửi IPN tới URL production qua HTTPS và xác minh chữ ký; Payment vẫn xử lý IPN,
outbox và phát vé thực trong hệ thống. Chưa hỗ trợ mô phỏng hoàn tiền.
Sau cửa sổ test, đổi `VNPAY_PAYMENT_URL` về URL sandbox qua CD trước khi dùng web
thanh toán tương tác trở lại. API refund vẫn trỏ sandbox và không nằm trong bài mua vé này.

## Chạy benchmark qua SSH và lấy một báo cáo Markdown

```bash
cd /d/DATN/flash-ticket-platform
bash test.sh 2000 150 200
```

Script ghi một file `test-results/k6/benchmark-<UTC>-<pid>.md`; khi kết thúc console chỉ in link tuyệt đối đến file. Báo cáo gồm request/latency từng API (toàn lượt và steady), throughput và latency nghiệp vụ từ DB, backlog, CPU/RAM, Redis latency, disk I/O, CPU worker, threshold, log và dữ liệu mẫu chi tiết trong các mục mở rộng. Không cần ghép các file JSON local nữa; artifact gốc trên k6 vẫn giữ nguyên.

Lỗi preflight trong Node hoặc test không đạt threshold vẫn tạo báo cáo và giữ exit code lỗi. Metric thiếu là `N/A`, latency không có mẫu không coi là 0. HTTP thành công không đồng nghĩa đã thanh toán/phát vé; p95/p99 API có thể gồm response lỗi. Script không phát tải mới chỉ vì mở báo cáo. Kiểm tra renderer offline: `node --test tests/load/markdown-report.test.mjs`.

### Dashboard k6 trực tiếp và HTML

`bash test.sh 2000 150 200` mặc định bật dashboard k6 trên EC2 và mở SSH tunnel tới `http://127.0.0.1:5665` ở máy đang chạy script. URL được in một lần khi bắt đầu; dashboard có dữ liệu sau khi k6 thực sự phát tải, không phải lúc đang refresh token. Không cần mở cổng public AWS hoặc bật Grafana.

Sau bài test, HTML tự được tải về `test-results/k6/dashboard-<UTC>-<pid>.html`. Console cuối vẫn chỉ in link Markdown; trong Markdown có link mở HTML của đúng lượt đó. Dashboard live chỉ tồn tại trong lúc k6 chạy; HTML có thể xem lại. Đây là số liệu k6, không tự có biểu đồ CPU/RAM/DB của hệ thống đích; các mẫu tài nguyên vẫn nằm trong Markdown.

K6 có thể chờ thoát khi vẫn còn trình duyệt kết nối dashboard: đóng tab dashboard sau khi biểu đồ báo test kết thúc để script tiếp tục lưu kết quả. Nếu không cần dashboard live/HTML, dùng `K6_DASHBOARD=0 bash test.sh 2000 150 200`. Nếu cổng5665 local bận, dùng `K6_DASHBOARD_PORT=5666 bash test.sh 2000 150 200`. `K6_PREFLIGHT_ONLY=1` không bật dashboard và không benchmark.

Runner `/opt/k6/tests/load/run-continue.mjs` cần forward sáu biến `K6_WEB_DASHBOARD*` giống `tests/load/run.mjs`; inspect phải lọc các biến này. Runner đã được đồng bộ riêng trên máy phát tải, không thay image hoặc cấu hình ứng dụng production. Kiểm tra offline: `node --test tests/load/markdown-report.test.mjs tests/load/dashboard-runner.test.mjs`.
