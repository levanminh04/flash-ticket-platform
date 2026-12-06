# Phục hồi PostgreSQL và Keycloak

Keycloak dùng URL hai host, `targetServerType=primary`: chỉ kết nối host có quyền ghi.
Secondary ft176 không tự promote; URL nhiều host không biến secondary thành DB ghi được.

## Cấu hình một lần

- GitHub Actions Secret `FT176_SSH_PRIVATE_KEY`: khóa SSH được phép vào `ubuntu@54.79.173.176`, có quyền sudo Docker.
- Actions Variable `FT176_SSH_KNOWN_HOSTS`: host key đã xác minh của `54.79.173.176`.
- Giữ credential Keycloak trong `ENV_KEYCLOAK`; URL DB do Deployment quản lý, key `KC_DB_URL` cũ được pipeline lọc bỏ khỏi Secret.

## Khi primary chết

1. Dừng hoặc cô lập primary ft197 ở tầng hạ tầng, đảm bảo không thể nhận ghi kể cả khi kết nối trở lại. `NotReady` hoặc timeout chưa đủ để xác nhận điều này.
2. Chấp nhận điểm dữ liệu cuối đã replay ở ft176; thay đổi chưa replicate có thể mất.
3. Trên nhánh `main`, chạy workflow **CD**: `action=postgres-promote`, `service=keycloak`, `primary_fenced=PRIMARY_FENCED`, `publish_only=false`.

Workflow promote **toàn bộ PostgreSQL instance**, bỏ chờ standby cũ để ghi được, cập nhật Compose cho phép khởi động sau promote, rồi dùng job deploy hiện có để restart Keycloak và chờ Ready. Không chạy action này từ push thông thường.
Trước promote, workflow thêm rule `hostssl` cho `keycloak_admin` vào `keycloak_db` từ Docker bridge gateway `172.17.0.1/32`, kiểm tra cú pháp HBA và reload. Keycloak bắt buộc kết nối TLS bằng `sslmode=require`. Rule nằm trước các dòng reject và không thêm trùng khi chạy lại.
Không áp dụng cho riêng `keycloak_db`. Các service đang bật `postgres-read-only` vẫn giữ profile đó cho tới khi cấu hình được đổi qua CI/CD.

## Khi primary cũ trở lại

Giữ primary cũ bị cô lập; đồng bộ lại nó từ ft176 bằng quy trình rejoin trước khi cho chạy secondary.
Không tự đổi URL về primary cũ hoặc cho hai instance cùng nhận ghi. Chuyển ngược vai trò là thao tác riêng.
Sau promote, ft176 tạm không có standby đồng bộ; cần bổ sung lại replica để phục hồi khả năng dự phòng.
