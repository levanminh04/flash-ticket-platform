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
| Event | 4/10 |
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
Pool được khai báo tường minh bằng `env.valueFrom.configMapKeyRef` trong
Deployment của Booking/Payment/Ticket. Các mục này ưu tiên hơn `envFrom` Secret;
không được suy pool hiệu lực chỉ từ Secret. Trước bản sửa này Payment thực chạy
writer=4 dù Secret=8. Booking đang rollout 3→8; Ticket đã rollout lên 8. Cả ba
ConfigMap hiện đặt writer=8, reader=2. Không lưu thông tin xác thực trong tài liệu.

## Lỗi kubeconfig

Remote shell chạy bằng ubuntu không đọc được kubeconfig root-only sau khi đổi
control plane, khiến kubectl gọi localhost:8080. Workflow chạy shell Kubernetes
qua `sudo -n env KUBECONFIG=/etc/rancher/k3s/k3s.yaml bash ...`; native deploy
kiểm tra đọc được kubeconfig và truy cập namespace trước khi apply. Giữ nguyên
quyền file kubeconfig, không mở quyền đọc công khai.


## Điều tra benchmark 19:56 ngày 13/12/2026

Lượt `test-20261213T125616Z-4059`, steady 300 giây; bài chạy trùng CD đang
rollout Ticket. Không coi đây là phép đo ổn định sau CD.

- Log Event trong khoảng benchmark có hàng nghìn Redis QueryTimeoutException,
  SQLTransientConnectionException và TransactionTimedOutException; Gateway ghi
  DEPENDENCY_UNAVAILABLE/DEPENDENCY_TIMEOUT cho route Event. Event và một Ticket
  bị restart exit143, không phải OOMKilled.
- Đối chiếu password Docker, Kubernetes Secret và env pod cho kết quả khớp;
  probe AUTH/PING từ pod Event trả OK/PONG. Redis SLOWLOG trống. Counter WRONGPASS
  tích lũy không chứng minh credential của các pod hiện tại sai.
- RabbitMQ hiện không backlog/DLQ và không thấy alarm trong log khoảng benchmark.
  Không có lịch sử queue depth đủ để khẳng định đỉnh backlog trong bài.
- Join timestamp của 49.075 order giữa primary Payment/Ticket: p95 từ xác nhận
  đến tạo command 10,807s; command đến published_at 0,713s; published_at đến
  issuance.created_at 81,058s; issuance.created_at đến completed_at 0,193s.
  Đoạn 81s gồm thời gian trong broker, consumer buffer, chuẩn bị và chờ connection
  trước INSERT; không được gán toàn bộ cho broker khi chưa có receive timestamp.
  published_at được ghi sau broker confirm nên một số delta rất nhỏ có thể âm.
- Query claim Ticket dùng index outbox_pending_idx; sau drain chạy khoảng 0,18ms.
  Kết quả sau drain không chứng minh query có cùng độ trễ khi chịu tải.
- Nhiều worker CPU chạm 100% trong mẫu. Không tăng pod hàng loạt hoặc kết luận
  thiếu RAM chỉ từ mức sử dụng toàn cụm.

Delta triển khai: sửa Payment ConfigMap 4→8; Ticket concurrency 2→4 (56 consumer
ở 14 pod, pool ghi trần 112 connection so với max_connections=150); Event min
2→4, scale-up 3 pod/30s. Liveness Event/Ticket giữ endpoint kiểm tra nhưng timeout
3→10s và failureThreshold 3→6; readiness/startup không thay đổi. Đây là dung sai
cho quá tải tạm thời, không phải bỏ probe hoặc sửa nguyên nhân Redis timeout.

Cần kiểm chứng sau CD: mọi pod dùng cùng revision/pool, không restart mới;
benchmark cùng tải và thời lượng, ghi queue depth/unacked cùng thời gian, so
GET success/s và error rate, p95/p99 API, p95 trước consumer và thời gian phát vé.
Chưa kết luận phần Redis timeout đã được giải quyết chỉ từ dry-run manifest.


Bài chẩn đoán chỉ đọc hữu hạn (60 giây, home/list, ramp tới 2.000/s) sau điều tra:
50.177 request, HTTP lỗi 41/50.177 = 0,08%, p95 1,27s, p99 1,52s; dropped=5.572,
maxVUs=800. Không đạt tải đỉnh nên không coi là pass 2.000 GET/s. Không có luồng
ghi trong bài này, không thay thế phép đo mixed flow. Counter ENA
bw_out_allowance_exceeded trên broker giữ 30.456 trước/sau bài; không lấy counter
lịch sử đó làm bằng chứng broker bị giới hạn băng thông trong lần chẩn đoán.

## Rollout nhiều pod cùng lúc, không cần surge

Gateway, Booking, Payment, Ticket, Event và User dùng `maxUnavailable: "99%"`, `maxSurge: 0`. Với 2–100 replica, controller cho phép hạ tối đa N−1 pod cũ trước để tạo chỗ cho phiên bản mới, giữ ít nhất một pod available. Ví dụ 12 replica cho phép 11 unavailable; không tạo thêm một surge ngoài replica mục tiêu. Trên 100 replica sẽ giữ ít nhất ceil(N/100) pod available.

Kubernetes có thể tạo pod mới ở trạng thái Pending khi pod cũ còn terminating; scheduler chỉ cấp chỗ khi tài nguyên đã được giải phóng. Không force-delete, scale về0 hay xóa ReplicaSet bằng tay. Nếu service chỉ còn một replica, không thể vừa giữ pod cũ vừa chạy pod mới khi không đủ capacity: cơ chế resolve fenceposts của controller cho phép dừng pod cũ trước, có khoảng gián đoạn. Các manifest HPA của sáu service hiện đều có minimum từ2 trở lên.

CD đóng gói và pre-apply HPA chỉ của các service K8s thuộc plan trước khi chờ rollout service đầu tiên, để các giảm replica đã được duyệt (Booking/Payment/Ticket14→12) có thể giải phóng capacity dù Gateway chạy trước. Rollback không pre-apply HPA của service khác. Không thay template/image hoặc pod của service khác trong bước này; HPA vẫn sở hữu replica. Pipeline vẫn chờ đầy đủ rollout, không coi chỉ một pod Ready là thành công. Nếu bản thân số replica mục tiêu vượt capacity, bỏ surge không thể tự khắc phục thiếu CPU/RAM.

Trong rollout khả năng phục vụ có thể giảm còn một pod; không benchmark trong giai đoạn này. Frontend/Assistant, Keycloak, Discovery, DB và broker giữ strategy hiện có.

Tham khảo: https://kubernetes.io/docs/concepts/workloads/controllers/deployment/#max-unavailable và https://github.com/kubernetes/kubernetes/blob/master/pkg/controller/deployment/util/deployment_util.go (ResolveFenceposts).

## Pool ghi cho ba primary riêng

Booking, Payment và Ticket dùng `PG_WRITE_POOL_SIZE=9` mỗi pod; `PG_READ_POOL_SIZE=2` giữ nguyên. Booking, Payment và Ticket được ghim HPA `minReplicas=maxReplicas=12`. Với 12 replica/service, pool ghi tối đa 108 kết nối trên từng PostgreSQL primary riêng có `max_connections=150`, còn 42 kết nối cho replication, quản trị và phần phát sinh. Đây là ngân sách cấu hình, không phải số query đồng thời hoặc số kết nối thực mở. ConfigMap được tham chiếu bằng env nên chỉ pod tạo lại mới nhận pool mới; deploy cùng bản rollout trên để tránh restart thêm một lượt.
