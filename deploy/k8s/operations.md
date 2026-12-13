# Datastore cố định, worker bật theo nhu cầu

Mục tiêu user chốt 12/12/2026: bình thường một control plane và một worker
chạy ứng dụng; datastore giữ nguyên khi test tải, bật thêm EC2 worker để mở rộng.

## Thiết kế

- ft84 giữ control plane, ingress/ServiceLB và Headlamp; không uncordon cho app.
- ft-lvm2911-1 dùng m7i-flex.large (2 vCPU, 8 GiB), đủ tổng memory request
  hiện tại; cần theo dõi sử dụng thực trước khi khẳng định đủ cho mọi tải.
- PostgreSQL primary/standby ở 10.110.1.11/12. Redis, RabbitMQ và MongoDB
  chạy Docker ở 10.110.1.13 với restart unless-stopped; giữ nguyên volume.
- App hiện trỏ Redis/RabbitMQ sang 10.110.1.13. Hai StatefulSet cũ có replica=0;
  giữ PVC để tránh mất dữ liệu cũ. CD infra-hotfix chỉ kiểm connectivity,
  consumer config và đưa bản dư về 0, không dựng broker mới hoặc đổi password.
- CD worker-recovery cài systemd timer trên control plane. Mỗi 20 giây,
  node worker Ready có taint out-of-service=ec2-stopped được gỡ taint.
  Node do eco-worker cordon chỉ được uncordon sau khi bootID thay đổi,
  tránh đưa workload trở lại máy vừa drain nhưng chưa tắt.

## Thực hiện

1. Merge rồi chạy CD infra-hotfix để ngừng bản broker dư, giữ volume.
2. Cài CD worker-recovery trước khi dừng/bật worker.
3. AWS MCP đổi ft-lvm2911-1 thành m7i-flex.large và đợi node Ready.
4. Chạy CD eco-worker, eco_node=ft-lvm2911-1. Drain worker khác qua deletion
   (bỏ PDB trong lần bảo trì chủ động này) để singleton di chuyển. Có gián đoạn
   ngắn trong lúc ứng dụng khởi động; không drain control plane/datastore.
5. Kiểm web, API dữ liệu, trang đăng nhập và availability của các deployment.
   Chỉ stop EC2 worker phụ sau khi workload đã rời máy và app phục hồi.
6. Khi test tải: StartInstances cho các worker còn hợp lệ. K3s-agent đã cài
   phải enabled; timer phục hồi scheduling khi node Ready. Không bật tài khoản
   bị ban. HPA cần warm-up; Ready node không đồng nghĩa đủ throughput hoặc
   tự phân bố lại pod đang chạy. Dùng CD/load warm-up nếu cần thêm replica.

## Giới hạn

Bật worker giữ private IP, nhưng public IP tự cấp có thể đổi. Ingress/DNS dùng
IP cố định control plane nên không phụ thuộc IP public worker. Nếu node hỏng,
credential hết hạn, network thay đổi hoặc account bị khóa thì cần sửa nguyên nhân;
không hứa mọi lần bật EC2 đều phục hồi bất kể trạng thái AWS/K3s.

## Bằng chứng trước triển khai

Docker đã xác nhận Redis/RabbitMQ/MongoDB Up, restart unless-stopped và Docker
enabled. RabbitMQ ping thành công, có consumer và các queue nghiệp vụ. AWS
DescribeInstanceTypes xác nhận m7i-flex.large FreeTierEligible=true. Những bằng
chứng này không thay xác nhận runtime sau merge/CD.
