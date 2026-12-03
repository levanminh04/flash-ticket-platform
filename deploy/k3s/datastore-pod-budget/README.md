# Datastore nodes — ngân sách Pod 700m / 3Gi

**Trạng thái 03/12/2026:** cấu hình nguồn và runbook, chưa cài trên host. Không chạy helper activation cũ để áp chính sách này. Thực hiện runtime chỉ khi được giao riêng, từng node với quyền SSH/trust hiện có.

## Đích và phạm vi

| Nodes | CPU toàn cây Pod | RAM toàn cây Pod | Pod ứng dụng tối đa/node |
|---|---|---|---|
| ft176 / ft197 / ft205 / ft254 | 700m | 3Gi = 3221225472 bytes | 1 |

- System Pods cũng tiêu ngân sách kubepods nhưng không tính vào số một Pod ứng dụng. Không đặt `maxPods=1`, không ép đủ bốn datastore phải có app.
- Docker datastores, OS và tiến trình k3s-agent nằm ngoài cây `kubepods.slice`. Giới hạn này không cap tổng host hoặc từng Docker container.
- Assistant/User/Event được dùng datastore nhưng **ưu tiên application**. Booking/Payment/Ticket/Gateway/Discovery/Keycloak/Frontend chỉ ở application.
- Không reboot, restart Docker, sửa volume, đổi port/SG/route/IAM, drain/evict system Pods. Nếu đổi kubelet cần restart k3s-agent, phải được duyệt riêng; không restart chỉ để thử cấu hình.

## 1. Xác minh trước khi ghi

Trên ft84 kiểm cluster/namespace, Node name/UID/IP, labels/taints, Ready/pressure, Pod hiện có và operation cạnh tranh. Trên từng datastore đối chiếu hostname/private IP với Node, CPU capacity, `/proc/meminfo` MemTotal, cấu hình kubelet hiệu lực, cgroup driver/version và các reservation hiện có.

Lưu bản gốc ngoài repo, quyền operator-only: kubelet drop-in, unit drop-in, labels/taints và trạng thái cgroup/Pod/Docker trước thay đổi. Không lưu env/Secret/payload. Giữ nguyên frozen operation `secondary-20261203-03` và evidence; source mới không phục hồi operation đó.

Kiểm PostgreSQL primary/standby, MongoDB, Redis, RabbitMQ bằng health đọc đã có, không gửi giao dịch hoặc load. TCP/pg_isready không chứng minh auth, replication hay nghiệp vụ. Dừng nếu chưa xác minh đúng host, cấu hình bị quản lý bởi operation khác hoặc health đã lỗi.

## 2. Kubelet: scheduling budget và hard memory cap

- Dùng cgroup driver **systemd**, `cgroupsPerQOS: true`, `enforceNodeAllocatable: [pods]`. Giữ nguyên nơi cấu hình kubelet mà K3s hiện nạp; không thêm flag CLI/env để lách file hoặc ghi Node spec/status thay kubelet.
- Tổng `systemReserved.cpu + kubeReserved.cpu = capacity.cpu − 700m`. Ví dụ node2CPU, không reservation CPU khác: `systemReserved.cpu: 1300m`. Nếu đã có kubeReserved thì trừ phần đó trước, không cộng hai lần. Reservation cần đủ cho Docker/datastores/OS/agent thực tế.
- Tính RAM từ **MemTotal thực**, không từ tên instance. Tổng daemon reservations lấy phần MemTotal ngoài 3Gi; giữ hard eviction headroom hiện có. Scheduler Allocatable còn trừ eviction reservation nên có thể **thấp hơn 3Gi**; không hạ eviction để ép số đẹp hoặc trừ cùng headroom hai lần.
- Kiểm kết quả runtime: parent `kubepods.slice/memory.max` phải là **3221225472**. Công thức reservation là điểm chuẩn bị, không thay kiểm cgroup thực của phiên bản kubelet/K3s đang chạy. Nếu không ra cap này, dừng và đối chiếu cấu hình hiệu lực; không thêm MemoryMax riêng cạnh tranh với kubelet.
- Không bật enforce `system-reserved`/`kube-reserved` hay đổi cgroup của daemon trong lần này. System Pods chạy trong kubepods vẫn dùng chung cap; daemon reservation không phải reservation riêng cho system Pods.

## 3. CPU hard cap bền vững

File nguồn: [kubepods-cpu-quota.conf](kubepods-cpu-quota.conf). Cài đúng nội dung vào:

`/etc/systemd/system.control/kubepods.slice.d/50-CPUQuota.conf`

Owner root, mode0644; giữ bản gốc và mọi drop-in ngoài scope. Prefix50 là thứ tự file, không phải quota50%. Nội dung:

```ini
[Slice]
CPUQuota=70%
CPUQuotaPeriodSec=100ms
```

70% là **0,7CPU**, không phải70% tổng số CPU máy. Với period100ms, `cpu.max` mong đợi:

```text
70000 100000
```

Khi được giao runtime, nâng quota tại chỗ từ500m lên700m; không tháo cây cgroup rồi cài lại. Sau cài, reload systemd và cập nhật thuộc tính runtime của chính `kubepods.slice` cho khớp file persistent, không restart slice/Docker. Rà merged unit/drop-ins và cả override dưới `/run` để file khác không ghi đè70%; không xóa toàn bộ override hoặc dùng `systemctl revert`.

Kiểm cả file persistent, thuộc tính hiệu lực và tỷ lệ quota/period thực bằng0,7. File trong `/run` một mình không chứng minh persistence. Không reboot để thử; kiểm sau lần restart bảo trì được duyệt sau này là bằng chứng bổ sung, chưa có trong task source này.

## 4. Labels, eligibility và max1 app/datastore

Application nodes ft0/ft12/ft126/ft183/ft243/ft7:

```text
flash-ticket/role=application
KHÔNG có label flash-ticket.io/datastore-slot
```

Datastore nodes, mỗi node có **một giá trị riêng**:

```text
ft176 → flash-ticket.io/datastore-slot=ft176
ft197 → flash-ticket.io/datastore-slot=ft197
ft205 → flash-ticket.io/datastore-slot=ft205
ft254 → flash-ticket.io/datastore-slot=ft254
```

- Datastore không mang role application; giữ taint `flash-ticket.io/dedicated=datastore:NoSchedule`. Chỉ ba workload được phép có toleration tương ứng.
- Native manifest dùng required nodeAffinity application OR bốn datastore-slot, preferred application weight100. Hard podAntiAffinity dùng topologyKey datastore-slot, namespace flash-ticket, selector chung `app.kubernetes.io/part-of=flash-ticket`.
- Selector tính **tất cả service và old/new revisions**, không `pod-template-hash`. Trên datastore, Pod mới không được cùng slot với app đang chạy. Trên application không có topology key, rule này không đặt giới hạn1Pod; vẫn phải fit requests và topologySpread hiện có.
- Trước mở eligibility, kiểm app cũ có label chung và không đã co-locate trên datastore. `IgnoredDuringExecution` không evict hay sửa Pod cũ. Nếu đang có hơn1app/node thì phải xử lý placement theo quyền riêng, không coi apply template đã sửa được thực trạng.
- Kiểm admission **Pod thực có rule** bằng server dry-run trước mutation live; Deployment dry-run một mình chưa chứng minh admission của Pod do controller sinh. `LimitPodHardAntiAffinityTopology` hoặc policy có thể từ chối custom topologyKey. Khi bị từ chối: dừng, không tắt admission/control-plane hoặc nới thành soft affinity.
- Chỉ mở eligibility sau quota/health đạt. Không apply đối tượng Node từ YAML. Hết chỗ cho surge thì Pending là thiếu capacity thật; không giảm requests/maxUnavailable hoặc nới max1 để che lỗi.

## 5. Chuyển từ live-only/legacy ownership

Trước CD native đầu tiên, operator đọc live object và last-applied dưới global deploy lock:

- HPA sở hữu scale; kiểm `spec.replicas` từng bị client-side apply quản lý để tránh lần apply bỏ field làm scale về1 tạm thời. Chuyển ownership đúng field sau kiểm live, không đưa replicas cố định lại vào source.
- Kiểm readinessGates, Service selector/nhãn phục vụ, affinity và annotation do bridge/renderer cũ từng thêm. Xóa field khỏi source không tự xóa mọi live-only field do JSON Patch hoặc controller khác sở hữu.
- Chỉ patch đúng field đã xác minh trong cửa sổ được duyệt; không xóa workload/Pod để làm sạch, không chạy lại migration/discovery bridge trong ordinary CD.
- Nếu operation03 chưa giải quyết hoặc live còn gate treo, dừng rollout; không sửa checkpoint/bundle/hash để vượt qua.

## 6. Nghiệm thu và phục hồi

Sau **mỗi node**: Node Ready/không pressure, CPU cap0,7 và memory cap3Gi thực; system Pods khỏe, không phát sinh OOM/restart; agent và tất cả Docker datastore container PIDs/cgroups vẫn ngoài kubepods, health/PID/start time không đổi. Docker ngoài cap không có nghĩa tự có RAM bảo đảm; phải giữ headroom host thực.

Sau rollout ứng dụng được giao: đếm cả Running/Pending/Terminating theo label chung, tối đa1app/datastore; kiểm requests/capacity, HPA, Ready/Eureka và đường nghiệp vụ phù hợp. System Pods không bị evict. Không coi Pod Ready hoặc một mẫu health là load/HA/continuity proof.

Nếu sai quota hoặc datastore health xấu: dừng mở eligibility/rollout. Phục hồi đúng bytes/mode/absence của **owned** file/property từ bản gốc, dưới khóa vận hành phù hợp; không gỡ quota trước khi xác minh workload an toàn. Restart agent nếu cần vẫn phải được duyệt. Ghi trạng thái từng node, không tự retry apply hoặc tuyên bố toàn bộ bốn node đã xong khi chỉ kiểm một node.

## Tham khảo

- [Kubernetes: Reserve Compute Resources](https://kubernetes.io/docs/tasks/administer-cluster/reserve-compute-resources/) — Allocatable, reservation, eviction và enforcement.
- [systemd resource control](https://www.freedesktop.org/software/systemd/man/latest/systemd.resource-control.html) — CPUQuota/CPUQuotaPeriodSec.
- [Kubernetes: Assigning Pods to Nodes](https://kubernetes.io/docs/concepts/scheduling-eviction/assign-pod-node/) — node/pod affinity và custom topology admission.
