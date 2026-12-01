# k6 — Flash Ticket load harness

## Trạng thái và phạm vi

Native runner trên Windows, Node>=22.23.1 và k6 **1.7.1**. Hai tiến trình k6 ngoài cluster chạy đồng thời: đọc và chạy workload được chọn. Không sửa Java/K8s; Compose chưa được nghiệm thu và runner từ chối chế độ đó thay vì tự fallback. Full-flow hiện chỉ có model/report/recovery contracts; checkout tự động đang bị chặn bởi protocol gate nêu dưới đây.

**Không chạy ngay trên prod chỉ vì unit tests pass.** Cần cấu hình root `.env`, xác minh quyền quan sát/stop, pilot fixture, smoke giữ/hủy đúng ghế và calibration máy phát tải. Không tạo thủ công các file proof để vượt gate.

## Hai workload riêng: booking-hold và full-flow

`booking-hold` giữ nguyên hợp đồng/lịch cũ bên dưới: một POST giữ ghế, tối đa level 9. `full-flow` là workload version `full-flow-v1`, không thay nghĩa các level hold-only:

| Level full-flow | GET nền/s | Journey starts/s |
| --- | ---: | ---: |
| 1 | 100 | 5 |
| 2 | 500 | 10 |
| 3 | 1.000 | 25 |
| 4 | 2.500 | 100 |
| 5 | 5.000 | 250 |
| 6 | 5.000 | 375 |
| 7 | 5.000 | 500 |

**Journey starts/s không phải transactions completed/s.** Chỉ tính completed khi quan sát được charge đã accepted, order khớp ở trạng thái `COMPLETED` và đủ bộ ticket `VALID` khớp event/order item/ghế. HTTP 200, payment URL, Return URL hay IPN acknowledgement riêng lẻ không phải bằng chứng hoàn tất. Report tách starts, các mốc booking/payment, unique completions theo thời điểm hoàn tất, steady-start cohort, backlog, p95/p99 và observation/drop validity.

Full-flow dùng ghế mua riêng; ghế đã mua không tái sử dụng (purchased seats are depleted, never recycled). Payment đã bắt đầu, trạng thái UNKNOWN, ticket issuance đang chạy hoặc thiếu bằng chứng giữ unresolved; timeout sau mutation/ambiguous payment và late IPN cũng không tự giải quyết: không retry charge, cancel đơn hay coi ghế đã release. Recovery chỉ đọc journal, không replay order/payment/checkout mutation.

**Blocker hiện tại:** tài liệu VNPay public không xác nhận HTTP protocol để merchant tự động hoàn tất phần khách hàng xác thực. Harness giữ adapter fail-closed với `CHECKOUT_PROTOCOL_UNVERIFIED`; không bỏ OTP, ký IPN thay khách, giả Return hay gọi endpoint đoán. Email chỉ được phép qua test-email route đã xác minh và cờ xác nhận riêng. Vì vậy full-flow plan/doctor là offline; prepare/seed/smoke/run bị gate. Calibration loopback hold-only không được tái dùng làm proof full-flow; profile browser có calibration riêng nêu bên dưới, cũng không chứng minh provider/network readiness.

`No sandbox or production campaign` được chạy bởi unit/integration suite này. Test k6 thật chỉ gọi fixture HTTP trên loopback. Việc chạy pilot VNPay sandbox, seed hoặc campaign là một thao tác riêng, cần giao riêng và phải qua protocol/email/fixture/seat/calibration/stop gates.

## API-first browser hybrid

Profile `full-flow-browser` / `full-flow-browser-v1`: API/PKCE login BUYER ở prepare → `POST /api/v1/orders` → `POST /api/v1/payments` → **browser chỉ VNPay** hosted sandbox form/click/OTP → API GET order/payment/tickets. Không browser login, seat map hoặc checkout frontend. Không truyền app bearer/cookie vào provider.

- Hai engines: read HTTP trên **6565**, booking browser trên **6566**. Local fixture/calibration chỉ **18090**; occupied => fail, không đổi port. Windows hiện được hỗ trợ cho process ownership.
- Root `.env`: `K6_BROWSER_ENABLED`, `K6_BROWSER_PREALLOCATED_VUS`, `K6_BROWSER_JOURNEY_RATE`, `K6_BROWSER_EXECUTABLE_PATH`. Rate/VU explicit, không default hoặc tự tăng. Giữ default `booking-hold`, browser=false; template để trống budgets/path/card/OTP. Không CLI rate/secret override.
- Browser budget độc lập: GET target theo bảng full-flow, tối đa 5.000/s; offered browser journey rate từ cấu hình, tối đa 500 starts/s. Không hứa 500 completed/s. Campaign 10/10/60/30/30s, deadline journey 60s, poll 2s tối đa 30 lần, drain 60s.
- Smoke riêng tối đa **3 journeys**, 1 VU mỗi engine, 3 shared iterations, maxDuration 180s, drain 60s; không target throughput. Session smoke chỉ 1 BUYER. Recovery `smoke` chọn `<runId>-fb-smoke`; campaign dùng `full-flow-browser-level-1` … `full-flow-browser-level-7`.
- `provider-input.json` private chỉ booking worker; không read/prepared/report/argv. Không log raw URL/error/console, card/OTP/token/cookie; không screenshots/video/traces. Không commit hoặc upload private output.
- Production UI gate: private `vnpay-ui-contract.json` + `vnpay-ui-proof.json` trong fixture dir, fixed selectors, exact sandbox host, hash/version/target/evidence khớp, scope `vnpay-sandbox-ui`, tuổi <=24h. Local proof không mở production gate. Production hiện luôn **BLOCKED** bởi `BROWSER_NETWORK_CONTAINMENT_UNVERIFIED`: chưa chứng minh request đầu popup/service worker bị chặn trước network ở k6 1.7.1. UI proof không được vượt gate này. Chưa có approved provider selector/popup/redirect pilot thì cũng **BLOCKED**; không tự đoán selector/endpoint, giả Return/IPN hoặc bypass OTP.
- Calibration hybrid dùng real Chromium + local card form + API evidence, hai engines và journal overhead. Proof chỉ `local-generator-only`, bind fixture/config/version/browser rate/VU/path/selector hash, expires 24h; thiếu throughput, drops hoặc stop proof => verified=false. Không chứng nhận provider hay Internet capacity, không tăng budget để làm proof đạt.
- Counter `browser_journey_started/completed/failed/ambiguous`, `browser_ui_started/finished`; latency `browser_journey_latency`, `browser_ui_latency`. API booking latency/error riêng, không áp hold latency lên thời gian provider. Report: offeredRate/vus/starts/completed/failed/ambiguous/backlog/drops, completedSteadyPerSecond, steadyStartCohort, p95/p99 UI/journey. UI finish/Return không tính completion.
- Stop: runner tạo private `browser-runtime-<uuid>` TMPDIR, kiểm Windows process command-line marker sau k6 exit; `browserProcessesStopped` phải true trước workersStopped/cleanup. Không kill Chrome người dùng theo tên/port. Crash recovery thiếu marker/query lỗi/còn process => block; không replay payment hoặc tự cancel ambiguous payment. Ghế mua consumed, unresolved chặn lượt sau.

Thứ tự khi được giao runtime riêng: doctor → plan → local calibrate → approved UI proof/pilot fixture & buyers → smoke → fixture đủ budget → campaign → cleanup/report. Các lệnh seed/smoke/run/cleanup có side effect; không được tự chạy chỉ vì test local xanh. HTTP `full-flow` vẫn giữ `CHECKOUT_PROTOCOL_UNVERIFIED`, không fallback sang browser. Browser pilot/campaign thật chưa chạy và cần architecture readiness cùng phê duyệt riêng.

Nguồn ghim: [Grafana hybrid](https://grafana.com/docs/k6/latest/using-k6-browser/recommended-practices/hybrid-approach-to-performance/), [page.route](https://grafana.com/docs/k6/latest/javascript-api/k6-browser/page/route/), [k6 v1.7.1 browser launch/TMPDIR](https://github.com/grafana/k6/blob/v1.7.1/internal/js/modules/k6/browser/chromium/browser_type.go). Source/API không thay nghiệm thu provider runtime.

## Mục tiêu/lịch

| Level | GET/s | Booking intents/s |
| --- | ---: | ---: |
| 1 |100|5|
| 2 |500|10|
| 3 |1.000|25|
| 4 |2.500|100|
| 5 |5.000|250|
| 6 |7.500|375|
| 7 |10.000|500|
| 8 |10.000|750|
| 9 |10.000|1.000|

Mỗi run bắt đầu0 → ramp10s tới100/5 → hold10s → ramp60s tới target → steady30s → ramp-down30s về0 → drain<=30s. Không bật thẳng target và không hủy đơn trong bất kỳ phase phát tải/drain nào. Bậc lỗi/invalid/unresolved cleanup thì dừng chiến dịch.

10event,3hot nhận60% intent (20%/event),7cold chia40%. Ghế khác nhau theo từng intent, nhiều request vẫn vào cùng event/sector; **không chứng minh same-seat contention**. Buyer được tái sử dụng tuần tự theo VU với purchaseLimit test đủ budget; VU không đồng nghĩa tổng số người duy nhất.

Read mix: home10%, list/search30%, detail30%, availability25%, categories2,5%, venues2,5%. List không tải map; detail giữ map như frontend. Nội dung GET kiểm theo sample1%/endpoint và sample đầu; mọi response vẫn kiểm HTTPstatus. Không gọi đây là kiểm100%contract. Không cache-busting/flushRedis.

## Chuẩn bị

Cài dependency test harness (không chạy install scripts):

```powershell
npm --prefix tests/load ci --ignore-scripts
```

Chạy toàn suite, gồm k6 thật với HTTPmock loopback nhỏ; test không gửi prod:

```powershell
npm --prefix tests/load test
```

Chỉ dùng **root `.env`**, tham khảo blockK6 trong root `.env.example`. Không truyền rate/secret bằngCLI/envtạm. Những nhóm bắt buộc cần xác minh:

- `K6_OIDC_ISSUER`, frontendclient/redirect chính thức; không bật directgrant hoặc dùng admin-cli để giảbuyer.
- Fixture/run IDs, venue hiện có, fee và bốn mốc sale/event cụ thể.
- VU preallocation sau calibration, maxBuyers/totalSeats/privateOutputMiB explicit.
- Kubeconfig/context và NICadapter; quyền chỉ đọc pods/nodes/deployments/HPA/top; không đọcSecrets.
- Provision client hiện có được phép tạoBUYER và tài khoản ứng dụng Organizer/Admin đúng môi trường.
- `K6_ENABLE_PROD_WRITES`/`K6_ENABLE_PROD_LOAD` mặc địnhfalse. True không thay approval công cụ hay scope user.

Output credentials/token/journal dưới `test-results/k6/<fixture>/`, đãgitignore; ACL chỉ user hiện tại trênWindows,0700/0600POSIX. Không commit/upload/lograw/đọc credential của task khác.

## Các lệnh

Kiểm tra readiness (chỉ đọc; thiếu cấu hình sẽ liệt kê tên biến, không in secret):

```powershell
node tests/load/cli.mjs doctor
```

Calibration local bằng hai k6 worker thật, mock HTTP loopback cố định **18090**; occupied thì dừng, không đổi cổng. Chạy theo `K6_MAX_LEVEL` và VU budget trong root `.env`. Ghi proof hạn 24 giờ, ràng buộc cấu hình; CPU/RAM guard, dropped iterations hoặc thiếu rate làm proof không đạt. Đây **không phải chứng nhận TLS, payload seat map hay băng thông Internet tới prod**. Mock và máy phát chia sẻ CPU. Mỗi level prod vẫn phải qua observation/rate/cleanup gates.

```powershell
node tests/load/cli.mjs calibrate
```

Thứ tự vận hành hold-only khi được giao riêng: điền `.env` → doctor/plan → calibrate → seed-buyers → seed-events (pilot) → smoke → seed-events (generation đủ bậc) → run → report. Bắt đầu `K6_MAX_LEVEL=1`; không nâng level nếu máy phát/fixture không đủ. Seed/smoke/run/cleanup có mutation trên target; plan/doctor/calibrate không tạo dữ liệu prod. Full-flow hiện không đi qua seed/smoke/run vì `CHECKOUT_PROTOCOL_UNVERIFIED`; không dùng proof hold-only để mở gate đó.

Các lệnh thay đổi fixture được khóa chung `operation.lock`. Launcher chết được thu hồi khóa chỉ khi OS xác nhận PID không còn; PID còn sống/tái sử dụng hoặc khóa hỏng thì fail-closed. Run trước chưa cleanup xong chặn prepare/seed-events/smoke/run mới. Không xóa khóa bằng tay khi k6 còn chạy.

Plan offline, không network/mutation:

```powershell
node tests/load/cli.mjs plan
```

Provision buyer số lượng theo bookingVU budget, không cấpADMIN/ORGANIZER, không email:

```powershell
node tests/load/cli.mjs seed-buyers
```

Seed đầu tiên chỉ tạo **pilot3ghế/event**. Sau smoke+cleanup đạt mới cho tạo generation theoK6_MAX_LEVEL. EventSEATED workflow: DRAFT → map chưa type → sector tickettype → map gán type → submit → approve → publish. Không DB/broker shortcut. Published event không thể tăng ghế; cần generation mới trong totalbudget hoặc reuse generation đủ lớn sau releaseverified.

```powershell
node tests/load/cli.mjs seed-events
```

**Cảnh báo:** PUBLISHED event test có thể xuất hiện trên catalog thật. Nhãn `[K6 TEST — KHÔNG THANH TOÁN]` không chặn người thật thanh toán. Dừng khi thấy tương tác không thuộc fixture; không tự hủy event/xóa dữ liệu.

Chuẩn bị token/manifest của level hiện cấu hình, GET/me ngoài đo:

```powershell
node tests/load/cli.mjs prepare
```

Smoke tối đa1GET/s+1booking/s, vài intent; cleanup chỉ sau cả2worker ngừng:

```powershell
node tests/load/cli.mjs smoke
```

Campaign tăng dần; cần local calibration đúng cấu hình trong 24 giờ và smoke evidence đúng target, đã cleanup trong 24 giờ. Không tạo proof bằng tay. Mỗi level vẫn đo host/cluster/mạng thực; local calibration nhỏ không thay việc nghiệm thu payload/bandwidth production. Nếu không đủ máy phát thì dừng ở mức thực phát, không coi đó là capacity backend.

```powershell
node tests/load/cli.mjs run
```

Đối soát sau crash bằng intent/lifecycle và danh sách đơn đúngbuyer; không POSTcreate lại để đoán kết quả. Cleanup có thể lâu hơn test vì10mutation/s và nhiều đơn. Không xóa user/event/order, purgebroker hoặc releaseDB.

```powershell
node tests/load/cli.mjs cleanup
```

Báo cáo levelK6_MAX_LEVEL, không gộp warm-up vào steady:

```powershell
node tests/load/cli.mjs report
```

Để recovery smoke, đặt `K6_RECOVERY_RUN=smoke` trong root `.env`; hold-only recovery dùng `level-1` … `level-9`, full-flow dùng `full-flow-level-1` … `full-flow-level-7` (trống thì lấy level theo mode và `K6_MAX_LEVEL`). Cleanup đọc manifest và lifecycle journal ngay cả khi chưa có result-private.json. Sau crash, nếu không có bằng chứng stopped, phải không còn bất kỳ k6 process nào trên máy trước khi cleanup; CLI không kill process lạ. Journal bị cắt/mâu thuẫn hoặc request timeout không tìm thấy order vẫn unresolved, không replay create hay sửa proof để bỏ gate. `report` dùng cùng lựa chọn run; nếu crash trước kết quả cuối, đọc checkpoint định kỳ và lifecycle journal, luôn đánh **ABORTED**. Checkpoint có thể thiếu đoạn cuối; không suy PASS/capacity từ metrics không đầy đủ.

## Tài nguyên và bảo vệ

- Ghế lý thuyết cảrun: **75×bookingRate+225**; target1.000 cần75.225intent, khoảng90.270ghế với20%dự phòng trước cushion/per-event rounding. Không chỉ30.000ghếsteady.
- Seed theo bậc; trên 1.000 ghế/event bắt buộc khai báo `K6_MAX_SEED_PAYLOAD_KIB` từ giới hạn hạ tầng đã kiểm. Runner ước lượng JSON seat-map trước mutation và từ chối vượt ceiling. Ceiling này không tự chứng minh snapshot broker/disk headroom: vẫn phải kiểm các giới hạn đó trước publish fixture lớn. Không nới giới hạn hoặc thêm pool Pod để đạt số đo.
- HTTPtimeout10s, phase140s+drain30s. Cổngcontrol loopback **6565/6566**, occupied=>stop, không đổiport. Nodehttp native cho6566 vì Fetch chặn SANEport.
- Paused engines được nhả song song; clock thực lấy từk6. Skew>250ms hoặc overlapsteady<29,75s =>INVALID; không dùng timestamplauncher thay measuredclock.
- CPU>=80%, RAM>=85%, networkcapacityunknown/saturated, PodReady/restart/Nodepressure hoặc observationstale/revisiondrift =>stop. Guard không bảo đảm không ảnh hưởngprod.
- Stopk6 không chứng minh requestinflight rollback. Journalfailed/forcedstop phải đối soát và giữ unresolved khi không có bằng chứng.

## Đọc kết quả

Phân biệt offered, starts, unique201orders/s và errors. 1.000POST/s nhưng990orders/s phải báo990. Duplicateorder/seat chưarelease làfailure, khôngsuccess2lần. `dropped_iterations` và runnerbãohòa làm runinvalid, chưa xác địnhSUTcapacity.

p95read<1s/p99<2s; Bookingp95<2s/p99<4s; unexpectederrors<1%; starts>=99%target/drops0. Completedtrongsharedsteady và cohortbắtđầutrongsteady nhưngxongsau được tách riêng.30s không chứng minhsustainedcapacity/paymentE2E/renderLCP.

## Giới hạn còn phải kiểm trước prod

- Root.env prod, quyềnKeycloak/Organizer/Admin và budget chưa được điền/tự đoán.
- Calibration local đã có producer; chưa chứng minh tải với payload production/HTTPS. Compose mode không được hỗ trợ trong bản Native.
- Pilot/smoke thật, payload/broker/disk headroom trước seed lớn và cấu hình target chưa nghiệm thu. Recovery journal cắt/lost request vẫn dừng fail-closed; không cam kết tự giải quyết mọi crash.
- API đọc chỉ chứng minh invariant trong dữ liệu quan sát được; không hứa đã kiểm toànDB hoặc phát hiện mọi tương tácngườithật trênevent.
