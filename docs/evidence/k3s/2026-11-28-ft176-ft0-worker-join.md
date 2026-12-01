# SSH/join ft176 và ft0 — execution checkpoint

- Ngày: 28/11/2026. Checkpoint UTC: 2026-11-28T09:37:36Z.
- Trạng thái mới nhất: **JOIN + WORKLOAD ADMISSION COMPLETE**. Cả ft176/ft0 Ready, schedulable, taint validation đã gỡ; dependency 8/8 mỗi worker và pull Gateway digest đã đạt. Tổng 22 rule private mới (16 K3s + 6 DB/cache), không thêm public ingress. SSH key mới hoạt động; thu hồi PEM cũ vẫn hoãn theo chỉ đạo người dùng. Các checkpoint bên dưới là tiến trình lịch sử.
- Phê duyệt: người dùng “Duyệt, thực hiện”, Native; [plan](../../superpowers/plans/2026-11-28-k3s-ft176-ft0-worker-join.md) và [spec](../../superpowers/specs/2026-11-28-k3s-ft176-ft0-worker-join-design.md).
- Bản local phục vụ vận hành, không publish. Không có private key/token/Secret/kubeconfig trong báo cáo này.

## Mốc 1 — local access/config: đã kiểm một phần

- Đích: máy quản trị Windows; đọc SSH config bằng Read, liệt kê tên file .ssh bằng Glob, không đọc nội dung private key.
- Existing aliases: ft84, ft70, ft26. ft176/ft0 chưa có stanza.
- Kiểm known_hosts bằng Python gọi `ssh-keygen -F <host> -f <known_hosts>` rồi chỉ xuất fingerprint qua `ssh-keygen -lf -`, không xuất raw key: hai IP mới đều 0 entries; ft84 có 3 entries.
- Tool request_directory cho .ssh báo lỗi hook “The requested directory could not be resolved”; không phải thông báo user từ chối. Dedicated Read sau đó đọc SSH config thành công, không thay permission hoặc dùng công cụ chạy nâng quyền để vượt lỗi.
- Kiểm AWS CLI qua Python subprocess gọi `aws sts get-caller-identity --query Account --output text --no-cli-pager`, chỉ xuất trạng thái: AWS CLI có cài, xác thực UNAVAILABLE, lý do “no configured credentials”. Không in account/credential.
- Connector aws-mcp: WaitForMcpServers báo ready; chưa có kết quả API AWS qua connector, không coi ready là đã có quyền account.

## Mốc 2 — cluster hiện tại: chỉ đọc, exit0

Đích: SSH alias ft84, user ubuntu; kubectl qua sudo k3s. Các lệnh Bash dưới đây là wrapper thực đã chạy bằng Bash tool, không phải đề xuất thực thi lại.

```bash
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=12 ft84 'sudo -n k3s kubectl get nodes -o wide; sudo -n k3s kubectl get namespace kube-system -o jsonpath="{.metadata.uid}"; printf "\n"'
```

Kết quả: exit0; ba node Ready, cùng v1.37.2+k3s1, role control-plane,etcd. kube-system UID: `14d13eda-f7ae-4d12-9085-eb986676070f`.

```bash
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=12 ft84 'sudo -n k3s kubectl get nodes -o custom-columns=NAME:.metadata.name,INTERNAL-IP:.status.addresses[0].address,POD-CIDR:.spec.podCIDR,FLANNEL-BACKEND:.metadata.annotations.flannel\.alpha\.coreos\.com/backend-type; sudo -n k3s kubectl -n flash-ticket get deployments,statefulsets; sudo -n k3s kubectl -n flash-ticket get hpa; sudo -n k3s kubectl get nodes ft176 ft0 --ignore-not-found'
```

Kết quả exit0:

| Tên Kubernetes Node thực | InternalIP | PodCIDR | Trạng thái |
|---|---|---|---|
| ft84 | 172.31.41.236 | 10.42.0.0/24 | Ready |
| server-1 | 172.31.43.219 | 10.42.1.0/24 | Ready |
| server-2 | 172.31.44.164 | 10.42.2.0/24 | Ready |

Không tự đổi tên Node server-1/server-2 thành alias tài liệu ft70/ft26. Mapping alias tới host vẫn cần đối chiếu trước kiểm mạng liên node.

- 9 Deployment Ready1/1: api-gateway, assistant-service, booking-service, event-service, frontend, keycloak, payment-service, ticket-service, user-service.
- discovery-server StatefulSet Ready1/1.
- 5 HPA Booking/Event/Payment/Ticket/User đều min=max1, replicas1.
- Truy vấn ft176/ft0 không trả Node nào.
- Cột Flannel backend trả `<none>`: không phải bằng chứng backend khác VXLAN hoặc không có CNI; phép truy vấn này chưa xác minh CNI runtime.
- Chưa kiểm uid/restart baseline đầy đủ, metrics, CA endpoint từ node mới, tài nguyên/mạng trên máy mới; Task1 chưa đạt.

```bash
date -u '+%Y-%m-%dT%H:%M:%SZ'
```

Kết quả: `2026-11-28T09:37:36Z`.

## Mốc 3 — điểm dừng an toàn

Chưa có các đầu vào bắt buộc cho hai máy mới:

1. SSH host fingerprint lấy từ nguồn tin cậy độc lập.
2. Kênh bootstrap hợp lệ độc lập với private key đã lộ: phiên quản trị hợp lệ đang có, SSM/console/Instance Connect thực sự có quyền hoặc khóa khác đã được xác nhận.
3. Đường khôi phục độc lập sử dụng được trước thu hồi trust cũ.

Không tự thử các private key khác trên máy mới, không dùng PEM đã lộ, không tắt StrictHostKeyChecking để vượt gate.

## Đã thay đổi / chưa chạy

- Local: ghi nhận plan được duyệt thực thi, tạo execution ledger và báo cáo này.
- Máy chủ: không thay đổi. Chỉ đọc từ ft84.
- Chưa sinh key mới, sửa alias/known_hosts/authorized_keys, SSH hai máy mới, cài agent, truyền token, tạo Pod chẩn đoán, sửa network hoặc gỡ taint.
- Không restart/drain/scale, không commit/push/publish.

## Rulings trong lượt thực thi

- Dùng checkout hiện tại dev/son, không tạo worktree vì task hạ tầng và không được yêu cầu worktree; rủi ro là tài liệu local không được cách ly khỏi writer khác.
- Dùng runtime assertions theo plan, không tạo test phá hoại hoặc chạy suite ứng dụng không liên quan; phần runtime chưa chạy giữ nguyên CHƯA KIỂM.
- Dừng trước Task2 thay vì dùng khóa đã lộ/bỏ host verification; đổi lại phải chờ xác nhận kênh quản trị an toàn.

## Bước tiếp theo

Người vận hành cung cấp/xác nhận kênh bootstrap và recovery độc lập cùng host fingerprints của ft176/ft0. Sau đó tiếp tục đúng Task1/2, không xin duyệt lại toàn bộ plan và không chạy lại bước chỉ đọc đã xác minh trừ khi cần kiểm drift trước thay đổi.

## Mốc 4 — người dùng cho phép thử PEM cũ, chưa xác thực được

- Ngoại lệ được cấp ở lượt tiếp theo ngày28/11/2026: “ko, b thử ssh qua key tôi gửi trước đó đi”. Chỉ cho phép thử SSH bằng PEM cũ; không suy thành quyền bỏ kiểm host-key, thu hồi khóa hoặc join khi gate còn thiếu.
- Đích: ft176/ft0 qua public IP, ubuntu/TCP22. Các lệnh thực đã chạy:

```bash
ssh -i D:/download/Key_Node.pem -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=12 -p 22 ubuntu@54.79.173.176 'id -un; hostname; sudo -n true'
```

```bash
ssh -i D:/download/Key_Node.pem -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=12 -p 22 ubuntu@32.236.21.0 'id -un; hostname; sudo -n true'
```

- Cả hai exit255: `No ED25519 host key is known ... Host key verification failed.` Dừng trước xác thực PEM; chưa kết luận key hợp lệ/không hợp lệ. Không có remote command nào được thực thi.
- Đã lấy fingerprint được công bố, chưa thêm trust:

```bash
ssh-keyscan -T 10 -t ed25519 54.79.173.176 2>/dev/null | ssh-keygen -lf -
```

```bash
ssh-keyscan -T 10 -t ed25519 32.236.21.0 2>/dev/null | ssh-keygen -lf -
```

- Cả hai pipeline exit0. ft176: `SHA256:8NENw4DDzHmJeGvihcLR7ufEhlzd911zjGrndzkvGxE`; ft0: `SHA256:ZKmhY19U07il9Y1sr9rPUiSQNjRURY9aWFaE1HuGNcc`.
- ssh-keyscan không xác thực danh tính máy chủ và không phải kênh đối chiếu độc lập. Không ghi known_hosts, không đổi khóa/config máy chủ, không join. Chờ xác minh fingerprint độc lập hoặc quyết định rõ về ngoại lệ trust lần đầu; recovery gate trước thu hồi khóa vẫn giữ nguyên.

## Mốc 5 — TOFU được duyệt, SSH thành công, kiểm máy mới

Người dùng xác nhận “Tin lần đầu (TOFU)”. Đã dùng Python/subprocess thu lại ED25519 host keys và kiểm fingerprint chính xác bằng hai giá trị ở Mốc4 trước ghi file plan-local `.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/known_hosts.tofu`. Hai fingerprint khớp; không sửa global known_hosts, không tắt strict checking. Đây là ngoại lệ TOFU được user cấp, không coi là đối chiếu độc lập.

Lệnh xác thực thực đã chạy cho từng IP (thay IP ở dòng cuối bằng đúng đích như hai lệnh riêng dưới đây):

```bash
ssh -i D:/download/Key_Node.pem -o UserKnownHostsFile=D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/known_hosts.tofu -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=12 -p 22 ubuntu@54.79.173.176 'id -un; hostname; sudo -n true'
```

```bash
ssh -i D:/download/Key_Node.pem -o UserKnownHostsFile=D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/known_hosts.tofu -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=12 -p 22 ubuntu@32.236.21.0 'id -un; hostname; sudo -n true'
```

Cả hai exit0: ubuntu, hostname ip-10-80-1-147/ip-10-80-1-218, sudo-n true thành công.

Sau đó, trên từng host qua cùng wrapper SSH/pin (không có `-p 22`, SSH dùng default22), đã chạy nguyên remote command sau bằng Bash tool; đây là lệnh thực chứ không phải đề xuất:

```bash
date -u +%Y-%m-%dT%H:%M:%SZ; uname -m; free -m; df -h /; ip -br address; ip route; timedatectl show -p NTPSynchronized; for s in k3s k3s-agent amazon-ssm-agent snap.amazon-ssm-agent.amazon-ssm-agent; do printf "%s=" "$s"; systemctl is-active "$s" 2>/dev/null || true; done; if sudo -n test -d /var/lib/rancher/k3s; then printf "K3S_DATA_PRESENT\n"; else printf "NO_K3S_DATA\n"; fi; sudo -n ss -lntup
```

Kết quả snapshot:

| Node | UTC | RAM total/available MiB | Root free | Điều kiện |
|---|---|---|---|---|
| ft176 | 2026-11-28T09:44:09Z | 7776/7259 | 26GiB | x86_64, privateIP đúng trên enp39s0/24, NTPyes, chưa có K3s data, snap SSM agent active |
| ft0 | 2026-11-28T09:44:11Z | 7776/7286 | 4.7GiB | x86_64, privateIP đúng trên enp39s0/24, NTPyes, chưa có K3s data, snap SSM agent active |

SSM agent active không chứng minh user có thể mở Session Manager để recovery. ft0 disk nhỏ cần theo dõi; chưa resize/cleanup hoặc cam kết đủ chứa image/workload.

Đã chạy `ssh ... ft84 'sudo -n k3s kubectl get nodes -o json'` qua Python/subprocess, chỉ xuất các trường node/hostnameLabel/Flannel/taints/pressure: cả ba node cũ dùng VXLAN, underlay privateIP đúng, không taint và không Memory/Disk/PIDPressure. Không in Node JSON nguyên bản. Đây là xác minh CNI bổ sung, khắc phục giới hạn custom-column ở Mốc2.

## Mốc 6 — tạo khóa mới tương tác, đang chờ người dùng

Đích: Terminal PowerShell local, tab c1, cwd repository. Đã khởi chạy:

```powershell
ssh-keygen -t ed25519 -a 64 -f C:/Users/sondimid/.ssh/ft-workers-20261128 -C ft-workers-admin
```

Trước đó Glob xác nhận đường key này chưa tồn tại. Người dùng nhập passphrase trực tiếp trong terminal; không đưa passphrase vào chat. Trạng thái tại mốc này chưa kết luận key tạo xong; kết quả tiếp nối ở Mốc7.

## Mốc 7 — khóa mới và alias SSH đã hoạt động

- Terminal c1 xác nhận keypair tạo xong; fingerprint public key `SHA256:GJesdqN645Dip4XCJIIItz98srqbZ7CN8hk2eTFjTfA`. Kiểm local bằng Python/subprocess `ssh-keygen -lf` public file và `icacls` private file: fingerprint khớp; ACL chỉ user hiện tại, SYSTEM và Administrators. Không đọc nội dung private key; không kết luận có/không có passphrase từ khả năng batch SSH.
- Kiểm effective sshd trên cả hai host: publickey=yes, AuthorizedKeysCommand=none, AuthorizedKeysFile gồm .ssh/authorized_keys và .ssh/authorized_keys2. .ssh0700 và authorized_keys0600, uid1000, không symlink. Mỗi file hiện có fingerprint cũ `SHA256:k4WvUphvmDViBEWCWb+R1MG79DMV5PIJRpsPl+aZmR0`.
- Đã thực thi helper local qua Python -I, chỉ chuyển public key mới bằng SSH PEM được user cho phép; lock file, backup0600, append và kiểm toàn bộ fingerprints cũ vẫn còn. Remote source trong helper `install-worker-public-key.py` ở workspace của plan; không chứa private key/token.

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/install-worker-public-key.py ft176
```

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/install-worker-public-key.py ft0
```

Cả hai exit0, PUBLIC_KEY_ADDED; backup ft176 `/home/ubuntu/.ssh/authorized_keys.before-ft-workers-i3a4ecr9`, ft0 `/home/ubuntu/.ssh/authorized_keys.before-ft-workers-4g4k4lcj`. Đây là backup riêng tư, không restore toàn file để hồi trust khóa đã lộ.

Sau khi user yêu cầu “Try again”, không chạy lại append. Đã kiểm SSH riêng từng IP bằng key mới, IdentityAgent=none, BatchMode=yes, PreferredAuthentications=publickey, PasswordAuthentication=no, KbdInteractiveAuthentication=no, StrictHostKeyChecking=yes, UserKnownHostsFile trỏ pin của plan; cả hai exit0, ubuntu/đúng hostname/sudo-n true.

Đã tạo file bền vững `~/.ssh/known_hosts_ft_workers` bằng đúng hai host-key đã được user chấp nhận TOFU (không thay global known_hosts), thêm hai stanza ft176/ft0 trong SSH config dùng key mới, cổng22 và strict checking; giữ nguyên stanza cũ. Không phụ thuộc trust file scratch cho việc dùng alias lâu dài.

Kiểm alias thực đã chạy:

```bash
ssh -S none -o BatchMode=yes -o IdentityAgent=none -o PreferredAuthentications=publickey -o PasswordAuthentication=no -o KbdInteractiveAuthentication=no -o ConnectTimeout=12 ft176 'id -un; hostname; sudo -n true'; a=$?; ssh -S none -o BatchMode=yes -o IdentityAgent=none -o PreferredAuthentications=publickey -o PasswordAuthentication=no -o KbdInteractiveAuthentication=no -o ConnectTimeout=12 ft0 'id -un; hostname; sudo -n true'; b=$?; printf 'ft176_exit=%s ft0_exit=%s\n' "$a" "$b"; test "$a" -eq 0 && test "$b" -eq 0
```

Kết quả: ft176_exit=0 ft0_exit=0; cả hai đúng ubuntu/private hostname. `ssh -G` qua Python/subprocess xác nhận đúng host/user/port/key, IdentitiesOnly=yes, StrictHostKeyChecking=true và file pin bền vững.

**Chưa hoàn tất SSH rotation:** khóa cũ vẫn được giữ có chủ ý. Đường recovery độc lập chưa được người vận hành xác nhận sử dụng được; SSM agent active không chứng minh mở được Session Manager. User sau đó chỉ đạo tiếp tục join; không dùng gate thu hồi khóa để chặn join nữa, xem Mốc8.

## Mốc 8 — đã bắt đầu quy trình join, bị chặn mạng trước cài đặt

- Người dùng chỉ đạo: “mở để làm gì, ssh đc rồi thì bạn tiếp tục cho nó join vào cum k8s đi”. Tiếp tục join bằng khóa mới; giữ khóa cũ, hoãn thu hồi/recovery. Không coi đây là quyền sửa AWS networking hoặc bật scheduling khi mạng chưa đạt.
- Đã kiểm lại từ ft84:3 node cũ Ready/cùng version,10 workload Ready1/1, kube-system UID vẫn khớp. Token chỉ kiểm file readable, không xuất giá trị.
- Lệnh thực:

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/join-worker.py ft176
```

- Background boogm1nft exit1: lock deploy chung được acquire/release; lưu baseline không-secret vào workspace local. Preflight private API connection lỗi trước mọi ghi `/etc/rancher/k3s/config.yaml`, token transfer hoặc installer. Chưa tạo Node ft176, chưa thử cài ft0.
- Helper dùng stdin SSH cho remote preflight. Trình tự kiểm: identity privateIP, không có K3s data/config/token, TCP6443 tới3 server, route/source. Nếu đạt mới ghi config/token và cài; vì bước TCP thất bại nên mọi thao tác sau chưa chạy.

### Chẩn đoán thực đã chạy

1. Kiểm socket từ ft176 ban đầu không đặt socket timeout, Bash tự đưa nền b521kfcy9; đã TaskStop, không khởi động dịch vụ hay đổi mạng. Thay bằng remote Python ThreadPoolExecutor, mỗi kết nối timeout5s, trên cả ft176/ft0. Chỉ thử đúng TCP6443 của3 API đã biết, không quét port.
2. Qua SSH aliases ft84/ft70/ft26, chạy remote Python dùng `sudo -n ss -lnt 'sport = :6443'`, `ip -j route get` tới hai IP mới, TCP22 timeout5s và `sudo -n ufw status`.
3. Qua SSH cả5 host, remote Python urllib IMDSv2 chỉ đọc `mac`, `network/interfaces/macs/<mac>/vpc-id`, `subnet-id`, `security-group-ids`, `local-ipv4`. Không đọc IAM credentials hoặc xuất IMDS token.
4. Read-only inventory helper đầu tiên lỗi decode cp1252 khi nhận UTF-8; chạy lại với bytes và json.loads thành công. Không có thay đổi infrastructure từ lỗi helper này.

| Nguồn | Đích | TCP6443 |
|---|---|---|
| ft176 | ft84 /172.31.41.236 | OK |
| ft176 | ft70 /172.31.43.219 | TimeoutError |
| ft176 | ft26 /172.31.44.164 | TimeoutError |
| ft0 | ft84 /172.31.41.236 | OK |
| ft0 | ft70 /172.31.43.219 | TimeoutError |
| ft0 | ft26 /172.31.44.164 | TimeoutError |

Cả3 API đang LISTEN*:6443, UFW inactive. Chiều TCP22 từ ft84 tới hai worker OK; từ ft70/ft26 tới hai worker timeout. Đây là bằng chứng bổ sung về khác biệt network reachability; không yêu cầu mở SSH liên node để chữa K3s, không suy TCP22 timeout chứng minh UDP8472 bị chặn.

### Network identity đã xác minh

| Node/alias | VPC | Subnet | SG |
|---|---|---|---|
| ft84 | vpc-051c715b89e046bc6 | subnet-00f0a4a0db68d40dc | sg-002103a96c5f83da4 |
| ft70 /server-1 | vpc-051c715b89e046bc6 | subnet-00f0a4a0db68d40dc | sg-08d95e8f239e9fd57 |
| ft26 /server-2 | vpc-051c715b89e046bc6 | subnet-00f0a4a0db68d40dc | sg-070fb09f54de3c7da |
| ft176 | vpc-0469f7ad4e8bab9d3 | subnet-0749a2bd08fd3f45f | sg-0cfb893f6c5040abc |
| ft0 | vpc-0469f7ad4e8bab9d3 | subnet-0749a2bd08fd3f45f | sg-0048aa433ed72252a |

Các server cũ cùng VPC/subnet nhưng SG khác nhau; hai worker mới cùng peer VPC/subnet nhưng SG khác nhau. SG là điểm cần đối chiếu, chưa có actual rule/NACL/route-table AWS để kết luận chính xác nguyên nhân. Không tự thêm rule hoặc đổi port.

### Trạng thái và delta mạng cần xử lý

- BLOCKED_NETWORK, không phải recovery/SSH blocker. Chưa cài agent hoặc chuyển join token, cả hai config chưa tồn tại ở lúc kiểm.
- Cần xác minh/cho phép private TCP6443 từ10.80.1.147/32 và10.80.1.218/32 tới server ft70/ft26, theo cùng policy cụm; giữ private API, không0.0.0.0/0.
- Trước mở workload cần bảo đảm UDP8472 hai chiều giữa cả5 node và TCP10250 theo kubelet/metrics topology; các luồng này chưa được runtime nghiệm thu, không báo PASS trước.
- Chưa có quyền/credential AWS để xem/sửa rule trong lượt này; chỉ read-only IMDS. Cần người quản trị AWS đối chiếu SG/NACL/outbound và xử lý delta đã xác định. Sau đó retry kiểm bounded TCP trước join; không chạy installer để lách lỗi mạng.
- Giữ nguyên tất cả node cũ/workload, replica1 và trust khóa cũ. Không commit/push/publish. Baseline/ledger/command-log local đã cập nhật.

## Mốc 9 — khôi phục AWS MCP và bổ sung SG private

User giao dùng AWS MCP cấu hình, sau đó duyệt đăng nhập lại AWS. Profile thực của proxy là aws-toolkit, không phải default. Trước login, `initialize` trực tiếp qua cấu hình proxy trả JSON-RPC -32603: session expired/credentials changed, yêu cầu aws login; đây là nguyên nhân discovery thiếu tool trong kiểm tra trực tiếp.

Lệnh local thực:

```powershell
aws login --profile aws-toolkit
```

Terminal c2 xác nhận đăng nhập thành công; kiểm `aws sts get-caller-identity --profile aws-toolkit --output json --no-cli-pager` thành công, account549475121483, root. Chưa thay default region profile; toàn bộ EC2 API target ap-southeast-2. Đã đóng terminal login khi hoàn tất. Không ghi credentials/login authorization URL vào báo cáo.

- Proxy initialize thành công, server MCP Proxy for AWS2.0.0, tools/list trả8 tool gồm aws___run_script. Tool chưa hiện dưới namespace native của phiên, vì vậy dùng chính cấu hình proxy với client JSON-RPC local; không thay credential/config hoặc bỏ permission denial. Không còn kết luận server không có tool.
- Đọc DescribeSecurityGroups và DescribeRouteTables qua AWS CLI với profile/region cụ thể, không sửa qua CLI. Xác minh đúng3 SG và owner/VPC, outbound allow-all. Main route table rtb-09f41a042e5008b80 có10.80.1.0/24→pcx-0e3807862f20d1a7c Active; không đổi route.
- Native tools không được cung cấp không đồng nghĩa API server không có tool; đã xác minh8tool trực tiếp. Lấy schema aws___run_script trước gọi, không đoán giao diện.
- Đã gọi MCP tool aws___run_script qua helper với đúng request đã ghi trong workspace:

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/aws-mcp-client.py D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/aws-sg-private-worker-request.json
```

Result status success/isError=false, api_calls xác nhận GetCallerIdentity, DescribeSecurityGroups/NetworkInterfaces/RouteTables,3 lần AuthorizeSecurityGroupIngress và DescribeSecurityGroupRules đều success. SG attachment chỉ đúng3 EC2 dự kiến trước khi ghi. Thêm16rule:

| SG | Rule mới |
|---|---|
| ft84 sg-002103a96c5f83da4 | UDP8472 và TCP10250, mỗi cổng từ10.80.1.147/32 và10.80.1.218/32:4rule |
| ft70 sg-08d95e8f239e9fd57 | UDP8472, TCP10250, TCP6443 từ cùng2IP/32:6rule |
| ft26 sg-070fb09f54de3c7da | UDP8472, TCP10250, TCP6443 từ cùng2IP/32:6rule |

Đã lưu exact ruleIDs phục vụ rollback trong aws-sg-private-worker-result.json của plan workspace; chỉ revoke đúng rule mới nếu rollback được giao, không xóa rule cũ. Không sửa route/NACL/outbound/account worker. ft84 có sẵn rule TCP6443 từ0.0.0.0/0; đã báo user, không tự xóa ngoài scope, không coi đây là rule do task tạo.

Kiểm TCP thực sau thay đổi: cả ft176/ft0 tới172.31.41.236/172.31.43.219/172.31.44.164 trên6443/10250 đều OK (12checks). Một helper kiểm ban đầu exit1 không có stdout; SSH độc lập vẫn exit0, helper sửa sang compile script trước chạy và kiểm bounded5s sau đó PASS12/12. Không cài đặt mù sau một exit0 chưa có assertion.

## Mốc 10 — ft176 đã join, kiểm mạng Pod đạt

Retry join helper tạo baseline mới tên riêng theo nanosecond để không ghi đè baseline trước lần lỗi. Lệnh thực:

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/join-worker.py ft176
```

Background b0n92a1uo exit0: acquire/release deploy lock; kiểm identity/routes/API; tạo config/root0600 và token/root0600. Token chuyển trực tiếp từ stdout SSH ft84 sang stdin SSH worker qua pipe OS, không materialize trong Python, không log/args/env hoặc file local. Installer tag v1.37.2+k3s1, binary checksum verification thành công. k3s-agent active, Node ft176 Ready, InternalIP10.80.1.147, version đúng, không control-plane/etcd label, validation NoSchedule còn nguyên.

Image diagnostic chính thức library/python3.12-alpine được resolve qua Docker Registry, pin Linux/amd64 digest sha256:a61cbd76a882645de7f91423329fe43a67eed60d7da24f9e5331414bb3618b20. Không khởi động app image hoặc consumer. Pod requests10m/24Mi, limit100m/64Mi, nonroot10001, dropALL, không hostNetwork/hostPath/token serviceaccount. Chỉ namespace task-owned ft-worker-join-check; không nhận ownership tài nguyên khác.

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/worker-network-check.py create ft84 server-1 server-2 ft176 && python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/worker-network-check.py test
```

Background blnu0f2a8 exit0:4diagnostic Pods Ready;6/6hướng ft176↔3node cũ HTTP200 marker đúng và payload65536bytes; DNS kubernetes.default, ServiceDNS và ClusterIP PASS. Đây là kiểm mạng Pod thực qua VXLAN, không chỉ SG hoặc TCP host.

`kubectl top node ft176` trả CPU12m/memory411Mi; workload cũ9Deployment+Eureka Ready1/1,5HPAmin=max1. Chưa gỡ taint.

## Mốc 11 — ft0 đang join; phát hiện gate dependency

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/join-worker.py ft0
```

Background btxdh347i exit0: ft0 agent active, NodeReady/worker-only, privateIP10.80.1.218, versionv1.37.2+k3s1, validationNoSchedule giữ nguyên; config/token0600, installer checksum verified. Root còn4.2GiB ngay sau cài agent, chưa phải dung lượng sau app images.

Qua `kubectl exec -i -n ft-worker-join-check net-ft176 -- python -I -`, kiểm socket bounded5s từ Pod tới private ft84:5432/27017/6379 TimeoutError,5672/8080 OK. Không dùng credential ở phép TCP này. SG dữ liệu ft84 chưa có source worker/32; không tự mở DB/cache ngoài delta16rule K3s. Giữ validation taint, chưa auth DB/Mongo/Redis/AMQP và chưa mở scheduling.

Đã đọc tên key Secret bằng go-template, không xuất value, để thiết kế auth diagnostic tối thiểu sau khi mạng dữ liệu được phép. Đã query version public PyPI cho client dự kiến; chưa cài package hoặc chạy auth Pod vì TCPgate còn chặn. Không claim dependency readiness từ NodeReady.

## Mốc 12 — cả hai worker Ready; mạng14/14đạt, giữ admission đóng

Lệnh thực để thêm Pod kiểm trên ft0 và kiểm đầy đủ:

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/worker-network-check.py create ft0 && python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/worker-network-check.py test
```

bgvi3wbar exit1:13/14hướng đạt, một mẫu lỗi ft0→server-2, DNS/ClusterIP của cả2worker đạt. Không gọi toàn ma trận PASS từ lần này. Kiểm trực tiếp ft0→PodIP net-server-2 bằng urllib3lần liên tiếp với timeout8s: cả3 HTTPmarker+65536bytes PASS (0.205s/0.005s/0.005s). Không sửa SG/CNI hoặc restart để làm phép thử qua.

Giảm concurrency helper5→2 để giảm tải các phiên SSH diagnostic, bổ sung loại exception khi lỗi; chưa chứng minh concurrency là nguyên nhân. Lệnh thực:

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/worker-network-check.py test
```

bhit7ck00 exit0: **14/14hướng** HTTP200/marker đúng/payload65536bytes; DNS và ClusterIP trên cả ft176/ft0 PASS. Nguyên nhân mẫu lỗi ban đầu chưa xác định; không gọi đây là load/HA proof. Bảng kết quả cuối lưu network-result-2-workers.json.

Từ Pod net-ft0 kiểm TCP tới private ft84 như ft176:5432/27017/6379 TimeoutError,5672/8080 OK. Cả2worker chưa đủ điều kiện ứng dụng. Chưa thử auth dependency khi TCP chưa đạt. Không tự thêm rule DB/cache.

Kiểm hậu join qua kubectl JSON: cả5node Ready, noMemory/Disk/PIDPressure; ft176/ft0 giữ validationNoSchedule, không thêm etcd/server. Metrics có số cả2worker. So sánh Pod nghiệp vụ với baseline trước join: không thay UID/restartCount, không thiếu Pod nào;10workloadReady1/1,5HPAmin=max1 giữ nguyên.

Qua SSH mỗi worker, sudo Python stat kiểm config/token uid0/gid0/mode0600/nonempty, không đọc nội dung token; config vẫn có taint, không cluster-init. Agents active. Đĩa sau pull diagnostic:ft0 free4.1GiB,ft176 free26GiB.

Dọn tài nguyên thử sau lưu bằng chứng:

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/cleanup-network-check.py
```

Exit0: xác minh namespace và từng tài nguyên có ownershiptask (ngoại lệ kube-root-ca tự sinh), đúng5Podexpected, xóa namespace ft-worker-join-check và kiểm không còn. Không chạm namespace nghiệp vụ. Helper tự rà AST và16rule delta chỉ các nguồn /32/cổngK3s đạt; không có fresh reviewer/subagent độc lập trong lượt này, self-review không thay nghiệm thu runtime.

### Trạng thái bàn giao hiện tại

- **Đã xong:** AWS MCP reauth/tool-discovery;16privateSG rules; SSH key mới/alias; join ft176/ft0 Ready cùngversion; metrics, mạngPod14/14 và DNS/ClusterIP; cleanupdiagnostics.
- **Chưa xong:** workload admission, dependency authenticatedchecks và appimagepull. Hai worker giữ taint validation, không nhận ứng dụng thông thường. Khóa PEMcũ chưa thu hồi theo chỉ đạo giữ để tiếp tục join; risk còn tồn tại.
- **Cần duyệt delta:** thêm6rule trên SGft84 sg-002103a96c5f83da4: TCP5432/27017/6379, mỗi cổng từ10.80.1.147/32 và10.80.1.218/32. Không mở public, không GRANT/đổi DB/credential/TLS. Sau đó kiểm TCP+auth đúng principal, pull appimage với entrypoint vô hại, đạt mới gỡ taint.
- Không tự resize ft0, không xóa public6443rule có sẵn, không restart/scale/deletePodnghiệp vụ hoặc commit/push. Source spec/plan giữ policy appmộtPod.

## Mốc 13 — delta private dữ liệu được duyệt, authenticatedchecks đạt

Người dùng xác nhận “Cho phép mở private”: phạm vi đúng6rule TCP5432/27017/6379 trên SGft84, mỗi cổng từ2workerIP/32; không đổi DB/account/TLS hoặc mở public.

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/aws-mcp-client.py D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/aws-sg-data-worker-request.json
```

b5veesvro exit0: MCPstatussuccess, APIaudit GetCallerIdentity/DescribeSecurityGroups/DescribeNetworkInterfaces/AuthorizeSecurityGroupIngress/DescribeSecurityGroupRules tất cảsuccess. Xác minh owner549475121483,VPCđúng, SGchỉgắnft84 trước sửa. Created6ruleIDs sgr-02240717cf5c3c135,sgr-07e6b715a39ff35bc,sgr-08b9c37c8877a4eb3,sgr-0a22cc93ada9270c6,sgr-0b5c016185fb9aa59,sgr-0c6cd318d196e80d0. Readbackđúng6cặp port/source; không xóa rulekhác. ResultprivateJSON lưu trong workspace, khôngcredential.

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/run-dependency-checks.py
```

bw4c9up92 exit0:2Podtạm trongnamespaceflash-ticket để tham chiếu đúng Secret có sẵn; chỉspecificSecretkeyRefs (4DBpasswords,MongoURI,Rabbitpassword,Redispassword), khôngenvFromtoànbộSecret, khôngSAtoken/hostPath/hostNetwork/privileged. ConfigMapscript khôngcredential; nonroot10001/dropALL. Initcontainer cài clientversions đã pin vàoemptyDir, khôngsửaimage/applicationdependency/host:pg8000=1.31.6,pymongo=4.20.2,redis=8.2.0,pika=1.5.0. Khôngpersistcredentiallocal, khônginURI/password/exceptiontext.

Cảft176 vàft0 phaseSucceeded, **8/8checks mỗiworker**:

- BOOKING/PAYMENT/EVENT/TICKET_POSTGRES_SELECT1: kết nối từ configmapURL/user vàđúngsecretpassword, SELECT1/rồirollback/close.
- MONGO_AUTH_PING: URIhiệnhành, ping/close; khôngghi/index.
- REDIS_AUTH_PING: principalhiệnhành, PING/close.
- AMQP_AUTH_CONNECT_CLOSE: đúnghost/vhost/user/password, connect/close; khôngdeclare/publish/consume.
- KEYCLOAK_PRIVATE_OIDC_JWKS: HTTPprivate8080, discoveryissuerkhớpconfig, JWKSread; khônglogin/userwrite.

Hai dòng log khôngđúngJSON mỗiPod được helper giữkhôngin; chỉemitcheck/status/errorType đãallowlist. Không dùng log đãlọc để kết luận hoàn toàn khôngwarning; success dựaPodexit0 và8namedassertionsđãkiểmriêng.

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/check-worker-image-pull.py
```

b29g8y0qb exit0: currentGatewayGHCRdigest pull trên cả2worker; command `/bin/sh -c 'exit 0'`, khôngstartapp/consumer, khôngenvSecret/SAtoken; resolvedimageIDkhớpPodGatewaybaseline. Kiểmchứngđại diện đườngGHCR bằngGatewaydigest, khôngtuyênbốđãpullmọiimagehoặcđủdiskmọiworkload.

Self-review local xác minh8checknamesđúng trênmỗiworker, exact6rule/sourceprivatevàASTsyntax4helperPASS; khôngfreshreviewerđộclập. Chưaclaimadmissionđếnkhihelperadmit trảkếtquả.

## Mốc 14 — admission đang thực hiện

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-28-k3s-ft176-ft0-worker-join/admit-workers.py
```

b73q7hquj **exit 0**: kiểm các artifact PASS, deploy lock, identity cụm, metrics/pressure/replica và baseline Pod UID/restart; xác minh ownership rồi dọn 4 Pod + 1 ConfigMap tạm. Backup config root-only rồi bỏ đúng taint validation trong config và Node API; không restart agent, không sửa taint khác. Backup ft176: `/etc/rancher/k3s/config.before-worker-admission-qo47gdg8`; ft0: `/etc/rancher/k3s/config.before-worker-admission-w86fk2l4`.

Kết quả helper: `WORKER_ADMISSION_PASS`, cả hai Ready/admitted, Pod nghiệp vụ giữ nguyên, không sửa replica; deploy lock đã nhả.

### Xác minh cuối độc lập

Qua SSH ft84, Python/subprocess thực hiện các read API sau bằng `sudo -n k3s kubectl`, chỉ xuất trường không bí mật:

```bash
sudo -n k3s kubectl get nodes -o json
sudo -n k3s kubectl get deployments,statefulsets -n flash-ticket -o json
sudo -n k3s kubectl get hpa -n flash-ticket -o json
sudo -n k3s kubectl get pods,configmaps -n flash-ticket -l worker-check-owner=ft-worker-join-20261128 -o json
sudo -n k3s kubectl top nodes
```

Assertions và kết quả thực: exit 0, `FINAL_RUNTIME_VERIFICATION_PASS`.

- 5/5 node Ready, không Memory/Disk/PIDPressure.
- ft176/ft0: schedulable=true, taints=[], version v1.37.2+k3s1.
- 10/10 Deployment/StatefulSet Ready 1/1; 5/5 HPA min=max=1.
- Không còn Pod hoặc ConfigMap chẩn đoán của task trong namespace flash-ticket; namespace kiểm mạng riêng đã xóa ở mốc trước.
- Metrics ft0: CPU9m, memory400Mi; ft176: CPU10m, memory408Mi. Đây là snapshot, không phải nghiệm thu chịu tải.
- Sau pull đại diện: ft0 root còn khoảng3.7GiB, ft176 khoảng25GiB; không tự resize hoặc xóa image.

### Bàn giao cuối

**Hoàn tất phần join và admission:** ft176/ft0 đã thuộc đúng cụm và có thể được scheduler chọn cho Pod mới. Không tự rebalance/scale ứng dụng, không claim Pod đang chạy đã được di chuyển sang worker mới. Khóa SSH mới/alias hoạt động; PEM cũ chưa thu hồi, recovery/thu hồi nằm ngoài phần đã hoàn tất theo chỉ đạo hoãn.

**Giới hạn:** mới kiểm pull Gateway digest đại diện, không pull mọi image hoặc chứng minh đủ dung lượng tất cả workload; chưa kiểm tải/HA đầu-cuối; một mẫu lỗi mạng trước đó đã ghi lại dù rerun14/14 đạt. Rule public6443 có sẵn ở ft84 không bị task thêm/xóa. Auth AWS đang là root theo phiên user chọn; không thay IAM trong task. Không commit/push/publish, không thay credential, GRANT, DB/TLS, control plane/datastore, endpoint hoặc policy một Pod/service.

**Rà soát:** self-review các helper và artifact + runtime assertions, không có reviewer độc lập. Giữ command log/ledger và rule-ID inventory phục vụ bàn giao; không xóa workspace audit khi không có Git commit lưu lịch sử. Nếu rollback được giao, chỉ xử lý đúng rule IDs/task-owned resources và bảo vệ workload đã có trên worker; không force-drain hoặc khôi phục khóa đã lộ.
