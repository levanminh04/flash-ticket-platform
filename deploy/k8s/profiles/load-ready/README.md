# Deploy nhanh trước khi test tải

CD dùng HPA cơ sở cố định 2 pod cho Gateway, Booking, Payment và Ticket để rollout nhanh. Giữ nguyên resource request, pool DB và cấu hình ứng dụng.

Sau khi CD thành công, chạy workflow **HPA capacity** trên nhánh `main`. Workflow chỉ apply manifest HPA tại thư mục này, dùng chung deploy lock với CD và chờ các Deployment đủ pod mới Available:

| Service | Min | Max |
| --- | ---: | ---: |
| Gateway | 6 | 15 |
| Booking | 12 | 15 |
| Payment | 11 | 15 |
| Ticket | 4 | 4 |

Chỉ bắt đầu test tải sau khi workflow xanh. Nếu thiếu tài nguyên, workflow timeout và không báo Ready. Không tự sửa request hoặc hạ số pod. Lần CD tiếp theo của service sẽ đưa HPA của service đó về 2/2; chạy lại HPA capacity sau khi deploy xong.
