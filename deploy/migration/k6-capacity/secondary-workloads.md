# Secondary datastore workloads — runbook legacy

> **Không dùng cho CD native hoặc quota đích03/12/2026.** Nội dung bên dưới mô tả controller/profile cũ500m, datastore-first, fixed counts và Booking6/2. Cấu hình đích nay là YAML thuần, application-first, quota700m/3Gi/max1app/datastore; xem [runbook quota mới](../../k3s/datastore-pod-budget/README.md) và [CD hiện hành](../../k8s/README.md).
>
> Helper/profile vẫn giữ cho dependency k6 và thao tác migration lịch sử có phê duyệt riêng; không được ship/gọi từ ordinary CD. Sáu suite K8s đã gỡ nên đoạn mô tả fixture dưới đây chỉ là bằng chứng lịch sử, không là coverage CI hiện tại. Lỗi EndpointSlice Assistant/User và operation `secondary-20261203-03` chưa được xử lý bằng việc bỏ caller; không chạy lại hoặc sửa frozen bundle/checkpoint để áp thiết kế mới.

**Phạm vi legacy:** config-only operation, không phải migration dữ liệu hay release Java.
Cấu hình và manifest đầu ra: [profile k6-full-flow](../../k8s/profiles/k6-full-flow/README.md).
Các mục dưới đây là contract vận hành của thiết kế đã duyệt; không phụ thuộc tài liệu local bị Git ignore.
Không coi test fixture hoặc thiết kế đã duyệt là bằng chứng đã activation live.

## Policy cố định

- ft176/ft197/ft205/ft254: tổng Kubernetes Pods, **kể cả system Pods**, tối đa500m CPU/3Gi RAM mỗi node.
- Kubelet `systemReserved = capacity − budget`, `enforceNodeAllocatable=[pods]`; quota persist `CPUQuota=50%` trên `kubepods.slice`. 50% là nửa một CPU, không phải nửa tổng CPU host.
- Docker datastore, OS và k3s-agent phải ngoài `kubepods`; helper đọc MainPID/cgroup agent và từng container để chặn sai hierarchy. Không cap/restart Docker, không reboot/drain/evict system Pods.
- Chỉ Assistant/User/Event dùng eligibility selector, exact datastore toleration và **preferred** affinity tới limited pool. Giữ role, NoSchedule taint, requests/limits, replicas1/1/4, images, env, probes và rollout strategy hiện có.
- Sáu application nodes ft0/ft12/ft126/ft183/ft243/ft7 có eligibility để fallback. Không yêu cầu mọi replica chạy ở datastore; không giảm requests để ép fit. Không đưa ft84/control-plane hoặc node cordoned vào pool.
- Booking không rollout lại: HPA2–7, CPU60%, tăng2 Pods/30s, pool6/2. 7 Pods là42 writer/14 reader, **chưa tính surge/terminating**, không phải40 writer.

## Inventory và bundle bảo vệ

Chạy controller trên ft84. Dùng kubeconfig của operator hiện có; không truyền Secret/env/credential override.
Tạo inventory JSON **ngoài repo**, owner là operator chạy controller, mode0600; operation ID mới, không dùng lại release SHA. Không ghi populated inventory, key, env hay host credentials vào repo.

Schema minh họa (phải điền thông tin thực, không copy placeholder để apply):

```json
{
  "version": 1,
  "operation": "secondary-20261202-01",
  "clusterUID": "UID thực của namespace kube-system",
  "exclusiveWindow": true,
  "nodes": [
    {
      "name": "ft176",
      "uid": "UID thực từ Kubernetes Node",
      "internalIP": "IPv4 thực từ API và host",
      "ssh": {
        "address": "IPv4 SSH đã được cấp",
        "user": "ubuntu",
        "identityFile": "/absolute/existing/key-on-ft84",
        "knownHostsFile": "/absolute/existing/pinned-known-hosts-on-ft84",
        "hostKeyAlias": "alias đã có trong file known_hosts",
        "hostKeySHA256": "SHA256:fingerprint-thực"
      }
    }
  ],
  "applicationNodes": [{"name": "ft0", "uid": "UID thực"}],
  "backendEndpoints": [{"host": "host thuộc datastore epoch hiện tại", "port": 5432}]
}
```

- `nodes` phải có **đủ bốn** datastore; `applicationNodes` phải có đủ sáu app nodes và UID đúng. Mảng trong ví dụ đã rút gọn, chưa hợp lệ.
- `backendEndpoints`: đủ các backend hiện ba service cần; lấy host/port từ cấu hình được bảo vệ/epoch hiện tại, không đoán, không đổi cổng hoặc ACL. TCP probe chỉ chứng minh kết nối, **không chứng minh SQL/auth/replication**. Datastore còn phải có health/probe đọc tin cậy và workload mới phải qua readiness/endpoints/DNS.
- `exclusiveWindow=true` là xác nhận của operator **sau khi** phối hợp ngừng campaign/load và kiểm không có operation cạnh tranh; không tự điền để vượt gate. Global deploy lock chỉ chặn các CD/operation cùng tuân thủ lock, không tự phát hiện load từ máy khác.
- SSH dùng BatchMode, strict pinned host key/fingerprint, identity đã có. Không tự thêm trust, sửa SSH config/SG/route/IAM. Thiếu đường SSH thì dừng, không đổi kênh để bypass.
- Bundle giữ nguyên cây thư mục của bốn file: `deploy/scripts/{activate-secondary-workloads.sh,datastore-pod-budget.py,k6-capacity-profile.py}` và `deploy/k8s/profiles/k6-full-flow/profile.json`. Đặt dưới `/opt/flash-ticket-app/operations/<operation>/input/`, dir0700/files0600, từ đúng nội dung đã review; không sửa release immutable hoặc gắn dirty source vào SHA cũ.
- Controller ghi checksum bốn file, binding cluster/node/IP/capacity/configz, snapshot labels/taints/cordon/HPA checks và workload template hash + owned placement fields. **Không lưu env/Secret payload** vào checkpoint; JSON Patch CAS toàn template chỉ ở file0600 tạm rồi xóa.
- Bản source đóng băng nằm dưới `operations/<operation>/bundle/`; dùng chính bundle đó cho rollback sau này. Historical revision metadata/current pointers không bị sửa. CD từ source cũ có thể ghi đè placement sau operation: muốn bền qua CD phải có commit/publish riêng được duyệt.

## Thực thi — chưa phải lệnh đã chạy

Các ví dụ PowerShell sau dùng SSH alias `ft84` hiện có. Đổi operation ID và chuẩn bị inventory/bundle bảo vệ trước; không thực hiện lại khi SSH vẫn timeout.

```powershell
ssh ft84 'bash /opt/flash-ticket-app/operations/secondary-20261202-01/input/deploy/scripts/activate-secondary-workloads.sh preflight /opt/flash-ticket-app/operations/secondary-20261202-01/inventory.json /opt/flash-ticket-app/operations/secondary-20261202-01/input'
```

`preflight` giữ global `/opt/flash-ticket-app/state/k8s/deploy.lock` bằng flock-w600; kiểm profile final/epoch/Booking, snapshot bảo vệ, staged/checksum helper tới từng host và chỉ đọc facts/TCP/health. Có ghi **artifact vận hành riêng**, nhưng chưa đổi kubelet/quota/label/workload. Tất cả bốn transport/health phải đạt trước mutation đầu tiên. Không tự disable CI hoặc tạo maintenance marker.

```powershell
ssh ft84 'bash /opt/flash-ticket-app/operations/secondary-20261202-01/input/deploy/scripts/activate-secondary-workloads.sh apply /opt/flash-ticket-app/operations/secondary-20261202-01/inventory.json /opt/flash-ticket-app/operations/secondary-20261202-01/input'
```

- Giữ lock suốt apply/verify/rollback; node helper có thêm local flock riêng.
- Mỗi node snapshot owned files tại `/opt/flash-ticket-infra/state/secondary-pod-budget/<operation>/`; ghi kubelet drop-in, persistent quota, restart **riêng k3s-agent** một lần. Chỉ rollback mới có restart phục hồi khi cần.
- Đối chiếu SSH host facts với Node UID/IP/capacity; API Ready/không pressure, configz và Allocatable500m/3Gi, `cpu.max` ratio0.5, `memory.max=3221225472`, persist quota đúng. Kiểm lại qua nhiều lần đọc, không restart thử mò để chờ kubelet.
- Chỉ gắn datastore eligibility sau node verify; sau đó label sáu app nodes và patch Assistant→User→Event tuần tự. JSON Patch test UID + toàn pod template từ snapshot, không ghi replicas/Secret/image/config release.
- Mỗi rollout phải có Ready Pods và EndpointSlice trỏ đúng UID; dùng `getent hosts discovery-server.flash-ticket.svc.cluster.local` có sẵn trong Pod để kiểm DNS. Thiếu công cụ/probe thì dừng/rollback, không cài tool hoặc thay image.
- Kiểm system Pod UID/readiness/restart count, Node pressure/OOM events, Docker health mới và PID/start time không đổi, Booking HPA/pool và current pointers không đổi. `pg_isready` chỉ kiểm PostgreSQL nhận kết nối; không chứng minh replication hoặc throughput.
- Không tuyên bố reboot persistence, năng lực tải hoặc ổn định dài hạn từ các kiểm tra này; không reboot/stress test trong scope.

## Rollback và điểm dừng

```powershell
ssh ft84 'bash /opt/flash-ticket-app/operations/secondary-20261202-01/bundle/deploy/scripts/activate-secondary-workloads.sh rollback /opt/flash-ticket-app/operations/secondary-20261202-01/inventory.json /opt/flash-ticket-app/operations/secondary-20261202-01/bundle'
```

- Bỏ **owned datastore labels** trước; giữ app fallback tới khi workload phục hồi. Restore riêng placement từ snapshot nếu UID/template digest vẫn thuộc operation; không overwrite image/env hoặc concurrent edits.
- Sau workload Ready/endpoints/DNS, phục hồi owned app labels và đúng bytes/mode/absence của drop-in/quota từng host. Không `systemctl revert` cả unit, không xóa Pods/data để ép rollback.
- Rollback quota không bị chặn bởi TCP backend probe trước phục hồi; sau đó vẫn phải kiểm health/API/cgroup thực. Nếu còn lỗi hoặc ownership conflict thì trạng thái `rollback-needs-input`, không báo thành công và không retry apply.
- Checkpoint `phase=active` mới là activation qua kiểm chứng của controller. `prepared/preflight` không phải đã triển khai; `rolled-back` không phải activation. Không dùng checkpoint cũ khác epoch/source/inventory hoặc tự sửa snapshot để qua guard.

## Admission CD và chẩn đoán cấu hình

- CD kiểm v2 Assistant/User/Event dưới cùng global lock, trước Secret/apply/delete/set-last-applied/registry preparation. Không có checkpoint `active` → `SECONDARY_ACTIVATION_REQUIRED`; nhiều active → `SECONDARY_ACTIVATION_AMBIGUOUS`; không chọn operation tùy ý. Không chờ600s hoặc restore workload cũ khi chưa mutation.
- Checkpoint mới ghi `clusterUID` (UID namespace kube-system), epoch đầy đủ, bindings10node và hashes. CD so profile checksum với frozen profile được bảo vệ; đối chiếu UID/IP/role/capacity/Ready/pressure/cordon, eligibility10node, limited-pool và Allocatable500m/3Gi của4datastore. Checkpoint cũ thiếu clusterUID không tự hợp lệ; không sửa tay checkpoint hay gắn label để vượt gate.
- Directory operations/bundle0700, files0600, không symlink. Rollback/restore v2 dùng cùng admission; v1/baseline và non-secondary giữ epoch/contract cũ, không cần activation v2.
- API hiện tại không xác minh lại hard CPU cgroup; active checkpoint là bằng chứng kiểm host trước đó của controller, không phải bằng chứng persistence mới. Không thêm SSH hoặc node mutation vào CD.
- Booking10/4 dưới profile mới tiếp tục bị chặn trước apply, nhưng báo `CAPACITY_POOL_EXPECTED_TARGET` kèm service, key và expected6/2; không log actual/credential. Đồng bộ nguồn env-file/`ENV_BOOKING` phải được duyệt riêng, không gán env/CLI tạm hoặc patch Secret để né guard.
- Giới hạn: workflow có thể đã ghi host env-file trước khi gọi deploy script; gate này chỉ bảo vệ mutation Kubernetes. Source fix chưa publish không sửa run CD hoặc production hiện tại.

## Kiểm thử, giới hạn runtime

CI dùng venv PyYAML hiện có cho capacity/profile; node/activation dùng stdlib. Fixture kiểm real temp files/JSON Patch/checkpoint, thay riêng boundary systemctl/Docker/kubectl/SSH. Linux có hai test khóa thật (node-local và global deploy); Windows skip đúng hai test đó.

Trạng thái truy cập lúc thiết kế: ft84/ft176 đọc SSH được; ft197/ft205/ft254 timeout TCP22 trước auth. Không tạo populated inventory bằng public IP/key suy đoán. Khi gate SSH chưa khép: **không apply trên cả bốn**, kể cả ft176; báo từng node NOT RUN. Test local/WSL không thay bằng chứng cgroup/systemd thực trên K3s host.
