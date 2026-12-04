# Ngân sách Pod trên datastore

Bốn node `ft176`, `ft197`, `ft205` và `ft254` cấp **1.650m CPU và 6 GB RAM** cho tổng các Pod trên từng node. 6 GB tương đương 6.000.000.000 bytes. System Pod dùng chung ngân sách. Docker datastore, OS và k3s-agent chạy ngoài `kubepods.slice` và vẫn dùng chung phần cứng của host.

## Áp dụng lần lượt từng node

- Xác nhận đúng node, không có đợt deploy đang chạy, PostgreSQL primary và standby vẫn streaming đồng bộ, MongoDB/RabbitMQ/Redis vẫn phản hồi. Script giới hạn bốn địa chỉ host theo inventory và kiểm lại PID/thời điểm khởi động của datastore sau khi áp dụng.
- Trên từng node, đặt `apply-node-budget.py` và `kubepods-cpu-quota.conf` cùng thư mục rồi chạy `sudo python3 apply-node-budget.py <node> check`. Sau khi preflight đạt, chạy lại với `apply`. Script lưu bản gốc trong `/var/lib/flash-ticket-datastore-budget` có quyền root, chỉnh drop-in kubelet và CPU quota, rồi restart k3s-agent. Script phục hồi khi kiểm tra cgroup hoặc datastore thất bại.
- Trên control plane, đợi node Ready và đối chiếu `status.allocatable` với 1.650m và 6 GB. Kiểm tra kubelet và `kubepods.slice` có cùng giới hạn trước khi mở placement. `cpu.max` phải là `165000 100000`. Kernel có thể làm tròn `memory.max` theo page. Chỉ tiếp tục node kế tiếp sau khi node hiện tại ổn định.

## Placement và rollout

- Giữ taint `flash-ticket.io/dedicated=datastore:NoSchedule` và role hiện tại. Gắn `flash-ticket.io/datastore-slot=<tên node>` lên từng node sau khi xác minh ngân sách. Sáu node có `flash-ticket/role=application` vẫn là lựa chọn ưu tiên.
- Trước rollout, đối chiếu các địa chỉ nguồn với `pg_hba_file_rules`. PostgreSQL primary trên `ft197` cần các rule trong `pg-hba-primary.conf` cho từng cặp database/user và các IP nguồn `/32`. Áp dụng trước rule `reject`, xác thực cấu hình qua `pg_hba_file_rules`, rồi reload PostgreSQL. Địa chỉ `172.18.0.1` là nguồn Docker bridge đã quan sát khi pod kết nối đến primary trên cùng host.
- Cả 10 workload đăng ký trong `.github/services.json` có affinity cho hai nhóm node và toleration đúng taint. Scheduler có thể xếp nhiều Pod lên một node theo requests và ngân sách tổng. Các quy tắc phân tán theo hostname hiện có vẫn áp dụng.
- Deploy manifest bằng workflow CD. Gateway và Event dùng HPA 4–15 Pod với CPU mục tiêu 70%. Đối chiếu template đang chạy, replicas Ready, sự kiện `FailedScheduling`, CPU/RAM và health datastore khi chạy k6.

Để phục hồi thủ công, trước tiên bỏ label eligibility và đưa workload ra khỏi node trong cửa sổ vận hành. Sau đó dùng đúng snapshot của node, phục hồi hai drop-in, đồng bộ quota runtime và kiểm tra k3s-agent, ngân sách Node và datastore sau khi restart.
