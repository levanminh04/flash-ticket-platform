# Browser pilot VNPay sandbox — bị chặn trước giao dịch

Ngày: 2026-11-30.

## Phạm vi được duyệt

- Người dùng duyệt thử browser pilot tối đa 3 giao dịch VNPay sandbox, không tải nền/campaign.
- Dùng Chrome DevTools MCP trong phiên Chrome hiện có theo convention dự án.
- Không live payment, giả IPN/Return, bỏ OTP, restart/deploy hạ tầng, commit hoặc push.

## Bằng chứng

- Mở tab phục vụ task tới target `https://flashticket.sondimid.cloud/`.
- Document request: `GET /` → **HTTP 503**.
- Browser snapshot: heading **503 Service Temporarily Unavailable**, nội dung **nginx**.
- Đây là bằng chứng trang đích chưa truy cập được tại lần thử này; chưa xác định nguyên nhân hoặc thành phần hạ tầng lỗi.

## Điều kiện cấu hình chưa có

Kiểm tra root `.env` chỉ xuất tên biến/trạng thái, không xuất credential:

- Chưa đặt `K6_VNPAY_SANDBOX_ENABLED`, `K6_TEST_EMAIL_ROUTE_CONFIRMED`, `K6_WORKLOAD_MODE`.
- Chưa có `K6_VNPAY_TEST_CARD_NUMBER`, `K6_VNPAY_TEST_CARDHOLDER`, `K6_VNPAY_TEST_ISSUE_DATE`, `K6_VNPAY_TEST_OTP`.
- Không có thư mục fixture dưới `test-results/k6`; chưa có fixture/buyer pilot được chứng minh sẵn dùng. Chưa đăng nhập hoặc kiểm tra fixture qua UI vì HTTP 503.
- `K6_ENABLE_PROD_WRITES=false`, `K6_ENABLE_PROD_LOAD=false`; giữ nguyên, không sửa root `.env`.

Không đồng nhất cấu hình chưa có với việc runtime merchant chắc chắn sai: merchant sandbox và tuyến email runtime chưa được kiểm chứng.

## Kết quả

- **BLOCKED, chưa thực hiện checkout** — không phải test payment thất bại.
- Đơn tạo mới: **0**; payment tạo mới: **0**; giao dịch sandbox: **0/3**.
- Không seed/cleanup, không thử thẻ/OTP, không sửa hạ tầng hoặc chạy load.
- Chưa có bằng chứng UI automation VNPay chạy được hoặc buyer-visible completion.

## Điều kiện tiếp tục

- Trang ứng dụng hoạt động lại; việc chẩn đoán/sửa 503 là ngoài thao tác pilot hiện tại.
- Xác định buyer/event/ghế test được phép dùng, dữ liệu sandbox trong root `.env`, merchant/payment URL thực sự là sandbox và email nhận vé test được phép.
- Sau đó thử tuần tự trong budget tối đa 3 giao dịch; không replay mutation khi kết quả mơ hồ. Đối chiếu payment accepted + order COMPLETED + vé VALID, không dựa riêng Return page.
