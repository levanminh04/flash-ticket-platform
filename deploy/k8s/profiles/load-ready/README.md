# Deploy nhanh trước khi test tải

CD dùng HPA cơ sở 2/2 cho Gateway, Booking, Payment và Ticket. Sau khi tất cả job deploy thành công, job **Raise HPA and wait for Ready** tự động apply HPA trong thư mục này và chờ đủ pod mới Available.

| Service | Min | Max |
| --- | ---: | ---: |
| Gateway | 6 | 15 |
| Booking | 12 | 15 |
| Payment | 11 | 15 |
| Ticket | 4 | 4 |

Job chỉ chạy trên main khi có deploy một trong bốn service; bỏ qua khi publish_only, deploy lỗi hoặc bị hủy. Dùng chung deploy lock; giữ CPU/memory request và cấu hình ứng dụng, không restart pod. Chỉ test tải sau khi CD xanh. Không có workflow riêng để chạy thủ công.
