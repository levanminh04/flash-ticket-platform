# Đo luồng chấp nhận thanh toán Booking

Bật bằng `PURCHASE_STAGE_METRICS_ENABLED=true`. ConfigMap Booking bật cờ này và expose endpoint `metrics`; source chỉ có hiệu lực trên server sau CI/CD. Không đổi concurrency, prefetch, pool hoặc replica trong thay đổi này.

Metric: `purchase.stage.duration`, tags `service=booking`, `stage=accept_<bước>`, `outcome=complete|error|rollback|unknown|observed`. Không dùng order/message/buyer ID làm tag.

| Bước | Phạm vi |
| --- | --- |
| message_age_on_delivery | Tuổi `Envelope.occurredAt` khi vào listener; gồm outbox, transport, broker và consumer buffer; không phải thời gian riêng trong queue. Dựa trên đồng hồ máy gửi/nhận, giá trị âm bị chặn về 0. |
| listener_total | Lời gọi service qua transactional proxy, gồm transaction setup và commit; error bao gồm commit thất bại. Chưa bao gồm thao tác AUTO ACK của framework sau khi listener trả về. |
| processing | Thân `acceptPayment`; hoàn thành không có nghĩa transaction đã commit. |
| connection_acquire | Ép Hibernate/LazyConnectionDataSource lấy connection trước SQL đầu tiên; gồm pool acquire/thiết lập connection, không phải riêng thời gian chờ hàng pool. Chỉ thực hiện bước đo riêng này khi cờ metrics bật. |
| transaction_setup | Đặt lock timeout hiện có, sau khi connection đã được lấy. |
| metadata_lock / order_lock | Query đọc và lấy khóa tương ứng, bao gồm network, query và hydrate; không phải chỉ lock wait. |
| inbox_lookup / payload_hash / snapshot_validation | Kiểm tra replay, hash và snapshot. |
| load_items | Chỉ nạp collection item của order đã khóa; bỏ query đọc lại toàn bộ order và frozen JSON. Không khẳng định giảm tổng số SQL: collection chưa nạp vẫn cần SELECT item. |
| load_reservation / validate_reservation_items | Đọc reservation kèm allocations/item và kiểm tra tương ứng frozen snapshot. |
| load_promotion_usage / promotion_lock | Đọc và khóa dữ liệu khuyến mãi, chỉ xuất hiện nếu đơn có promotion. |
| purchase_limit_lock / inventory_lock | Query lấy khóa hạn mua và bucket/standing/seat đang dùng, giữ nguyên thứ tự khóa. |
| decision_clock | Giờ DB thực sau tất cả bước chờ khóa, tiếp tục dùng để phân xử hết hạn. |
| apply_changes | Đổi trạng thái/counter entity trong persistence context. Chưa bao gồm toàn bộ SQL flush ở commit. |
| persist_decision | Tạo inbox/outbox quyết định, chưa đồng nghĩa publish RabbitMQ. |
| commit | Từ callback beforeCommit đến afterCompletion; gồm callbacks trước commit, flush và commit/rollback. |
| transaction_total | Từ đầu thân service đến afterCompletion. Không bao gồm phần mở transaction trước khi vào method. |

Các stage lồng nhau; không cộng p95/p99 của chúng để suy ra p95/p99 toàn luồng. Timer phân biệt error và rollback; giao dịch lỗi trước beforeCommit có transaction_total/rollback nhưng không có mẫu commit.

## Đọc metric sau deploy

Endpoint metrics giữ quyền ADMIN hiện có; dùng access token của ADMIN. Dùng port-forward tới **từng pod**, tránh trộn instance khi so sánh các snapshot:

```bash
kubectl -n flash-ticket port-forward pod/<booking-pod> 18082:8082
curl -fsS -H "Authorization: Bearer $ADMIN_TOKEN" 'http://127.0.0.1:18082/actuator/metrics/purchase.stage.duration?tag=service:booking&tag=stage:accept_inventory_lock&tag=outcome:complete'
```

COUNT/TOTAL_TIME/MAX là số tích lũy của process. So sánh snapshot trước/sau cùng một lượt test; chỉ lấy chênh lệch counter khi pod không restart. Timer xuất thêm p95/p99 theo từng process; có thể tìm meter percentile qua danh sách `/actuator/metrics`. Histogram được bật bởi cờ stage metrics hiện có, giới hạn bucket tới 10 phút. Không lấy trung bình p95/p99 các pod để suy ra p95/p99 toàn cụm. JSON endpoint không tự biến MAX thành p95/p99 và không cung cấp lịch sử broker/pg_stat_activity.

Muốn phân biệt backlog với transaction: lấy đồng thời Ready/Unacked của `booking.accept-payment.q`, stage message_age_on_delivery, listener_total, connection_acquire, inventory_lock và commit; lấy mẫu PostgreSQL wait_event/pg_blocking_pids trong khi phát tải. Không suy ra query chậm trong bài test từ snapshot DB lấy sau khi tải kết thúc.

## Invariant được giữ

- Metadata trước order; purchase limit, inventory và promotion giữ thứ tự khóa hiện tại.
- Kiểm tra inbox sau khi lấy order lock; replay không cập nhật counter lần hai.
- Kiểm tra đầy đủ item/allocation với frozen purchase snapshot; giữ xác thực amount, currency, charge và version.
- Đọc clock DB sau các bước chờ khóa; không chấp nhận vé hết hạn nhờ timestamp cũ.
- Chuyển held/purchased và trạng thái reservation/order trong cùng transaction; inbox/outbox và cache invalidation job rollback cùng transaction.
- AUTO ACK chỉ xảy ra sau khi service proxy commit thành công.
