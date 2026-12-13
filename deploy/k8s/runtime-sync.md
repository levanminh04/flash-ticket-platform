# Đối chiếu cấu hình prod ngày 13/12/2026

Nguồn đối chiếu: Kubernetes API trên control plane lvm1112, qua SSH `ft84`.
Đây là snapshot cấu hình, không phải cam kết trạng thái Ready hay hiệu năng tải.

CD dùng `_deploy-service.yml`, apply trực tiếp manifest từng service; không dùng
renderer `k6-full-flow` legacy. Không apply cả cây `deploy/` hoặc kích hoạt lại
profile/Compose recovery cũ: topology, physical standby và danh sách node của
các runbook đó đã lỗi thời sau khi tách DB sang logical replication.

## Các cấu hình giữ nguyên qua CD

| Service | HPA min/max |
| --- | --- |
| Gateway | 10/10 |
| Booking | 12/14 |
| Payment | 12/14 |
| Ticket | 14/14 |
| Event | 2/10 |
| User | 5/5 |
| Assistant | 1/2 |

- Booking dùng RollingUpdate, maxUnavailable=1, maxSurge=0.
- Ticket request CPU=100m; không thêm CPU limit.
- Event dùng topology spread ScheduleAnyway; ConfigMap writer pool=1.
- Keycloak giữ một replica, cache local, pool initial/min/max=2.
- Headlamp đặt trên `ft-lvm1112-1`; workflow chọn control plane theo label.
- Traefik giữ DaemonSet, chọn node có `flash-ticket.io/ingress=true`,
  request 100m/128Mi, limit RAM 512Mi. Workflow ingress dùng danh sách label
  hiện có, không thêm lại worker đã chuyển thành DB hoặc thuộc account đã bỏ.
- Redis/RabbitMQ StatefulSet trong cluster giữ replicas=0; dịch vụ chạy Docker
  riêng tại 10.110.1.13. Không bật lại bản trong cluster khi deploy ứng dụng.
- Services, Ingress, PDB và phần manifest workload được khai báo trong Git đã
  được so với API. Image digest, annotation rollout và số replica do HPA quản
  lý được xử lý riêng; 1024Mi và 1Gi là cùng giới hạn bộ nhớ.

## Delta chủ đích: pool ghi Booking/Ticket

| Service | Primary | Writer sau CD | Reader |
| --- | --- | ---: | ---: |
| Booking | 10.90.1.222:5432 | 8 | 2 |
| Payment | 10.90.1.125:5432 | 8 | 2 |
| Ticket | 172.31.32.23:5432 | 8 | 2 |

Reader chung tại 10.110.1.12; Event/Keycloak vẫn dùng primary 10.110.1.11.
Pool 8 của Booking/Ticket là thay đổi đã duyệt tại PR #133, chưa có hiệu lực
qua lượt CD lỗi. Secret live đang là writer=6 cho hai service này, ưu tiên hơn
ConfigMap live cũ (Booking=3, Ticket=4). Không copy các giá trị fallback cũ trở
lại Git. Nguồn env trong GitHub đã chuẩn bị writer=8, reader=2 cho lượt CD tới;
không lưu thông tin xác thực trong tài liệu này.

## Lỗi kubeconfig

Remote shell chạy bằng ubuntu không đọc được kubeconfig root-only sau khi đổi
control plane, khiến kubectl gọi localhost:8080. Workflow chạy shell Kubernetes
qua `sudo -n env KUBECONFIG=/etc/rancher/k3s/k3s.yaml bash ...`; native deploy
kiểm tra đọc được kubeconfig và truy cập namespace trước khi apply. Giữ nguyên
quyền file kubeconfig, không mở quyền đọc công khai.
