# ft162/ft5 — checkpoint thực thi worker join

- Ngày: 2026-11-29. Run inventory: 20261129T050319Z UTC.
- Trạng thái: **BLOCKED_ACCESS_AND_NETWORK, chưa join**.
- User “Duyệt, thực hiện” sau spec/plan; giữ khóa cũ, không thu hồi.
- [Plan](../../superpowers/plans/2026-11-29-k3s-ft162-ft5-worker-join.md), [spec](../../superpowers/specs/2026-11-29-k3s-ft162-ft5-worker-join-design.md).
- Local-only audit; không private key/token/Secret/kubeconfig/credential URL.

## 1. SSH/TOFU đã kiểm trước triển khai

Lúc2026-11-29T04:19:48Z, host key ED25519 được lấy lại và khớp fingerprint user đã chấp nhận TOFU. Pin trong `.superpowers/sdd/2026-11-29-k3s-ft162-ft5-worker-join/known_hosts.tofu`; không sửa global known_hosts.

- ft162: ubuntu + D:/download/ree.pem, exit0, hostnameip-172-31-45-50, sudo-ntrue đạt.
- ft5: ubuntu + ree.pem exit255 AUTH_DENIED; ubuntu + D:/download/csd.pem exit0, hostnameip-172-31-6-101, sudo-ntrue đạt.
- Không đọc/in PEM content, không đổi authorized_keys hoặc thu hồi khóa.

## 2. Inventory mới — đã chạy, SSH exit0 cả hai

Đích local: Python -I wrapper gọi `subprocess.run` OpenSSH, truyền remote Python source qua stdin `python3 -I -`, timeout70s. SSH argv gồm `-S none`, đúng `-i` mapping trên, `UserKnownHostsFile` pin task, `GlobalKnownHostsFile=none`, `IdentitiesOnly=yes`, `IdentityAgent=none`, `BatchMode=yes`, `StrictHostKeyChecking=yes`, publickey-only/no password/no keyboard-interactive, ConnectTimeout8, TCP22. Không SSH alias ft84 trong checkpoint này.

Các lệnh thực chạy **trên từng worker**, được remote Python gọi qua subprocess (không phải đề xuất chạy lại):

```bash
id -un
hostname
sudo -n true
uname -m
free -m
df -h /
ip -j address
ip -j route
timedatectl show -p NTPSynchronized
stat -fc %T /sys/fs/cgroup
systemctl is-active k3s
systemctl is-active k3s-agent
sudo -n test -e /var/lib/rancher/k3s
sudo -n test -e /etc/rancher/k3s/config.yaml
sudo -n test -e /etc/rancher/k3s/join-token
sudo -n ss -lntup
```

Ngoài ra remote Python đọc `/etc/os-release`, `os.cpu_count()`; lấy IMDSv2 token trong memory remote rồi chỉ đọc instance-identity document và network metadata VPC/subnet/SG/localIPv4. Không gọi IAM security-credentials, không log IMDS token hoặc lấy AWS credential. Kết quả IMDS đầu tiên thành công không miễn gate từ chối ở mốc3.

| Thuộc tính | ft162 | ft5 |
|---|---|---|
| PrivateIP/interface | 172.31.45.50/20 enp39s0 | 172.31.6.101/20 enp39s0 |
| EC2 instance | i-0880f012043636493 | i-0f11a1d045c260cf1 |
| Account/region | 598597900865 / ap-southeast-2 | 598597900865 / ap-southeast-2 |
| VPC | vpc-076162458b466e659 | vpc-076162458b466e659 |
| Subnet | subnet-06ad4b4c8b59a012e | subnet-0bb95850a6dcb9cea |
| SG | sg-0993265bf6c39f0fa | sg-04549c89185b557a9 |
| Type/CPU | m7i-flex.large /2 | c7i-flex.large /2 |
| RAM total/available | 7775/7280MiB | 3811/3342MiB |
| Disk root free | 43GiB | 22GiB |
| OS/arch/cgroup/NTP | Ubuntu26.04.1/x86_64/cgroup2/yes | giống ft162 |
| K3s paths | cả3không tồn tại | cả3không tồn tại |
| k3s/k3s-agent | inactive/inactive | inactive/inactive |

Không có listener6443/10250/8472 trong snapshot; chưa cài agent nên absence không là lỗi service.

Artifact local: `.superpowers/sdd/2026-11-29-k3s-ft162-ft5-worker-join/runs/20261129T050319Z/host-inventory.json`.

## 3. IMDS mở rộng — bị chặn, không chạy

Một command mới dự định SSH hai host, PUT `http://169.254.169.254/latest/api/token` để lấy token IMDSv2 TTL60, rồi chỉ đọc `network/interfaces/macs/<mac>/vpc-ipv4-cidr-blocks` và `subnet-ipv4-cidr-block` cùng network checks.

Bash auto-mode classifier **DENIED trước thực thi**: cần xác nhận rõ việc truy cập IMDSv2 control endpoint bằng PUT trên cả hai host. Không retry lệnh, đổi permission mode, tool hoặc nhờ phiên khác thực hiện thay. Không có kết quả exact VPC CIDR từ command này.

## 4. Network-only, không IMDS — đã chạy

Sau denial chỉ chạy công việc độc lập: cùng SSH wrapper publickey/pin, stdin remote Python **không HTTP metadata request**, gọi các lệnh thực dưới đây:

```bash
ip -j route get 172.31.41.236
ip -j route get 10.80.1.147
ip -j route get 10.80.1.218
```

Remote Python `socket.create_connection((ip,port),timeout=5)` qua ThreadPoolExecutor3 kiểm đúng ba target sau trên mỗi worker. Không quét port, không đọc credential.

| Nguồn | Đích tham chiếu | TCP check |
|---|---|---|
| ft162 | 172.31.41.236:6443 | OSError |
| ft162 | 172.31.41.236:5432 | OSError |
| ft162 | 10.80.1.147:5432 | TimeoutError |
| ft5 | 172.31.41.236:6443 | TimeoutError |
| ft5 | 172.31.41.236:5432 | TimeoutError |
| ft5 | 10.80.1.147:5432 | TimeoutError |

Wrapper SSH/Python exit0 cả hai chỉ nghĩa thu thập kết quả thành công, **không phải network PASS**. Target là endpoint tham chiếu từ tài liệu/brief; chưa fresh-verify vị trí replica hoặc cụm live trong phiên này.

Routeft162 tới172.31.41.236: `dev=enp39s0, prefsrc=172.31.45.50`, không gateway. Connected subnet172.31.32.0/20 chứa địa chỉ ft84 tham chiếu, trong khi VPC mới khác VPC cụm đã ghi nhận `vpc-051c715b89e046bc6`. Đây là bằng chứng overlap/routing blocker nghiêm trọng; full VPC CIDR/current cluster topology vẫn cần xác minh. Không kết luận root cause chỉ là SG và không đề xuất mở rule/peering đơn giản là đủ.

Artifact: run dir trên, `private-network-without-imds.json`.

## 5. Dừng / phần chưa chạy

- Chưa SSH ft84, chưa xác minh cluster UID/version/active membership/replica live. Brief có gate ft84 từng bị từ chối ở phiên khác; không dùng phiên này vượt gate đó.
- Chưa cài/tải installer, ghi config/token, truyền join token, tạo Node/diagnostic Pod, sửa SG/route/NACL hoặc gỡ taint.
- Không sửa khóa/port/Secret/DB/HPA hoặc restart/drain bất kỳ node nào; không commit/push.
- Chưa chạy fixture-negative gate tests vì inventory/permission blocker còn mở; không đánh Task1 hoàn tất.
- Cần xác nhận IMDSv2 inventory trên đúng hai máy hoặc chủ account cung cấp VPC CIDR/route inventory. Cần làm rõ overlap trước khi chọn giải pháp network ngoài native-private hiện hành. Không tự chuyển public/VPN/đổi VPC hoặc tái tạo máy.

## 6. IMDSv2 được duyệt — CIDR đã xác minh

User xác nhận “Cho phép IMDSv2”. Đã chạy lại đúng phần inventory network trên cả hai host, không SSH ft84, không chạy network mutation. Local Python -I gọi cùng SSH wrapper/pin ở mục2, remote `python3 -I -` dùng urllib: PUT `http://169.254.169.254/latest/api/token` TTL60; token chỉ ở remote memory; GET metadata `network/interfaces/macs/`, rồi `vpc-id`, `vpc-ipv4-cidr-blocks`, `subnet-id`, `subnet-ipv4-cidr-block`, `local-ipv4s` cho từng interface. Không đọc IAM credentials hoặc xuất token.

Kết quả cả hai SSH/remote exit0:

| Node | VPC | VPC CIDR | Subnet CIDR | Private IP |
|---|---|---|---|---|
| ft162 | vpc-076162458b466e659 | 172.31.0.0/16 | 172.31.32.0/20 | 172.31.45.50 |
| ft5 | vpc-076162458b466e659 | 172.31.0.0/16 | 172.31.0.0/20 | 172.31.6.101 |

Artifact run `20261129T050319Z/approved-imdsv2-cidrs.json`.

CIDR mới trùng VPC cụm cũ172.31.0.0/16 đã ghi trong inventory lịch sử; chưa đọc lại ft84 vì gate quyền riêng chưa được user xác nhận. AWS VPC Peering không hỗ trợ CIDR overlapping, thêm SG không giải quyết được đường native-private này. Không cài agent/truyền token hoặc tự chuyển sang public/VPN.

Cần quyết định delta thiết kế: ưu tiên tạo worker thay thế trong VPC CIDR không chồng lấn rồi nối private phù hợp (không tự chọn CIDR hoặc xóa máy hiện có); hoặc thiết kế VPN có lớp địa chỉ riêng và đánh giá toàn bộ inter-node/dependency. Cả hai vượt plan join hiện tại, cần duyệt thiết kế/quyền AWS riêng. Giữ nguyên hai máy và khóa cũ.

## 7. Đăng nhập account mới và kết nối MCP riêng — đạt

User yêu cầu setup login/connect và xác nhận mở đăng nhập. CLI2.42.4; `aws login --profile friend-workers --region ap-southeast-2 --remote` đã hoàn tất theo user/terminal. Không lưu authorization code, URL đăng nhập hoặc credential vào evidence. Profile mới không ghi đè aws-toolkit.

Lệnh xác minh local thực chạy trong Terminal:

```bash
aws sts get-caller-identity --profile friend-workers --region ap-southeast-2 --output json --no-cli-pager
```

Exit0, account598597900865, assumed-role AccountFullAccessRole; không cần root hoặc access key trong chat. Đã đóng tab kiểm identity sau đọc kết quả.

MCP chung cấu hình AWS_MCP_PROXY_PROFILES=aws-toolkit vẫn dùng account549475121483. Mở subprocess MCP Proxy for AWS riêng từ cấu hình hiện có, chỉ override AWS_MCP_PROXY_PROFILES=friend-workers trong process đó; không sửa ~/.claude.json hoặc config chung. Gọi initialize→tools/list, đối chiếu schema aws___run_script có code, rồi tools/call chính tool AWS MCP. Đây không phải AWS CLI qua Bash; không dùng connection này vượt denial nào. Proxy riêng terminate sau request.

API audit account mới: GetCallerIdentity→guard598597900865, DescribeInstances(hai instanceIDs), DescribeVpcs/Subnets/RouteTables/VpcPeeringConnections, DescribeSecurityGroups(hai SG), DescribeKeyPairs — tất cả success; không mutation. Artifact `runs/20261129T050319Z/aws-friend-inventory.json`.

Kết quả: chỉ VPC default172.31/16,3default subnet,1main route table local+IGW,0peering; instances/keys ree,csd khớp inventory. SG cũ mở22/80/443 public có sẵn; không sửa chúng hoặc sao chép public policy sang SG mới.

Qua MCP account cụm cũ chỉ đọc AWS (không SSHft84): GetCallerIdentity guard549475121483, DescribeVpcs/PeeringConnections/RouteTables. Xác nhận VPCvpc-051c715b89e046bc6 CIDR172.31/16; peeringpcx-0e3807862f20d1a7c active với VPCvpc-0469f7ad4e8bab9d3 CIDR10.80/16, owner014299850355. Main route table rtb-09f41a042e5008b80 có10.80.1.0/24 qua peering. Không suy quyền accept/route trong account014299850355 từ hai profile hiện có; gate SSHft84 vẫn chưa gỡ.

## 8. Giá tham khảo cho delta EC2 mới, chưa tạo

Qua AWS MCP gọi Pricing.GetProducts regionus-east-1, filter sản phẩm Sydneyap-southeast-2, Linux/shared/OnDemand:

- m7i-flex.large: USD0.1197/hour.
- c7i-flex.large: USD0.11072/hour.
- gp3: USD0.096/GB-month, chỉ storage baseline; chưa mua IOPS/throughput thêm.
- PublicIPv4 InUse: USD0.005/address-hour.

Ví dụ hai instance loại hiện tại,2publicIPv4,tổng70GiB gp3,730hours: computeUSD168.2066 + IPv4USD7.30 + storageUSD6.72 = **USD182.2266/month (~182.23)**. Đây là ước tính chưa tax/traffic/credit/discount và chưa phí máy cũ giữ song song; không phải bill forecast. Volume sizes mới vẫn phải chốt trong delta, không suy con số filesystem là EBS size.

Còn cần: duyệt delta VPC không overlap + replacement instances/storage/network/cost và quyền account014299850355 (hoặc chủ account accept/sửa đúng route/SG). Chưa tạo VPC/SG/route/peering/EC2, chưa terminate máy cũ. Login/connect không được ghi là worker join complete.
