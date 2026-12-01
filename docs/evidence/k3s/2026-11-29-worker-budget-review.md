# Review ngân sách EC2 và duy trì cụm đến hết tháng12/2026 — checkpoint

- Ngày kiểm: 2026-11-29 UTC.
- User chốt: xóa hai instance hiện tại, rồi brainstorming số lượng/cấu hình mới có lợi nhất cho cụm và test tải, duy trì hết31/12/2026.
- Chưa có spec/plan mới được duyệt; không tạo máy/VPC/peering hoặc đổi cấu hình cụm trong checkpoint này.

## 1. Hai EC2 cũ đã terminate, có xác minh cuối

Phạm vi user giao riêng: `i-0880f012043636493` (16.179.190.162,ree) và `i-0f11a1d045c260cf1` (3.104.77.5,csd), account598597900865,Sydney.

Trước xóa:
- AWS DescribeInstances/Volumes xác minh account,ID,public/privateIP,VPC,keypair,đúng một rootEBS mỗi máy.
- Root volume47GiB vol-0a9ab2671fac2e5f0 và25GiB vol-0f8d0b21f8a466867 đều DeleteOnTermination=true. Không EIP.
- SSH pin/publickey-only kiểm lại user/hostname, không có K3s data/config/token; k3s,k3s-agent,docker,containerd inactive cả hai. Root used~2.1GiB. Đây không phải chứng minh toàn bộ filesystem không có dữ liệu cá nhân; user đã giao xóa instance.
- DescribeInstanceAttribute disableApiTermination=false; không tự gỡ protection.

Mutation duy nhất qua MCP profilefriend-workers:

```text
STS.GetCallerIdentity guard598597900865
EC2.DescribeInstances InstanceIds=[i-0880f012043636493,i-0f11a1d045c260cf1]
EC2.DescribeInstanceAttribute Attribute=disableApiTermination (mỗi target)
EC2.TerminateInstances InstanceIds=[i-0880f012043636493,i-0f11a1d045c260cf1]
```

API audit TerminateInstances success, cả hai chuyển running→shutting-down. Không retry mutation.

Xác minh độc lập lúc2026-11-29T09:17:59Z: DescribeInstances trả cả hai **terminated**; DescribeVolumes toàn region trả0volume, cả hai rootvolume không còn; DescribeAddresses trả0EIP. Keypairs/VPC/subnet/SG không thay đổi. Không snapshot được tạo, không terminate tài nguyên account khác.

Lệnh local thực gọi AWS MCP, không AWS CLI qua Bash:

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-ft162-ft5-worker-join/aws-profile-mcp.py friend-workers D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-ft162-ft5-worker-join/terminate-approved-instances-request.json D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-ft162-ft5-worker-join/runs/20261129T050319Z/terminate-approved-instances-result.json
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-ft162-ft5-worker-join/aws-profile-mcp.py friend-workers D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-ft162-ft5-worker-join/postterminate-request.json D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-ft162-ft5-worker-join/runs/20261129T050319Z/postterminate-result.json
```

Các script/request là audit local đã rà trước chạy; không chứa credential. Login dùng localprofile, không sửa MCP chung.

## 2. Budget/credit thực đọc từ API

Đã lấy ngàyUTC bằng tool trước gọi FreeTier/CostExplorer; không giả định tháng/năm từ training data.

| Account | Vai trò | Plan/status | Credit remaining | Account plan expiration |
|---|---|---|---|---|
| 598597900865 | account worker mới | FREE/ACTIVE |166.17755USD |2027-05-06T17:35:57Z |
| 549475121483 | ft84 | FREE/ACTIVE |84.44053USD |2027-03-18T12:20:42Z |
| 014299850355 | ft176/ft0 | chưa có access mới | CHƯA KIỂM | CHƯA KIỂM |

Snapshot~09:13UTC. API GetAccountPlanState không trả chi tiết từng credit grant/eligible-service/expiry; expiration trong bảng là hạn account plan, không diễn giải là mọi grant có cùng expiry. Không gộp credit giữa account hoặc cho rằng chúng tự thanh toán hộ nhau.

CostExplorer GetCostAndUsage tháng11/2026,DAILY,SERVICE+RECORD_TYPE trả estimated0 và không groups cho account mới; không kết luận chi phí thực bằng0. Billing có thể chưa cập nhật. Dành margin cho delayed usage,transfer và CPU surplus.

Account mới quota Standard OnDemand16vCPU. Chỉ là quota capacity, không phải ngân sách hoặc instance availability guarantee.

Account ft84 AWS inventory hiện chỉ một EC2running c7i-flex.large/private172.31.41.236,root30GiB gp3. Không SSHft84 ở checkpoint này; gate user riêng vẫn pending. Không đổi node/DB/control-plane.

## 3. Eligibility và giá Sydney hiện hành

DescribeInstanceTypes/filterfree-tier-eligible xác nhận tạiAPI: t3.micro,t3.small,t4g.micro,t4g.small,t8i.micro,t8i.small,t9g.micro,t9g.small,c7i-flex.large,m7i-flex.large có markertrue. T3.medium/T3.large/T3a.medium/T3a.large/M6a/C6a/T4g.medium/large markerfalse. Không chọn chúng cho FREE account dựa vào giá rẻ rồi tự nâng Paid Plan. Cần đối chiếu restriction/offer/availability lúc chốt, marker không chứng minh còn capacity trong từngAZ.

AWS Pricing.GetProducts Linux/shared/OnDemand/ap-southeast-2:

| Type | RAM | USD/hour |
|---|---|---|
|t3.micro|1GiB|.0132|
|t3.small|2GiB|.0264|
|t4g.small|2GiB ARM64|.0212|
|t8i.small|2GiB|.03168|
|m7i-flex.large|8GiB|.1197|
|c7i-flex.large|4GiB|.11072|

PublicIPv4.005/address-hour,gp3.096/GB-month từ pricing đã kiểm cùng ngày. Không mặc định ARM tương thích image hiện có. T instance CPU standard hếtcredit sẽ throttle; unlimited có thể phát sinh surplus. Flex không có CPU-credit billing kiểuT nhưng không đồng nghĩa guarantee100%CPU sustained: AWS mô tả M7i-flex baseline40%, scale full95%thời gian; không coi loadtest như fixed dedicatedCPU.

Nguồn chính thức:
- https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-free-tier-usage.html
- https://aws.amazon.com/blogs/aws/new-seventh-generation-general-purpose-amazon-ec2-instances-m7i-flex-and-m7i/

## 4. Sàng lọc chi phí — chưa chọn kiến trúc

Tính bằng PythonDecimal qua tool,không tính nhẩm. Window2026-11-29T09:18:48Z→2027-01-01T00:00:00Z =782.69hours. Chọn deadlineUTC rõ ràng để dự toán; nếu user dùng timezone khác sẽ chỉnh. Storage prorate xấp xỉmonthly/730h. Không traffic,tax,CPU surplus,phítestgenerator ngoài các máy đã liệt kê hoặc billing chưa lên; credit không đảm bảo bất biến.

| Account mới, chạy liên tục | Root gp3 giả định | Cost đến deadline | Credit còn trước phí biến đổi |
|---|---|---|---|
|1m7i-flex.large|40GiB|101.72USD|64.46USD|
|1m7i-flex.large+1t3.small|60GiB|128.35USD|37.82USD|
|2m7i-flex.large|80GiB|203.44USD|-37.26USD|
|3t3.small|90GiB|82.99USD|83.18USD|

Đây chỉ là bảng feasibility ngân sách, không là khuyến nghị chọnmáy: RAM phân mảnh,K3soverhead,CPUcredit,request/limit thực và lịchtest còn cần xem. Có thể có phương án thêmworker/generator chỉ bật khi test để tốt hơn mọi tổ hợp24/7.

Riêng ft84 giữc7i-flex.large+1IPv4+30GiBgp3 đếndeadline: **~93.66USD**, so credit84.44053USD → thiếu~9.22USD trước phíbiếnđổi. Không tự resize/migrateft84/upgradePaidPlan để bù; đây là risk cần xử lý trong thiết kế tổng thể. Không tuyên bố cụm sống đếncuối12 chỉ vì account worker đủcredit.

## 5. Chưa rõ, bước khám phá tiếp

- Cần user xác nhận SSH chỉ đọc đúngft84 để lấy metrics/capacity/workload placement hiện hành; không dùng AWSmetadata access hoặc peer để vượt SSHdenial.
- Lịch/thời lượng/mục tiêu testtải và nguồn phát tải chưa chốt; không chạy traffic test hoặc tạo generator từ requestbrainstorming.
- Credit/burn accountft176/ft0 chưa freshverify do chưa cóaccess. Không suy việc haiworker đangReady là budgetđủ.
- Chưa có phương án/spec mới được duyệt; machineVPC/IP/alias trong planjoin cũ đã obsolete sau termination. Không launch từ plan cũ.
- User có chấp nhận tiềnngoàicredit hay không chưa chốt; mặc định đánh giá tránh vượtcredit, không mua commitment hoặc đổiplan.

## 6. Quyết định mới sau checkpoint ban đầu

User đã rút mốc sử dụng xuống khoảng10/12 và chọn4instance, CPU/RAM ưu tiên, disk tối thiểu; làm rõ chỉ không tạo AWS phụ trợ không cần, không bỏ ứng dụng trong cụm. Thiết kế mới: [4worker tiết kiệm](../../superpowers/specs/2026-11-29-k3s-four-workers-budget-design.md), đang PROPOSED/chờ duyệt toàn văn, chưa launch.

Cấu hình trình duyệt:4m7i-flex.large, mỗi máy2vCPU/8GiB/20GiB gp3. DescribeImages public AMI ami-02a81e6fef210ed9e xác nhận Canonical099720109477/Ubuntu26.04amd64/available/FreeTierEligible/rootminimum8GiB;8GiB chỉ là launch minimum, không khẳng định đủ K3s.

Decimal tính lại29/11 09:29:04UTC→11/12 00:00UTC (hết10/12UTC),278.52h: compute133.35USD,4IPv45.57USD,80GiBgp3~2.93USD, tổng141.85USD, còn24.32USD từ snapshot166.17755USD trước tax/traffic/usagechưalên.16GiB/máy~141.27USD (chỉ giảm.58USD),25GiB/máy~142.59USD. Root20GiB và gatefree4GiB sau bộimage là đề xuất vận hành, chưa runtimeprove.

Sau phần xin đọc84, đã có đúng một read-only SSHft84 trong lượt user nói “ok cần check84 cứ...” trước khi user interrupt “ko cần check84”. UIDkhớp; topnodes ft0~1977Mi/ft176~2186Mi/ft84~1898Mi, rootft845.1GiBfree. Không mutation. User đã yêu cầu không kiểmft84 thêm cho reviewnày; không tiếp tục SSHreview. Số liệu một lần không là cam kết chịu tải.

Không AWS resource mới hoặc app thay đổi. Tối giản AWS trong spec không disable dịch vụ security có sẵn, không xóa microservice và không bỏ SG/route/VPC cần thiết. Account014299850355 vẫn cần quyền/chủ account hỗ trợ cho peering trực tiếp.
