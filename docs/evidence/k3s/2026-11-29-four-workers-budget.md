# Bốn worker mới — checkpoint thực thi

- Ngày:29/11/2026 UTC. Plan đã được user “Duyệt, thực hiện”, Native.
- [Plan](../../superpowers/plans/2026-11-29-k3s-four-workers-budget.md); [spec](../../superpowers/specs/2026-11-29-k3s-four-workers-budget-design.md).
- Trạng thái mới nhất: **ADMITTED / VERIFIED** lúc2026-11-29T23:52:18Z. ft12/ft243/ft7/ft126 cùng4worker main-2 đã Ready/schedulable/applicationpool, không còn validationtaint ở config/API; cleanup diagnostic và kiểm sau admission exit0. Network104/104, auth96/96, image80/80, disk>=4GiB. Xem [bàn giao tám worker](2026-11-30-worker-auth-and-image-gates.md). Các mục bên dưới là lịch sử thực thi; frontend dùng artifact offline, không chứng minh GHCR pull.

- Checkpoint lịch sử (không phải trạng thái hiện tại): **BLOCKED_RUN_INSTANCES_APPROVAL**. User “Duyệt 20 rule”: ft176 +12 / ft0 +8 rule thành công, exact readback PASS 15:44:53 UTC; tổng inbound 25/17, giữ rule cũ. Network policy readback cả 3 account và negative fixtures PASS; chưa kiểm runtime. Budget 15:48:49 UTC: credit186.08USD, forecast138.63USD/headroom47.45USD đến hết10/12 UTC, chưa biến phí. RunInstances ordinal01 bị classifier từ chối trước thực thi, yêu cầu duyệt launch bộ4máy. Chưa tạo EC2. Chi tiết lệnh tại mục6. Checkpoint lịch sử: **BLOCKED_OLD_WORKER_SG_APPROVAL**. User duyệtSGbổsung: `sg-085bf217fc18963b9` được tạo trong main,32inboundrules exact/32 verified; gắn thêm vào ft84 ENI `eni-0f0478ce59437bdb0` cùng SG cũ, readbackPASS15:38:15UTC. Artifact `runs/resume-20261129T142222Z/main-supplemental-sg.json`. Bổ sung20rule vào SG ft176/ft0 bị classifier từ chối trước thực thi; chưa tạoEC2, không retry/đổi tool/quyền. Checkpoint trước:  User “Cho phép bốn route”: cả4CreateRoute success và Describe readbackactive15:33:29–15:34:11UTC; oldroutes preserved, artifact `runs/resume-20261129T142222Z/private-routes.json`. Chưa tạoEC2. SG ft84 hiện42inbound/quota60 (ServiceQuotasvpc/L-0EA8095F), tối thiểu thêm20exact/32rules sẽ thành62; chưa chạySGmutation. Cần duyệt supplementalSG riêng trênft84 hoặc phương án khác, không xóa rule cũ/tăngquota/mở rộngCIDR ngầm. Checkpoint trước:  Hai Peering mới đã tạo và accept thành công, readback **active**: `pcx-0574d14edec84482e` (main172.31/16,15:29:25UTC), `pcx-0a3329613c152116b` (workers10.80/16,15:29:51UTC). STS/VPC/CIDR đúng từng phía; Peering cũ không đổi. Hai lần preaccept đầu lỗi KeyErrorCidrBlock trướcAccept và classifier timeout trước chạy; user Try again sau đó thành công. CreateRoute private trên RT mới bị classifier từ chối trước thực thi; chưa có private/return route hoặc EC2 mới. Chi tiết checkpoint cũ:  User “Cho phép tạo SG”: CreateSecurityGroup success `sg-0be76a1fc577c8fa6`/`ft-four-workers-20261129` trongVPC mới15:01:33UTC. AuthorizeSecurityGroupIngress15rules success; DescribeSecurityGroupRules exactsetPASS15:02:56UTC: SSH22 từ27.66.96.133/32, UDP8472/TCP10250 từ7exactnodeIP/32. RuleIDs lưu `runs/resume-20261129T142222Z/security-group-created.json`; egressdefaultallowallIPv4, không publicingress. VPC/subnet/IGW/customRT đã tạo và xác minh ở checkpoint trước. CreateVpcPeeringConnection VPC mới→mainVPC `vpc-051c715b89e046bc6`/account549475121483 bị classifier từ chối trước thực thi; chưa cóPeering/EC2 mới. Không retry/đổi tool/quyền. Checkpoint trước bên dưới giữ làm lịch sử.

## 1. Local setup — đã chạy

```bash
bash C:/Users/sondimid/.claude/plugins/cache/superpowers-marketplace/superpowers/7.0.2/skills/subagent-driven-development/scripts/sdd-workspace docs/superpowers/plans/2026-11-29-k3s-four-workers-budget.md
bash C:/Users/sondimid/.claude/plugins/cache/superpowers-marketplace/superpowers/7.0.2/skills/executing-plans/scripts/task-start docs/superpowers/plans/2026-11-29-k3s-four-workers-budget.md 1
```

Exit0. Workspace `.superpowers/sdd/2026-11-29-k3s-four-workers-budget/`, Task1 brief và BASEa38b938c955fcdba740d69ad1d676feaf0ee29c2. Không commit/branch/worktree switch.

Local Python -I/configparser chỉ liệt kê profile names/region/login-method flags, không credential: aws-toolkit,default,ft-workers,friend-workers. Không suy account từ tênprofile.

## 2. STS qua3 kết nối MCP riêng — đã chạy

Adapter task-owned `aws-profile-mcp.py` dùng cấu hình MCP Proxy hiện có, set AWS_MCP_PROXY_PROFILES cho đúng subprocess; không sửa cấu hình MCP chung hoặc đọc credentials. Initialize/tools-list/schema rồi gọi AWSMCP aws___run_script, không AWSCLI qua Bash, không tựretry timeout.

Local Python ThreadPoolExecutor gọi adapter một lần mỗiprofile với `identity-request.json`, kết quả lưu run `20261129T125205Z/`:

| Profile | Account STS thực | Kết quả |
|---|---|---|
| friend-workers |598597900865,assumed-role AccountFullAccessRole|PASS account EC2 mới|
| aws-toolkit |549475121483,root|PASS account cụm|
| ft-workers |549475121483,root|Không phải account014299850355|

Cả3 API GetCallerIdentity success~12:54UTC, helperexit0. Không có profile đã xác minh cho account014299850355 và chưa có chủ account nhận thao tác accept/route/SG trong lượt này. Không thử AssumeRole/đoán trust hoặc đi qua peer.

## 3. Budget/AMI/quota/network account mới — đã chạy, read-only

Lệnh thực:

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/aws-profile-mcp.py friend-workers D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/preflight-new-account-request.json D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/runs/20261129T125205Z/preflight-new-account-result.json
```

MCP success, STS guard đúng598597900865. APIaudit: FreeTier.GetAccountPlanState; EC2 DescribeVpcs/Subnets/RouteTables/PeeringConnections/Instances(tasktag)/InstanceTypeOfferings/Images/KeyPairs; ServiceQuotas.GetServiceQuota; Pricing.GetProducts — tất cảsuccess, khôngpaginationtoken, khôngmutation.

Snapshot2026-11-29T12:56:04Z:
- FREE/ACTIVE, remainingcredit **186.08USD** (mới hơn số166.17755USD trước đó; không suy lý do thay đổi).
- Compute price m7i-flex.large SydneyLinux.1197USD/h không đổi; IPv4/gp3 dùng rate đã kiểm trước đó cùngngày.
- Từ12:56UTC tới11/12 00:00UTC còn275.0653h; Decimal forecast4VM+4IPv4+80GiBgp3 **~140.10USD**, headroom **45.98USD** trước traffic/tax/usagechưalên. Guardreserve20USD PASS. Không là billcap.
- QuotaStandardOnDemand16vCPU; m7i-flex.large offered tại2a/2b/2c, không chứng minh actualcapacity khi launch.
- AMIami-02a81e6fef210ed9e available/Canonical099720109477/x86_64/FreeTierEligible/rootminimum8GiB; keypairree tồn tại.
- Chỉ defaultVPC172.31/16/3defaultsubnet, route local+IGW,0peering. Không instance theo tasktagfour-workers-20261129. Chưa xác minh networkaccount014 nên chưa kết luận10.90/16readytoapply toàn3phía.

## 4. Chưa chạy / điểm dừng

Chưa tạo VPC/subnet/IGW/RT/SG/peering/EC2/volume/EIP; chưa SSHreviewft84 hoặc đọcSecret/token, chưajoin/diagnostic/taintmutation. Task1 chưa complete, chưa chạy negativeguardfixture hoặc cluster/runtimebindings khi ACCESS_READY chưa đạt.

Ở checkpoint ban đầu cần một tronghai: phiên AWS đúng account014299850355 có quyền tương ứng, hoặc chủ account nhận acceptpeering/sửa exactroute/SG. Điều kiện phiên đăng nhập được giải quyết ở checkpoint tiếp theo; không launchpaidVMs trước mạngready.

## 5. Resume sau đăng nhập workers — 14:15–14:17 UTC

### Đã chạy, không cloud mutation

Qua native AWS MCP của từng account, STS.GetCallerIdentity xác minh main549475121483/friend598597900865/workers014299850355. Main và workers gọi EC2 DescribeVpcs, DescribeSubnets, DescribeRouteTables, DescribeSecurityGroups, DescribeVpcPeeringConnections, DescribeNetworkAcls, DescribeInstances, DescribeAvailabilityZones, mỗi operation một lần/account. API audit đều success. Chỉ đọc network/instance metadata, không credential/Secret.

- Main: ft84 i-074b3bad4b8de92a0/private172.31.41.236, subnet00f0a4a0db68d40dc/apse2-az3, SGsg-002103a96c5f83da4, RT rtb-09f41a042e5008b80.
- Workers: ft176/ft0 vẫn10.80.1.147/10.80.1.218 trong subnet-0749a2bd08fd3f45f/apse2-az1, SG tương ứng sg-0cfb893f6c5040abc/sg-0048aa433ed72252a, RT rtb-04d4162db6ee80bc7. NACL subnet liên quan allowall ở cảhai chiều, không thay NACL. Peering cũpcx-0e3807862f20d1a7c active, giữ nguyên.
- Candidate10.90/16 không overlap VPC hiện thấy:172.31/16,10.80/16. AZ dự kiến friend ap-southeast-2a/apse2-az1, trùng physicalAZ worker cũ; không gọi HA theoAZ.
- Friend gọi FreeTier.GetAccountPlanState; EC2 DescribeVpcs/DescribeAvailabilityZones/DescribeInstanceTypeOfferings/DescribeImages(ami-02a81e6fef210ed9e)/DescribeKeyPairs(ree)/DescribeInstances/DescribeVpcPeeringConnections; ServiceQuotas.GetServiceQuota(ec2,L-1216C47A); Pricing.GetProducts(m7i-flex.large,Linux,Shared,Sydney). Không error/pagination token. Không instance/peering; AMI available/Canonical/x86/freeeligible/rootmin8GiB; quota16vCPU, offering2a/b/c.
- Snapshot14:17:11UTC: FREE/ACTIVE, credit186.08USD; EC2 rate0.1197USD/h. Decimal forecast4VM+4IPv4+80GiBgp3 tới11/12UTC=139.41USD, headroom46.67USD trước traffic/tax/usagechưacậpnhật; reserve20USD PASS. IPv4/gp3 rate từ kết quả Pricing trước cùngngày.

DryRun=True, không thực thi thay đổi:
- workers: AcceptVpcPeeringConnection(pcx-0e3807862f20d1a7c); CreateRoute(rtb-04d4162db6ee80bc7,10.90.1.0/24,pcx-0e3807862f20d1a7c); AuthorizeSecurityGroupIngress(sg-0cfb893f6c5040abc,UDP8472,10.90.1.11/32) → đều DryRunOperation, xác minh đường IAM trên các target đã kiểm, không bảo đảm điều kiện IAM cho mọi resource tương lai.
- main: CreateRoute(rtb-09f41a042e5008b80,10.90.1.0/24,pcx-0e3807862f20d1a7c); AuthorizeSecurityGroupIngress(sg-002103a96c5f83da4,UDP8472,10.90.1.11/32) → DryRunOperation.
- main: AcceptVpcPeeringConnection trên peering cũ trả OperationNotPermitted vì main là requester, không phải accepter. Đây không là bằng chứng thiếu quyền accept peering mới; không sửa hoặc thử accept thật peering cũ.

Local command độc lập đã chạy:
```bash
curl -fsS --max-time 10 https://checkip.amazonaws.com/
```
Exit28/timeout; chưa lấy được adminCIDR. Không mở SSH0/0.

### Không chạy / bị chặn

Lệnh kết hợp checkip + SSH ft84 bị auto classifier từ chối toàn bộ trước thực thi. Phần SSH được đề nghị chỉ đọc:
```bash
ssh -S none -o BatchMode=yes -o IdentityAgent=none -o StrictHostKeyChecking=yes -o PreferredAuthentications=publickey -o PasswordAuthentication=no -o KbdInteractiveAuthentication=no -o ConnectTimeout=8 ft84 'sudo -n k3s kubectl get namespace kube-system -o jsonpath="{.metadata.uid}"; printf "\n"; sudo -n k3s kubectl get nodes -o json'
```
Chưa có UID/node baseline runtime mới. Không retry/đổi công cụ/nhờ peer để vượt denial. Cần user cho phép read-only ft84; sau đó bind source SSH_CONNECTION/adminCIDR, cluster/version/CNI/dependencies và negative fixtures đúng plan. Task1 chưa complete; chưa tạo VPC/subnet/SG/route/peering/EC2, chưa join/readSecret/token hoặc thay workload tại checkpoint đó.

## 6. SG worker cũ và gate trước launch — 15:44–15:50 UTC

### Đã chạy

Đích AWS account014299850355, region ap-southeast-2, native aws-mcp-workers. User “Duyệt 20 rule”. Thứ tự API thực:

```python
STS.GetCallerIdentity()
EC2.DescribeSecurityGroups(GroupIds=['sg-0cfb893f6c5040abc', 'sg-0048aa433ed72252a'])
# Assert account014/VPCvpc-0469f7ad4e8bab9d3; only missing exact /32 entries.
EC2.AuthorizeSecurityGroupIngress(GroupId='sg-0cfb893f6c5040abc', IpPermissions=permissions_ft176)
EC2.AuthorizeSecurityGroupIngress(GroupId='sg-0048aa433ed72252a', IpPermissions=permissions_ft0)
STS.GetCallerIdentity()
EC2.DescribeSecurityGroupRules(Filters=[{'Name':'group-id','Values':['sg-0cfb893f6c5040abc','sg-0048aa433ed72252a']}])
```

- permissions_ft176: udp8472/tcp10250/tcp5432 ×10.90.1.11–14/32; permissions_ft0: udp8472/tcp10250 ×cùng4nguồn. Hai Authorize success12/8rules, exact source/port/protocol readback PASS15:44:53UTC. BaselineIPv4 rules còn nguyên; không revoke/public addition. Rule IDs trong workspace `runs/resume-20261129T142222Z/old-worker-sg-rules.json`.
- Qua từng native MCP đúng account: STS; DescribeRouteTables/PeeringConnections/Subnets/NetworkInterfaces/SecurityGroupRules/NetworkAcls, cộng DescribeInstances worker cũ/DescribeSecurityGroups egress. Hai Peering active,4private routesactive; subnet mới/worker cũ association đúng; main subnet không explicitassociation nên dùng mainRT đã xác minh. NACL cả3allowallIPv4 hai chiều; egressSGallowallIPv4; SG mới15exact, ft84supplemental32exact/attached; plannedsubnet chưa ENI. Policy readback không chứng minh runtimeTCP/UDP.
- Prelaunch GetAccountPlanState/DescribeImages/KeyPairs/Instances/GetServiceQuota/DescribeInstanceTypes đều read-only. Assertion đầu FAIL do AMI có1EBS+2ephemeral mappings, không phải nhiềuEBS. Describeallowlist xác minh root/dev/sda1 8GiB +ephemeral0/1; request dự kiến suppress/dev/sdb,/dev/sdc và root20GiB. Không mutation từ assertionFAIL. Type2vCPU8192MiB/quota16/reepresent/zeroinstances.

Local đã chạy:

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/network-policy-guards.py
```

Exit0: positivePASS; missing_accept/missing_return đều reject. Artifact network-policy-readback.json; main association/oldSGegress đã được xác minh bổ sung, không chỉ dựa snapshot cũ. Budgetrefresh15:48:49UTC FREE/ACTIVE186.08USD; Decimalforecast138.63/headroom47.45, reserve20PASS, chưa traffic/tax/delayedusage.

### Không chạy / bị chặn

Native aws-mcp-friend script dự kiến STS→DescribeInstances/Subnets→RunInstances ordinal01, ClientTokenft-four-workers-20261129-01, private10.90.1.11, m7i-flex.large/keyree/root20GiBgp3encrypted/autoIPv4/IMDSv2required/noextra disk. Auto classifier từ chối cảcall trước thực thi: cần explicit approval launch instance hoặc bộ4worker. **Không RunInstances, chưa EC2 mới**, không retry/đổi tool/profile/permission. Bộ đã chốt ordinal01–04/private10.90.1.11–14 sẽ launch tuần tự sau phê duyệt; không tự đổi type/AZ/token hoặc tạo dịch vụ phụ tại checkpoint đó.

## 7. Tạo4 EC2, xác thực host và điểm dừng installer

User “Cho phép 4 EC2”. Đích native aws-mcp-friend/account598597900865/Sydney. Mỗi call đều STS guard; DescribeInstances toànaccount trước mỗi ordinal, xác minh tập partialinstance đã biết; ordinal01 còn DescribeSubnets guardVPC/AZ. Thứ tự mutation thực:

```python
EC2.RunInstances(ClientToken='ft-four-workers-20261129-01', MinCount=1, MaxCount=1, **launch_01)
EC2.RunInstances(ClientToken='ft-four-workers-20261129-02', MinCount=1, MaxCount=1, **launch_02)
EC2.RunInstances(ClientToken='ft-four-workers-20261129-03', MinCount=1, MaxCount=1, **launch_03)
EC2.RunInstances(ClientToken='ft-four-workers-20261129-04', MinCount=1, MaxCount=1, **launch_04)
```

launch01–04: AMIami-02a81e6fef210ed9e/m7i-flex.large/keyree/subnet060aac195cff19e55/SG0be76a1fc577c8fa6, static10.90.1.11–14/autoIPv4; root/dev/sda1 20GiBgp3/encrypted/aliasaws/ebs/DeleteOnTerminationtrue, NoDevice suppress/dev/sdb,/dev/sdc. Monitoringfalse; IMDSrequired/hop1; noIAM/userdatasecret/extravolume/EIP/service. Task/ordinal/Name tagsinstance+volume. IDs saved immediately aftereachsuccess:

| Node | Instance | Public IP | Private IP | Root volume |
|---|---|---|---|---|
| ft12 | i-0fd051572fab52f55 | 3.25.193.12 | 10.90.1.11 | vol-0737e3514c359446a |
| ft243 | i-04293cc7a2ea8fd95 | 32.236.113.243 | 10.90.1.12 | vol-09dc3bd159ae04f44 |
| ft7 | i-0da7a659983def78d | 16.179.147.7 | 10.90.1.13 | vol-07660ced95bd71e9a |
| ft126 | i-07e2167f55b35a27e | 13.239.139.126 | 10.90.1.14 | vol-0fa6d7479c4cc4ba6 |

Create success01/02/03/04 lầnlượt15:51:15/15:51:53/15:52:29/15:53:08UTC. DescribeInstances, DescribeInstanceStatus, KMS.DescribeKey(alias/aws/ebs), DescribeVolumes15:53:46UTC configurationPASS: mỗi máy đúng1rootencrypted20GiBgp3/default3000IOPS125MiB/s/AWSmanagedkey/deleteflag, type/arch/key/subnet/SG/autoIPv4/IMDS/noIAM đúng. Initialstatus initializing trên3máysau,15:55:05UTC còn2máysau;15:56:27UTC cả4running/systemok/instanceok/EBSok. `instances-readback.json` là binding hiện tại.

GetConsoleOutput(Latest=True) đúng4IDs qua phiênAWSxácthực, chỉ trả ED25519fingerprint đã lọc trongmemory, không lưu/inrawconsole. Các lệnhlocal thực:

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/pin-new-hosts.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/host-preflight.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/refresh-cluster-bindings.py
```

- pin exit0: ssh-keyscan ED25519 cả4khớpEC2console, chỉ ghi taskknown_hosts; không đổi globaltrust/PEM.
- host exit0: parallel read-onlySSH tới4IP, publickeyonly/ree/IdentitiesOnly/IdentityAgentnone/StrictHostKeyCheckingyes/taskknownhosts. ubuntu/sudook/x86_64/cgroup2/NTPsync/đúngprivateIP ~7.59GiBRAM/rootfree~16.25GiB/noexistingK3sstate. socketTCPtimeout5s tới ft84private6443/5432/27017/6379/5672/8080 và ft176private5432 đềuPASS. Không dùnghostTCP thayPodnetwork/auth.
- refresh lầnđầu exit1: go-template newline escaping gây unterminatedquotedstring, không clustermutation/secretvalueoutput. Lần2 thêm diagnostic xác định đúng lỗi; sửa template rawstring duy nhất. Lần3 exit0: clusterUID/3NodeUID/v1.37.2+k3s1/10workloads/HPAunchanged; chỉ lấy SecretKEYNAMES qua go-template, không values. Artifacts ssh-trust.json/host-preflight.json/prejoin-bindings.json.

### Checkpoint installer cũ — đã được xử lý ở mục8

Lệnh background đề nghị tại checkpoint cũ (chưa thực thi khi đó):

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/join-workers.py
```

Auto classifier từ chối trước chạy vì script sẽ thực thi installer từhttps://get.k3s.io trên4worker. **BLOCKED_K3S_INSTALLER_APPROVAL**: chưa acquirelock/ghi config/token transfer/install/startagent/join; cụm hiện tại không đổi. Script đã chuẩn bị shareddeploymentlock/root0600tokenpipe/pinnedv1.37.2+k3s1/agentonly/applicationlabel/validationtaint, không phải bằng chứng các bước đã chạy. Cần duyệt installerchínhthức trênft12/ft243/ft7/ft126, không thửtoolkhác đểvượtdenial. BốnEC2 đãrunning vàtínhphí; không tựstop/terminate. Chưa kiểmPodoverlay/DNS/auth/fullimages/diskpostpull/admission.

## 8. Join4agent cách ly — 16:15–16:19UTC

User “Duyệt và cài K3s” đã cho phép officialinstaller trênnhóm8worker. Đíchfirstbatchft12/ft243/ft7/ft126; nativeSSHpinned, sharedlockthực /opt/flash-ticket-app/state/k8s/deploy.lock. Lệnh thực chạy hai lần, lần2 là resume sau sửa logger:

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/join-workers.py
```

- Taskbwf48em36 exit1: lockacquired/clusteridentityPASS, ft12 configroot0600/tokenremoteOSpipe/officialinstallerpinnedv1.37.2+k3s1/agentactive/NodeReadytainted; savedjoin-ft12.json rồi loggerTypeErrorduplicateargumentname. Finallyreleasedlock. Khôngcài3máycònlại ở lần1.
- LocalisolatedASTlogger test tái hiệnTypeError exit1; sửaformalparam thành event_name, regressionexit0. ResumehelperchỉreusecompletednodekhisavedUID/IP/config/server/tokenpath/root0600/agentactive/Ready/pool/taintđúng; khôngcàilại/tokenoverwriteft12.
- Taskbf9qml6xo exit0 lúc16:19:36UTC: lockacquired, ft12verifiednoreinstall; ft243/ft7/ft126 cài/join tuần tự. Cả4Ready/noMemoryDiskPIDPressure/versionv1.37.2+k3s1/privateIP10.90.1.11–14/poolapplication/noCPetcdroles. Taintflash-ticket.io/worker-validation=pending:NoSchedule cònnguyên. Lockreleased.
- NodeUIDs: ft12=18d70af3-c7d2-46d3-b735-e16c2d379aca;ft243=0ca9788d-9edd-49d9-92ec-5b743e2b6a06;ft7=f4138e63-feb6-40a1-b0d5-dd47daa01fc8;ft126=3e23d0c5-45f1-4cf2-9976-2ea6e954c151. PodCIDRs10.42.1/5/6/7.0/24 tươngứng.
- Evidenceworkspace join-results.json/pernodejoin-*.json; rootfreeatinstall~17.05–17.08GB, chưapostfullimage. ChưaPodoverlay/DNS/ClusterIP/auth/fullimage/diskpostpull/admission. Khônggỡtaint/chuyểnapp/restartscaleexistingworkload. Main-2CreateVpc10.100/16vẫnbịchặnchờspecificapproval; backgroundnotificationkhônglàapproval.
