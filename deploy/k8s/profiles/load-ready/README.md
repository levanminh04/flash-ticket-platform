# Deploy ít pod, làm ấm trước khi test tải

Tất cả service có HPA dùng minReplicas=1 và maxReplicas=15. CD không tự áp profile nâng sẵn số pod sau deploy. Frontend, Keycloak và Discovery giữ cấu hình 1 replica hiện có.

File hpa.yaml trong thư mục này đồng bộ mức 1–15 với HPA cơ sở, không còn được CD tự apply.

Trước mỗi lần test tải, tăng tải làm ấm dần, theo dõi HPA và chờ số pod cần thiết Ready rồi mới bắt đầu pha đo. Min=1 là mức tối thiểu, HPA vẫn có thể giữ nhiều pod khi tải hoặc thời gian ổn định scale-down còn hiệu lực.
