# Manifest của profile k6-full-flow

> Profile legacy, không phải cấu hình prod hiện hành sau khi tách DB ngày 13/12/2026. Workflow `_deploy-service.yml` hiện apply trực tiếp `deploy/k8s/<service>/`; không gọi renderer này. Không kích hoạt lại profile/secondary placement cũ trên topology hiện tại. Xem [đối chiếu runtime](../../runtime-sync.md). Các mức replica, tài nguyên và node phía dưới chỉ mô tả contract legacy.

## SMTP giả lập khi đo tải

Đưa `mailpit.yaml` qua pipeline CI/CD để tạo SMTP nội bộ tại
`mailpit-load.flash-ticket.svc.cluster.local:1025`. Mailpit giữ tối đa 200
email trong hộp thư tạm. Service HTTP tại cổng 8025 phục vụ kiểm tra email.
Các giá trị runtime của Mailpit được mô tả trong tài liệu chính thức
https://mailpit.axllent.org/docs/configuration/runtime-options/.

Trong cửa sổ test, bản sao `SPRING_APPLICATION_JSON` hiện tại của Ticket
cần bổ sung `spring.mail.host` và `spring.mail.port` tương ứng, cùng
`spring.mail.username` và `spring.mail.password` rỗng. Đặt ba thuộc tính
`mail.smtp.auth`, `mail.smtp.starttls.enable` và `mail.smtp.starttls.required`
trong `spring.mail.properties` thành false. Giữ các mục Spring khác trong bản sao.
Chờ rollout xong rồi kiểm tra mọi pod Ticket đều dùng host Mailpit.

Ngày 04/12/2026 đã áp dụng override trực tiếp trên Deployment prod và xác nhận
2/2 pod Ticket dùng SMTP này. SMTP đã nhận email kiểm tra. Override hiện tại
cần được đưa lại vào revision khi deploy Ticket bằng pipeline.

Đây là profile cấu hình được renderer dùng khi tạo revision, **không phải** thư mục để chạy `kubectl apply -f` trực tiếp.

## Nguồn cấu hình và manifest đầu ra

- `profile.json`: replica, resource, pool và whitelist secondary workloads.
- `../../../scripts/k6-capacity-profile.py`: render Deployment/HPA của revision, kiểm policy và datastore epoch; không gọi API cluster.
- `../../../scripts/deploy-k8s-service.sh`: admission/apply/rollout/rollback dưới global deploy lock; không ghi đè replica đang do HPA quản lý.
- [Runbook activation](../../../migration/k6-capacity/secondary-workloads.md): giới hạn node trước, eligibility sau, rồi rollout ba secondary service.

Các manifest gốc tại `deploy/k8s/<service>/` giữ vai trò baseline. Profile chỉ thêm secondary placement cho **Assistant, User, Event**; không mở datastore cho Booking/Payment/Ticket/Gateway hoặc sửa baseline của ba service.

## Placement được render cho ba secondary service

Đoạn dưới là phần `spec.template.spec` của **manifest đầu ra**, không phải một manifest đầy đủ hoặc lệnh để apply độc lập:

```yaml
nodeSelector:
  flash-ticket.io/secondary-eligible: "true"
tolerations:
  - key: flash-ticket.io/dedicated
    operator: Equal
    value: datastore
    effect: NoSchedule
affinity:
  nodeAffinity:
    preferredDuringSchedulingIgnoredDuringExecution:
      - weight: 100
        preference:
          matchExpressions:
            - key: flash-ticket.io/secondary-pool
              operator: In
              values: [limited]
```

- Datastore: ft176, ft197, ft205, ft254; chỉ được thêm eligibility/limited-pool sau khi helper và API xác nhận ngân sách.
- Application fallback: ft0, ft12, ft126, ft183, ft243, ft7 được eligibility; không có preference limited-pool.
- Giữ role và datastore taint hiện có. Không gán eligibility cho ft84/control-plane, không uncordon node đang cordoned.
- Preferred affinity không ép mọi replica vào datastore hoặc tự di chuyển Pod đang chạy. Controller thay pod template và chờ rollout Assistant → User → Event; không xóa Pod hàng loạt để rebalance.

| Service | Replica | CPU request/Pod | RAM request/limit |
| --- | ---: | ---: | ---: |
| Assistant | 1 | 200m | 512Mi / 768Mi |
| User | 1 | 100m | 384Mi / 768Mi |
| Event | 4 | 350m | 512Mi / 1024Mi |

Giữ image digest, env/Secret reference, security context, probes/drain và RollingUpdate `maxUnavailable: 0`, `maxSurge: "100%"`. Replica surge/terminating cần tài nguyên bổ sung; không giảm requests để ép cả sáu replica vừa vào datastore.

## Ngân sách node không phải resources.limits của mỗi Pod

Ngân sách **tổng tất cả Kubernetes Pods trên mỗi datastore node**, kể cả system Pods: **500m CPU / 3Gi RAM**. Docker datastore, OS và k3s-agent phải ngoài hierarchy bị cap.

`../../../scripts/datastore-pod-budget.py` sinh kubelet drop-in từ capacity thực từng node:

- `systemReserved.cpu = capacityCpu − 500m` (node 2 CPU: `1500m`).
- `systemReserved.memory = capacityMemoryBytes − 3221225472`.
- `enforceNodeAllocatable: [pods]`; không thay driver/root hoặc eviction policy.
- Persistent systemd `CPUQuota=50%` trên `kubepods.slice`, tương đương nửa **một CPU**.

Không dùng Deployment, ResourceQuota namespace hoặc CPU limit từng container để thay cho trần tổng node. Kubelet reservation riêng không đủ tạo hard CPU quota. Phải xác minh API Allocatable, `cpu.max`, `memory.max`, persistent property, health datastore và system Pods trước khi mở placement.

## Booking và vận hành

Booking final trong profile này: HPA **2–7**, CPU target **60%**, tăng **2 Pods/30s**, writer/read pool **8/2**. YAML baseline giữ HPA **1/1**, CPU target **70%**, tăng **1 Pod/60s** để khớp admission baseline; renderer chỉ đổi sang adaptive khi chọn `k6-full-flow`. Deploy giữ desired hiện tại trong range; metadata v1 cũ vẫn giữ contract fixed của revision cũ khi rollback. Activation secondary không rollout lại Booking nếu cấu hình đã đúng.

Commit source không tự thực hiện giới hạn host, gắn node labels hoặc activation. Trước mutation Kubernetes, CD chặn revision v2 secondary nếu không có duy nhất checkpoint activation `active` được bảo vệ, đúng cluster UID/epoch/profile checksum và đủ binding/labels/health/Allocatable của bốn datastore + sáu application nodes. Render thành công hoặc gắn labels riêng không đủ. Admission bị chặn không chờ rollout600s và không restore/restart revision đang phục vụ; rollback v1/baseline không bị ép theo gate v2. Không tự thêm node operations vào CI/CD.

Checkpoint active chứng minh controller từng kiểm cgroup; kiểm Node API lúc CD **không** chứng minh mới về hard CPU quota/persistence. Gate bảo vệ mutation Kubernetes, **không** bảo vệ bước workflow đã ghi env-file trên host trước deploy script. Bằng chứng local/fixture không chứng minh live rollout hoặc năng lực chịu tải.

Pool lệch bị từ chối với lỗi sanitized, ví dụ `CAPACITY_POOL_EXPECTED_TARGET service=booking-service key=PG_WRITE_POOL_SIZE expected=8` (reader expected2). Không in giá trị thực hoặc Secret. Phải đồng bộ đúng nguồn env-file/`ENV_BOOKING` bằng thay đổi riêng được duyệt; không override tạm CLI/env hoặc patch Secret để né guard.

Booking, Payment và Ticket dùng primary riêng; pool ghi mỗi service là 8 và pool đọc là 2. Với 14 pod, trần pool ghi là 112 connection trên mỗi primary, không cộng dồn trên một máy. Reader vẫn dùng chung.
