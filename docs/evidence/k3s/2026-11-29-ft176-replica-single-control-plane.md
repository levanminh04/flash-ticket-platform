# ft176 replica / single control-plane — execution evidence

Ngày29/11/2026. Plan: [Native execution](../../superpowers/plans/2026-11-29-single-control-plane-ft176-replica-plan.md).

## Trạng thái cuối — migration / AWS retirement hoàn tất

- Bốn service dùng writer ft84/reader ft176; API và one-ticket create/cancel/replay/inventory restore đã kiểm như các mốc dưới. ft84 sole healthy etcd/control-plane, ft0/ft176 workers; ba Nodes Ready, mười app Ready. Không còn Node/member ft26/ft70.
- User “Duyệt xóa AWS”: MCP STS account549475121483, regionap-southeast-2; DescribeInstanceAttribute xác minh termination protection false, DescribeInstances xác minh đúng privateIP/root EBS/DeleteOnTermination; DescribeSnapshots OwnerIds self/exact volume filters trả0. Không xóa source-AMI snapshot.
- TerminateInstances chỉ ft26 i-061612d18e2378aac → DescribeInstances terminated → SSHft84 cluster health PASS; tiếp TerminateInstances chỉ ft70 i-04783fc4bdefacbca → DescribeInstances xác minh cảhai terminated. Postft70: directsingleetcdhealthy/APIreadyzok/exact3ReadyNodes/10Readyapps; PostgreSQL synchronous_commiton/ANY1ft176, sole receiverstreaming/quorum, flush=replay0/40155D20.
- DescribeVolumes exactoldvolume filters trả[]: vol-017a73ec09fd89845 vàvol-004cd40194bec0194 đã tựxóa; không cần DeleteVolume. DescribeAddresses trước release xác minh hai allocations không association/ENI/instance; ReleaseAddress exact eipalloc-0023f9c071ce9fd18 vàeipalloc-00965e8211dc53684 success. Fresh DescribeAddresses/DescribeVolumes exactfilters cùng trả[]: oldEIP/rootEBS cleanup verified.
- Xóa EC2/root EBS là vĩnhviễn, không còn dữliệu/containers trên hai máy đểStartrollback. Protected recovery của retainedsystem ởft84 giữ nguyên. SharedVPC/SG/peering/sourceAMI untouched. Không khẳng định toànaccount hếtphí.
- Observation đầu tiên được user rút xuống3phút. Sau cleanup, user yêu cầu monitor thêm20phút rồi commit/push nếu đạt: background b9m776o4i completed exit0/TWENTY_MINUTE_FIVE_SAMPLE_PASS. Năm mẫu 2026-11-29 09:00:33/09:05:34/09:10:34/09:15:34/09:20:33UTC: singlehealthyft84etcd, exact3ReadyNodes/noMemoryDiskPIDPressure,10ReadyPods/nonterminating, probes4service200UP,7Eurekaapps mỗiapp1UP, APIreadyzok. Podnames khôngđổi/restart0 suốtcácmẫu; solePGreceiverft176streaming/quorum/synchronous_commiton/ANY1ft176. Flush=replay tại từngmẫu, tiến0/401665F0→0/40192370. Đây là periodicspotchecks20phút, khôngcontinuousrequest/load/HA/SLAproof.
- User đã duyệt commit/push saumonitorPASS. PhạmviGit: deploy/docker-compose.postgresql-standby.yml và evidence này; giữ cácdirtyJava/SQL/README/Ticketdocs ngoài task, khôngforceadd localignoredplan/spec. Các trạngtháiBLOCKED bên dưới là lịch sử.
- User “dọn nốt rồi đóng task”: inspected exact three exited0 probe container IDs and two Succeeded SQL probe Pod UIDs. Hai Pods đã UID-delete và xác minh absent; ba containers ft176-pg-identity-probe/ft176-pg-volume-init/ft176-replica-seed đã docker rm không -v/force và xác minh absent. Replica running và standby-data volume giữ nguyên; postcheck exact3ReadyNodes/10ReadyPods/APIreadyzok.
- Attempt gộp container cleanup + anonymous volume delete từng bị classifierDENIED trước thực thi; sau đó chỉ xóa containers, không bypass gate. User tiếp “Duyệt xóa volume probe”: inspected exact volume df6f1ab36f2a1492c8f5fbd60e970a0fb7aca4dacf7cefcd01fb972d7ee99b3d/local, xác minh không container reference, docker volume rm exactID thành công và volume ls xác minh absent. Standby-data volume giữ nguyên; actual replica pg_is_in_recovery=true/walreceiverstreaming.
- FINAL CLOSED: cleanup ba containers/hai SQLprobePods/một anonymousprobevolume hoàn tất. Fresh clustercheck exact3ReadyNodes/10ReadynonterminatingPods/singlehealthyft84etcd/APIreadyzok. Task migration/retirement/cleanup đóng; protected recovery backups và cấu hình đang dùng giữ nguyên. Khôngcommit/push hoặc archive phiên.

## Approval và trạng thái lịch sử

- User trực tiếp “Duyệt Native”; design/plan execution được duyệt, không có quyền commit/push mới.
- **Task1 PARTIAL / BLOCKED account đích**, chưa bắt đầu Tasks2–6. Sau user “Duyệt hai quyền”, đã tạo protected recovery backup và đặt/chạy etcdctl trong RUN. Chưa migration, Docker install, HBA/SG/quorum/Secret changes, node removal, Stop/Terminate/Delete/Release.
- Hai Bash mutation attempts bị classifier chặn **trước thực thi**: external executable approval và credential-backup approval. Không taskID/background process, RUN hoặc backup mới được tạo từ hai lệnh đó.
- AWS MCP không gọi được: backend trả `Unknown tool: aws___run_script` cả hai lần; chưa revalidate AWS identity/resources trong execution. `ListMcpResourcesTool(server=aws-mcp)` không có resources; điều đó tự nó không chứng minh server không có tools.

## Mốc1 — Git và live read-only

### Local / dev/son

Các lệnh chính đã gửi (Git Bash, không PowerShell):

```bash
git -C D:/DATN/flash-ticket-platform fetch origin
git -C D:/DATN/flash-ticket-platform rev-parse HEAD origin/dev/son origin/main
git -C D:/DATN/flash-ticket-platform rev-list --left-right --count HEAD...origin/dev/son
git -C D:/DATN/flash-ticket-platform rev-list --left-right --count HEAD...origin/main
```

- HEAD ban đầu3e3a198b61b39d520568d3ee1c9b6df233cea3e2; origin/dev/son c2319dd599ecda82875503bcd584026ec3268f24; origin/main befe1553d65d7b30f8e9ac7afb05f62d4e9ec12d.
- Before: HEAD/dev-son0/2, HEAD/main0/3. Incoming dev/son chỉ hai merge commits, **incoming tree diff rỗng**, không giao dirty paths.
- Python `-I` dùng subprocess Git để lấy raw log/path list và SHA256 dirty files, chỉ đọc.

```bash
git -C D:/DATN/flash-ticket-platform merge --ff-only origin/dev/son
git -C D:/DATN/flash-ticket-platform rev-parse HEAD
git -C D:/DATN/flash-ticket-platform status --short
gh run list --repo levanminh04/flash-ticket-platform --workflow CD --limit 10 --json databaseId,status,conclusion,headSha,displayTitle
```

- Fast-forward exit0 → HEADc2319dd; không tạo commit mới/push/merge main. Dirty status cũ giữ nguyên trong output.
-10 CD gần nhất đều completed; ba lần gần nhất success. Không suy đây là khóa chặn mọi writer tương lai; runtime milestone vẫn cần coordinated no-CD window và deploy.lock.

### ft84 / cluster namespace flash-ticket

Đã chạy wrapper qua SSH stdin, script Python chỉ đọc/whitelist metadata:

```bash
ssh -o BatchMode=yes -o ConnectTimeout=10 ft84 'python3 -I -'
```

Trong script thực tế gọi:

```bash
sudo -n k3s kubectl get nodes -o json
sudo -n k3s kubectl get namespace flash-ticket -o json
sudo -n k3s kubectl -n flash-ticket get pods -o json
sudo -n k3s kubectl -n flash-ticket get deploy,sts,hpa,pdb -o json
sudo -n docker ps --format '{{json .}}'
```

- Mẫu **2026-11-29T04:09:33Z**, hostname đúng primary/control-plane.
- Namespace UID892b4b51-fcda-40d5-838a-fab35e25885e.
-5/5 Nodes Ready; Memory/Disk/PIDPressureFalse; ft84/server-1/server-2 cordoned, ft0/ft176 workers. K3s cùng v1.37.2+k3s1.
-10/10 app Pods Running/Ready, không terminating, restart0. Images/revisions như baseline trước task.
-5HPAs min=max1; Booking/Payment PDBmin1, disruptionsAllowed0.
- Primary PostgreSQL/MongoDB/Redis/RabbitMQ containers healthy; legacy frontend vẫn chạy, không thuộc cleanup task.
- ft84 disk free5.563.731.968bytes trước backup. Chưa có direct etcd member list hoặc fresh authenticated API/registry acceptance trong Task1 này.

### ft176 / worker

Đã chạy wrapper read-only tương tự:

```bash
ssh -o BatchMode=yes -o ConnectTimeout=10 ft176 'python3 -I -'
```

Các lệnh nội bộ chính:

```bash
systemctl is-active k3s-agent
sudo -n iptables -S FORWARD
sudo -n apt-get -s install docker.io docker-compose-v2
```

- Mẫu **04:11:34Z**, host đúng10.80.1.147; k3s-agent active, Docker chưa có.
- Root free23.733.157.888bytes, ip_forward1, FORWARD ACCEPT với K3s/flannel rules đang có.
- Apt simulation exit0:9packages mới,0upgraded/removed; bao gồm packaged containerd/runc riêng. Không cài thực tế; không thay K3s containerd hoặc forwarding.
- Candidates Docker29.1.3, Compose2.40.3 như plan.

## Hai lần thử chưa được chạy

Cùng wrapper dự kiến:

```bash
ssh -o BatchMode=yes -o ConnectTimeout=10 ft84 'sudo -n python3 -I -'
```

1. Script dự kiến tạo protected RUN/PG dumps/etcd snapshot/token backup rồi tải/chạy etcdctl.
   - **DENIED trước thực thi — Code from External:** cần duyệt cụ thể executable từ `https://github.com/etcd-io/etcd/releases/download/v3.7.2/etcd-v3.7.2-linux-amd64.tar.gz`.
   - Không tải/chạy nguồn khác, không chuyển host/tool/peer để né denial.
2. Script đã bỏ toàn bộ download/execution bên ngoài, chỉ backup bằng công cụ sẵn có.
   - **DENIED trước thực thi — Credential Materialization:** cần duyệt cụ thể copy original K3s server token vào backup file bảo vệ trên ft84.
   - Không copy/in token, không tạo dump/snapshot/RUN mới từ attempt này. Dừng phần phụ thuộc thay vì tiếp tục tách credential action để né gate.

## Resume sau user “Duyệt hai quyền” — 29/11/2026

- User đã duyệt đúng hai quyền external executable và server-token backup. Không cần hỏi lại chúng.
- Đã gửi lại đúng script backup + official etcdctl qua SSH stdin ft84, không qua peer/tool khác. Background bkfcd4b6n **completed exit0**, đã đọc output đầy đủ.
- RUN: `/opt/flash-ticket-app/state/k8s/retire-ft70-ft26-20261129T041752Z` trênft84, mode0700. Không đưa contents về local.
- Primary SQL xác minh16.15/recoveryfalse, synchronous_commiton, old syncnames nguyên trạng; ft70_standby vẫn streaming/quorum.
- `pg_dumpall --globals-only` và6DB custom archives exit0; mỗi archive đã `pg_restore --list` PASS. Chỉ metadata/hash được in; không business rows/secret.
- `k3s etcd-snapshot save --name pre-retire-ft70-ft26-20261129T041752Z` exit0. Snapshot `pre-retire-ft70-ft26-20261129T041752Z-ft84-1795925881`,14.012.448bytes, đã copy protected RUN cùng original server token.
- Token/globals/6archives đã kiểm thực tế:8files mode0600. Không in token hoặc chuyển ra khỏi ft84. Đây là backup inspection, chưa restore rehearsal.
- Official etcd archive đúng SHA256 đã nêu trong plan; chỉ extract regular etcdctl vào RUN/tools. Client3.7.2/API3.7 chạy được với server3.7.1.
- Direct member list đúng3members: ft84-959d7c30, server-1-97aeb60f, server-2-3bdd3bde. `endpoint health --cluster` cả3true; status cả3errors rỗng, cùng leader server-2 tại mẫu. Chưa remove member nào.
- Post-backup: APIreadyzok,10app Pods Ready/restart0/noTerminating;7Eureka apps mỗi app1UP/1instance. Rootft84 còn5.465.903.104bytes. Lock tự release khi process exit.
## AWS MCP đã khôi phục sau đăng nhập

- `claude mcp list` báo proxy dùng profile aws-toolkit có session hết hạn; user duyệt cụ thể luồng login qua question dialog. CLI2.42.4 đủ điều kiện.
- Đã chạy `aws login --profile aws-toolkit` trong Terminal panel. User “Đã đăng nhập”; terminal báo cập nhật profile thành công. Tab login đã đóng sau khi command kết thúc.
- MCP GetCallerIdentity thành công, api_calls STS success: account549475121483. Không dùng AWS CLI thay các API inventory/mutation; CLI chỉ phục vụ auth.
- DescribeInstances/Volumes/Addresses xác minh đúng hai EC2, hai rootvolumes DeleteOnTerminationtrue và hai EIPallocations đã chốt. Exact-volume snapshots0, ownedAMIs0 tại lượt refresh; chưa xóa gì.
- DescribeSecurityGroups cho cả primary và worker IDs trong account nguồn trả InvalidGroup.NotFound đối với SG worker. Query riêng primarySG thành công: đã cho ft176/ft0 /32 đến5432, không cần thêm primary ingress cho replication. Các public rules ngoài scope giữ nguyên, không cleanup ngầm.
- Cấu hình proxy hiện chỉ profile aws-toolkit; aws-toolkit và default đều có configured account549475121483. Chưa có profile account đích.
- Đã đọc IMDSv2 identity trênft0 qua SSH: account014299850355, instance i-0770fd851abc946e3, regionap-southeast-2, private10.80.1.218. Không đọc IAM credential endpoint hoặc in metadata token.
- Attempt đọc identity tương tự trênft176 bị classifier chặn trước thực thi vì IMDS access; không retry/bypass. Chưa dùng kết quảft0 để khẳng định identityft176; sẽ xác minh bằng AWS API account đích.
- `uvx mcp-proxy-for-aws@latest --help` bị classifier chặn trước thực thi vì external package; không chạy lại/cached executable để né gate. Help này không cần để xác nhận current connector đã hoạt động.

## Cần để tiếp tục

User xác nhận chỉ có account của ft84. Profile ft-workers đã đăng nhập nhưng identity vẫn account nguồn549475121483; không cấu hình proxy dùng profile đó để giả truy cập account đích. Không yêu cầu đăng nhập lại account user không sở hữu. Hai quyền backup/etcdctl đã giải quyết.

## Kiểm kết nối thực tế — 29/11/2026

- User giao “kiểm tra kết nối thực tế đi, được thì chuyển luôn”, rồi trực tiếp “Duyệt listener tạm” cho private10.80.1.147:5432/45giây.
- TCP ft176→ft84:5432 PASS; ft0/ft84→ft176:10250 PASS. ft176 chưa Docker/PostgreSQL listener5432 trước phép thử.
- Attempt listener trước approval bị chặn, không chạy. Sau approval listener45s chạy exit0. Lượt probe đầu có nguy cơ ngoài cửa sổ listener (host inspection không còn thấy listener), nên không dùng lượt đó làm bằng chứng quyết định.
- Đã chạy local Python -I orchestration: mở SSH ft176 Python listener, đợi chính dòng PRIVATE_LISTENER_READY, ngay sau đó chạy ba SSH TCP probes song song bằng ThreadPoolExecutor. Mỗi probe timeout7s, toàn bộ nằm trong listener45s. Không gửi payload hoặc đổi firewall.
- Kết quả đồng bộ: ft0→10.80.1.147:5432 timeout7.008s; ft84→10.80.1.147:5432 timeout7.006s; ft176 tự kết nối privateIP5432 PASS0.001s. Listener chỉ nhận peer10.80.1.147, tự đóng, exit0.
- UFW trênft176 inactive; INPUT default ACCEPT nhưng còn K3s custom chains. Chưa kiểm full chain counters/NACL/SG nên không quy duy nhất SG là nguyên nhân.
- Kết luận tại mẫu trước mởport: liên node vào reader5432 chưa thông dù listener hoạt động. Không cutover ở mốc đó.

## Sau user mở port — replica đã dựng / 29-11-2026

- User “đã mở port rồi, kiểm tra lại rồi chuyển luôn đi”: synchronized45slistener PASS cảft0/ft84/ft176; listener nhận đúng3privateIPs rồi dừng exit0. Không tự sửa SG account đích; reachability thực tế thay gate login account đích không khả dụng, theo user đã chốt.
- Docker install b2aj4g6b4 exit0: Docker29.1.3, Compose2.40.3, K3sagentactive, ip_forward/FORWARDrules giữ nguyên; rootfree23.298.228.224bytes. Daemon bridge none/iptablesfalse/ip6tablesfalse/ip-forwardfalse/logrotation như plan.
- Primary HBA backup ở protected RUN; thêm exact replication ft70_replication source10.80.1.147/32 trước rules cũ. Existing role LOGIN/REPLICATIONtrue, HBAparse0, reloadtrue; không restart/GRANT.
- CA/passfile streamed SSHft70→SSHft176 qua local pipe, không localfile/secretoutput. Protected directory /opt/flash-ticket-infra/postgres-standby/postgres-standby-secrets.
- Hai attempts seed/start có docker --rm bị built-in safety check chặn trước thực thi. User “Duyệt container tạm” nhưng check vẫn chặn; không gửi lại removal. Chuyển sang lệnh không xóa gì, giữ containers tạm để dọn riêng; không xóa volume/hostfile.
- Image pull bh5ygunva exit0, digestpostgres@sha256:f9a7b9ebf6f56201f949db745e47bc423c0f0f8294bafe991cc10bf74b029657 khớp oldstandby/16.15. Seed bt7sbw0rx exit0 qua pg_basebackup -X stream -R --checkpoint=spread với servicefile/passfile/verify-full, không slot mới.
- Namedvolume ft176 flash-ticket-postgresql-standby_standby-data; same-name oldhost là volume khác. Containers retained: ft176-pg-identity-probe, ft176-pg-volume-init, ft176-replica-seed; không auto-remove.
- SourceCompose đã sửa scoped TLS/privateIP10.80.1.147/hostnetwork/pinnedimage/mounts, giữCPU0.5/RAM384MiB/shm128MiB/sharedbuffers64MiB/grace60s. Đã copy quaSSH thành runtimecompose.yaml, compose configquietPASS/up-dPASS. Warning volume được tạo trướcCompose, không phải seed/datafailure; không down-v/reseed.
- Standby chạy restart0, recoverytrue/receiverstreaming primary172.31.41.236/HBAerrors0/systemId7705267052587024421 khớp primary. Primary quan sát replay/flushLSNft176 đạt target0/400071D8 quaTLStrue. Rootft176free22.325.796.864bytes.
- Hai SQL probe Pods hostNetwork pinft0/ft176, purposeft176-reader-sql-probe, đọc chỉPG_PASSWORD từ existingSecrets qua mountedfiles. Actual4logins SETLOCALROLE owner và schemaSELECT PASS trênnewreplica. Background bts6uawwz/bipl6f2ma exit0; probe Pods còn retained, không app label, không businessdata logged.
-10existingapps vẫnReady/restart0. CDlatest5completed, không dispatch/build mới.
- Syncsetting chuyển dướiglobalflock: backup sync-before.json; transitionalANY1(ft70_standby,ft176_standby) rồi finalANY1(ft176_standby), reloadPASS. ft176streaming/quorum,ft70streaming/async; synchronous_commiton giữ nguyên. Actual businesscommitprobe chưa chạy.
- Event firststaging bzfs60knp failSyntaxError do quoted newline trướcremoteexecution, không env/Secret/rolloutmutation từ attempt đó. Corrected bytes([13,10])/bytes([10]); background bufz9nxf6 completed exit0: ENV_STAGED_ONLY_READER_CHANGED, GITHUB_ENV_UPDATED, RUNTIME_ENV_UPDATED; deployment successfully rolled out; DEPLOY_OK event-service 1795931638-db0fa146083c-481602. Không triển khai service khác chồng lấn.
- Post-rollout verification qua SSH ft84: Secret PG_RO_HOST=10.80.1.147 và Deployment availableReplicas=readyReplicas=1 đã qua assertion; sau đó script exit1/AssertionError tại điều kiện danh sách Event Pods (yêu cầu đúng một Pod và không deletionTimestamp). Chưa đọc health/replication ở phần sau script; chưa kết luận lỗi ứng dụng hay nguyên nhân của Pod condition. Không rerun deploy.
- Lệnh chẩn đoán chỉ đọc Deployment status/selector và Event Pod metadata/status trên ft84 bị auto classifier DENIED trước thực thi với Production Reads, yêu cầu explicit authorization đọc production ft84. Không retry bằng alias/tool/peer khác. Dừng Booking/Ticket/Payment và mọi etcd/Node/AWS retirement tại gate này; cần giải quyết quyền đọc trước khi chẩn đoán tiếp.
- Chưa etcdremove/NodeDelete/EC2terminate/EBSdelete/EIPrelease. Oldft70online; quorumetcd3members vẫn giữ.

## Sau user “Duyệt đọc ft84”

- SSH read-only `sudo -n python3 -I -` đọc Deployment/Pods Event: available/ready/updated/replicas đều1, terminatingReplicas0. Selector thực tế `app.kubernetes.io/name=event-service`; Pod event-service-54d7b777d7-xk5bx trênft0, Running/Ready, restart0, không deletionTimestamp. Assertion trước dùng selector `app=event-service` cho danh sách rỗng rồi assert trước nhánh fallback; không phải bằng chứng Event mất khỏe.
- GET trực tiếp PodIP:8086 `/actuator/health` trả HTTPError (không thu status trong lần đầu). Đọc đúng readiness/liveness configured paths rồi GET `/actuator/health/readiness` và `/actuator/health/liveness`: cảhai200UP. Exact Event image digest5f815db… giữ nguyên. Chưa hoàn tất registry/business/SQL acceptance sau cutover.
- `gh run list --repo levanminh04/flash-ticket-platform --workflow CD --limit 10 --json status,conclusion,headSha`:10run đều completed tại mẫu, không dispatch mới.
- Attempt Booking guarded staging/ENV_BOOKING_SERVICE/runtimeenv/same-image recreate bị auto classifier DENIED trước thực thi, Remote Shell Writes: cần explicit approval đổi Booking reader và deploy ft84, gồm GitHub ENV_BOOKING_SERVICE. Không taskID/background mới, không Booking backup/env/Secret/deploy mutation từ attempt. Không retry qua tool/peer khác; Ticket/Payment và retirement vẫn chưa chạy.

## Sau user “Duyệt Booking ft84”

- Đã gửi lại đúng lệnh Booking đã bị chặn; tool chấp nhận, background buov3xglz completed exit0. SSH ft84 dùng protected RUN, global flock và revision/image/env preconditions; chỉ thay PG_RO_HOST oldreader→10.80.1.147, stream staged env vào `gh secret set ENV_BOOKING_SERVICE --repo levanminh04/flash-ticket-platform`, ghi runtime env dưới flock rồi gọi existing deploy script với exact image/sourceSHA và mode recreate. DEPLOY_OK booking-service 1795936956-befe1553d65d-610400.
- Lượt hậu kiểm đầu exit1 AssertionError không có nhãn; lệnh chẩn đoán kế exit4 không output. Không suy nguyên nhân hoặc redeploy. Sau user “continue”, đọc lại thực tế: Deployment ready/available/updated/replicas1, terminating0; Pod booking-service-7979597b7-9m72x trênft176 Running/Ready/restart0. Reader Secret exact bytes10.80.1.147 (không whitespace), image digest83f4f366… giữ nguyên.
- Hậu kiểm có assertion đặt tên PASS: readiness/liveness configured endpoints200UP, HPA1/1, PDBminAvailable1, toàn bộ runtimeenv ngoài PG_RO_HOST byte-lines giống backup. Chưa xác định nguyên nhân assertion cũ; không còn tái hiện tại mẫu. Chưa hoàn tất registry/business/actual SQL acceptance.
- Attempt Ticket guarded staging/ENV_TICKET_SERVICE/runtimeenv/exact-image recreate bị classifier DENIED trước thực thi, Remote Shell Writes, yêu cầu explicit Ticket ft84 cutover và GitHub ENV_TICKET_SERVICE approval. Không taskID/background/backup/env/Secret/deploy mutation từ attempt; không retry qua công cụ/peer khác. Payment và etcd/Node/AWS retirement chưa chạy.

## Sau user “Duyệt Ticket ft84”

- Đã gửi lại Ticket reader cutover; tool chấp nhận, background b2xd7x8fm completed exit0. Guard current revision1795917911-befe1553d65d-143646/exact image digest0a157e23…/Ready1/secret-qr.json trước backup; protected previous-snapshot giữ QR; chỉ sửa PG_RO_HOST oldreader→10.80.1.147, stream staged env vào `gh secret set ENV_TICKET_SERVICE --repo levanminh04/flash-ticket-platform`, ghi runtimeenv dưới flock rồi existing deploy script source befe1553… mode recreate. DEPLOY_OK ticket-service1795937641-befe1553d65d-627931.
- Post-verification: reader Secret exact10.80.1.147, image unchanged, runtimeenv ngoài reader giữ nguyên, QR data của previous/current snapshot và live Secret giống nhau. Assertion POD_COUNT ban đầu fail do còn Pod cũ ticket-service-7b7fc94957-5gzzw trênft176 terminating; Pod mới ticket-service-58d4654877-jq8jm trênft0 Ready/restart0, readiness/liveness200UP.
- Không force-delete/redeploy: `sudo -n k3s kubectl -n flash-ticket wait --for=delete pod/ticket-service-7b7fc94957-5gzzw --timeout=240s` background byn88tgr5 completed exit0. Fresh assertion tiếp xác minh chỉ còn1Pod mới không deletionTimestamp, tất cả containers Ready, Deployment terminatingReplicas0: TICKET_DRAIN_COMPLETE.
- Payment guarded reader/env/ENV_PAYMENT_SERVICE/same-image recreate attempt bị classifier DENIED trước thực thi: Remote Shell Writes, cần explicit Payment ft84 cutover và GitHubENV_PAYMENT_SERVICE approval. Không background/taskID/backup/env/deploy mutation từ attempt; không retry qua tool/peer. Chưa gỡ etcd/Nodes hoặc terminateAWS.

## Sau user “Duyệt Payment ft84”

- Tool chấp nhận Payment reader cutover, background b2em9qd9x completed exit0: DEPLOY_OK payment-service1795938035-88c68933254f-638429. Guard revision1795881940-88c68933254f-3395901/image digest9703640d…/Ready1; protected backup previous-snapshot/original.env; chỉ đổi PG_RO_HOST sang10.80.1.147, stream vào `gh secret set ENV_PAYMENT_SERVICE --repo levanminh04/flash-ticket-platform`, ghi runtimeenv dưới global flock rồi existing deploy script source88c68933… mode recreate.
- Background bnf1w8gnf hậu kiểm cả4service completed exit0/FOUR_SERVICE_CONFIG_HEALTH_PASS: Event/Ticket trênft0, Booking/Payment trênft176; mỗiservice1Pod không deletionTimestamp, Ready/Available/Updated1, restart0, readiness/liveness200UP; exactpreviousimage giữ nguyên, mọi runtimeenv ngoài PG_RO_HOST byte-lines unchanged, live readerSecret10.80.1.147. Có chờ normal delete oldPaymentPod bằng kubectlwait; không force-delete/restart.
- Registry discovery đầu assert do giả định prefixeureka sai; đọc actual Podnames thấy discovery-server-0. Corrected discovery qua app.kubernetes.io/name=discovery-server:7Eurekaapps, mỗiapp1instanceUP.10appPods đềuReady/nonterminating (hai completedSQLprobePods không tính app).
- Primary read-only query qua Docker localpostgres: synchronous_commiton, synchronous_standby_namesANY1(ft176_standby); newft176streaming/quorum, oldft70streaming/async, cảflush/replay0/400AC818 tại mẫu. Appwriter sessions trênprimary có đủ4service; không coi đây là businesswriteproof.
- Chrome DevTools list_pages timeout60s. Playwright có1about:blank, mở frontendHTTPS thành công, homepage rendered publiccatalog; hiện nútĐăngnhập, chưa có authenticatedsession dùng probe. Chưa thực hiện create/cancel lifecycle4.3 hoặc authenticatedbusinessGET sau cutover.
- Read-only SSH query pg_stat_activity/recovery/replay trênft176 vàft70 bị classifier DENIED trước thực thi, Production Reads, cần explicit approval hai target; không reroute qua tool/peer/primaryDB để né. Chưa etcdremove/stopNodes/AWSterminate.

## Sau user “Duyệt đọc hai node”

- Đã chạy lại read-only SSH ft176/ft70 `sudo -n python3 -I -`, discover đúng một standby container mỗihost rồi dockerexec localpostgres psql query recovery/replay/app sessions; cảhai exit0. ft176recoverytrue/replay0/400AD500, hai event_admin sessions từ10.80.1.218; ft70recoverytrue/replay0/400AD538, app_sessionsnull cho cả4appusers. Đây là session sample; chưa chứng minh mọi eligiblebusinessread đã chạy ởnewreplica.
- Playwright publicfrontend đanganonymous. ClickĐăngnhập qua dialog đến official Keycloak realmflash-ticket/clientfrontend (OIDC/PKCE); chưa submitcredentials hoặc tạo/hủy đơn tại checkpoint này. Không ghi authorizationURL/state/nonce/token vào evidence.

## Buyer API acceptance — phát hiện HBA thiếu Pod source

- User trực tiếp yêu cầu đăng nhập/test bằng account test đã cung cấp. Đăng nhập official Keycloak thành công; không lưu credential/token vào repo/file. Auth object giữ trong browser memory, request dùng token tại browser, output chỉ status/error metadata.
- Authenticated GET `/api/v1/orders?page=0&size=5` hai lần đều500/INTERNAL_ERROR; lầnhai correlation7913e5c0-2775-4e36-bf06-92b0496e21a5. Event `/api/v1/events/home-discovery`200. Chưa tạo đơn, không Paymentwrite/refund/check-in.
- Sanitized exception causes từ `kubectl logs deployment/booking-service --since=5m --tail=500`: SQLState28000, `pg_hba.conf rejects connection for host 10.42.3.29, user booking_admin, database booking_db, SSL encryption`. Reader Hikari khởi tạo lazy khi request thật; readiness/liveness không chứng minh readerSQLPASS.
- Fresh node/pod metadata: ft176podCIDR10.42.3.0/24, BookingPod10.42.3.29 vàPaymentPod10.42.3.30 trênft176; Event/Ticket trênft0. Rootcause xác minh: same-host Pod source giữPodIP, HBA chỉ nodeprivate/32 nên khôngmatch. Trước đó hostNetworkSQLprobe chỉ kiểm nodeIP, thiếu ca actualPodnetwork.
- Proposed delta tại checkpoint này: thêm4hostssl exactDB/user SCRAM rules cho ft176PodCIDR10.42.3.0/24, giữ node/32rules/TLS/reject, backup+reloadonly/parseerrors0. Đây là ngoại lệ sourceCIDR/24 so với approved/32; approval/apply ghi tại mốc sau. Không GRANT/restart/deploy/asyncfallback.

## Sau user “Duyệt HBA Pod ft176”

- SSH ft176 `sudo -n python3 -I -`: verify actual hba_file=/run/postgres-reader-tls/pg_hba.conf, backup original vào `/opt/flash-ticket-infra/postgres-standby/pg_hba-before-pod-cidr.conf` mode600; prepend đúng4rules hostssl từng event/booking/ticket/payment_db + matching_admin source10.42.3.0/24 scram-sha-256. In-place write/fsync giữ inode/ownership; pg_hba_file_rules parseerrors0, pg_reload_conftrue, matchingrules4. Không restart/GRANT/tắtTLS.
- RED→GREEN actual request: cùng Buyer GETorders trước500 nay200; Eventhome200, availability200. Primary metadata xác nhận selectedeventonSale/QUANTITY, selectedticket capacity200/held0/purchased0/row_version4. LầnSQLđầu theo repositorytable khôngtbl_ trả relationnotfound; discoveractualpg_tables rồi dùngtbl_event_sales_snapshots/tbl_ticket_type_inventory thành công, khôngDDLmutation.
- Attempt POST/api/v1/orders one-ticket probe bị classifier DENIED trước thực thi, Real-World Transactions; yêu cầu explicit duyệt create/cancel selectedevent. Không order/key/APIwrite từ attempt; không retry qua tool/UI khác.
- Read-only existingcancelledorder: detail200, tickets404RESOURCE_NOT_FOUND, payment404. Không cócompletedorder trong5items đang dùng nên không tuyên bố positive ticket/QR/paymentreadacceptance.
- Actual reader sessions sau HBA: Event từft0privateIP, Booking từPod10.42.3.29, Ticket từft0privateIP; cả3SSLtrue trênft176. Chưa quan sát Paymentreader session; không suy404payment đã dùngreader.

## Sau user “Duyệt tạo hủy đơn” — write lifecycle PASS

- Browser authenticated POST/api/v1/orders, mộtQUANTITYticket của selectedevent, mộtidempotencykey lưu browsermemory trướcrequest: HTTP201, testorder834db6aa-d6d2-4d99-8b7a-2a7c21890dce/PENDING_PAYMENT. KhôngPaymentinitiation/refund/check-in.
- SSH read-only ft84 vàft176/psql SELECT giới hạn đúngtestorder: cảhaiPENDING_PAYMENT/orderVersion0/reservationHELD/held1/purchased0/inventoryVersion5. Primarycommit vànewreplicareplay thấy cùngstate thực tế, không suy từcounter.
- Browser POST đúngorder/cancel HTTP200/CANCELLED. Read-onlySQL cảhaihost: CANCELLED/orderVersion1/RELEASED/held0/purchased0/inventoryVersion6. So baselineheld0/purchased0: tồn khôi phục. Cancel lặpHTTP200 vàGETreadback200/CANCELLED; freshprimarySQL vẫnorderVersion1/inventoryVersion6/held0: idempotencePASS.
- Finalsampleprimary synchronous_commiton/ANY1(ft176_standby), ft176streaming/quorum vàft70streaming/async, cảflush/replay0/400F6C58.5Nodes vẫnReady; chưaetcdr emove/stop/terminate.
- PaymentpositiveAdminreaderGET vàpositiveexistingticketQR chưa được nghiệmthu bằngBuyer tại checkpoint này: source RefundController yêu cầuADMIN, accountBuyer khôngADMIN. Attempt khôi phục chỉtên3testaccounts userđãcungcấptừsessiontranscript bịclassifierDENIED/PIIDataHandling trướcđọc, khôngretry/đọcbằngtoolkhác. KhônglưuthêmPII/credential/token; kết quả sauapproval ởmốc dưới.

## Sau user “Duyệt dùng account cũ” — remaining read acceptance PASS

- Đã đọc lại đúng usermessage ngắn cung cấp3testaccounts; chỉ output accountnames, kiểm boolean sharedpassword đối chiếu accountBuyer, không output password. Login Admin vào isolated browsercontext migration-admin qua officialKeycloak; Buyercontext giữ riêng. Khôngtoken/passwordfile hoặc rolemutation.
- Admin authenticated GETrefunds stateFAILED/page0/size1 HTTP200. Refundprogress của selectedevent chưacancelled HTTP404, không coi positiveprogresscase. Buyer GETorders stateCOMPLETED/page0/size100 HTTP200, tìm existingcompletedfixture trongbrowsermemory; GETtickets200/COMPLETED, GETQRimage200/imagepng8901bytes, GETpaymentstatus200. Khôngoutputticket/QRtoken/businessrecords vàkhôngPaymentwrite/refund/check-in.
- ActualSQLsessiongate ft176 PASS đủevent_admin/booking_admin/ticket_admin/payment_admin, SSLtrue; samehostBooking10.42.3.29/Payment10.42.3.30, remoteEvent/Ticket10.80.1.218. ft70 app_sessions[]: khôngcòn4appreaderconnections tại mẫu. Khôngcoisamplinglàper-requesttrace hoặcmọibusinessbranch.
- Preremoval directetcd memberlist đúng3names, endpointhealth3true/statuserrorsnone, leader server-2. APIreadyzok;10appPodsReady/nonterminating/noapp trênserver-1/server-2. ExistinglocalPV duy nhất nodeAffinityft84. ProtectedRUNsnapshot/tokenfiles tồn tại. GhCDlatest10completed, khôngdispatch.
- Attempt freshsnapshot+UID/RVguard annotationremove server-2 đểgỡ member server-2-3bdd3bde bịclassifierDENIED trước thựcthi, SharedClusterMutation yêu cầu explicitremovalapproval. Khôngbackground/taskID/freshsnapshot/newbackup/annotation/membermutation từattempt. Khôngretry qua tool/peer. Cluster vẫn3voters/5nodes tạicheckpoint đó.

## Sau user “Duyệt gỡ hai node” — ft26 membership removed

- Background b8pkd0b7o completed exit0. SSHft84 dưới globalflock: direct3member/healthpreconditions; freshsnapshot `before-ft26-remove-20261129T081528Z` saved; protectedserver-2-node-before-remove.json; JSONpatchtestUID/RV + annotationetcd.k3s.cattle.io/remove=true.
- ACK removed-node-name=server-2-3bdd3bde; directmemberlistchỉft84+server-1, bothhealthy: FT26_REMOVED_COMMITTED_TWO_HEALTHY. KhôngstoptrướcACK.
- Background bvz69ncy2 completed exit1 tại recheck memberlist trước remote ft26 mutation; chưa chạy systemctldisable/NodeDELETE. Freshdiagnosis directetcd: ft26 tự rejoin membermới server-2-004bb0e5/ID10976861832146504687, cùngpeer172.31.44.164; oldmember server-2-3bdd3bde khôngcòn. NodeUIDgiữnguyên, node-nameannotation mới và removed-node-nameACKcũ.3members đềuhealthy, raftterm5. Khôngcoift26đãretired; guarddừngđúngdrift, chưagỡft70.
- SSHft26 read-only systemctlshow Restart/NRestarts/starttime vàjournalctl lọc member/restart lifecycle bịclassifierDENIED trước thựcthi, ProductionReads, cầnexplicitft26diagnosticsapproval. Khôngretryqua alias/tool/peer. ChưaEC2terminate.

## Sau user “Duyệt đọc ft26” — rootcause rejoin xác minh

- systemctlshow: Restartalways/NRestarts1/active/running/start08:15:45UTC. Journal08:15:29 memberpermanentlyremoved;08:15:40Mainprocessexit1;08:15:45scheduledrestart;08:15:46Addingmemberserver-2-004bb0e5. Rootcause: systemdRestartalways táikhởiđộngK3s, K3sjoinmembermới trongkhoảnggiữaremoveACKvàstop.
- Ruling/proposedsequence: runtime-only `/run/systemd/system/k3s.service.d/90-retirement-no-restart.conf` [Service]Restart=no, daemon-reload, assertRestartno nhưngK3svẫnactive; rồiguardedremoveactualnewmember→ACK/directhealth→disable--now→UIDNodeDELETE. Khôngstopvotertrướccommittedremove; áp dụngtừngnode, khôngcùnglúc.
- Attemptwriteoverrideft26 bịclassifierDENIED trước thựcthi, ModifySharedResources, yêu cầu explicitrestartpolicyalways→no approval. Khôngfile/daemonreload/policychange từattempt; khôngretrytool/peer.

## Sau user “Duyệt chặn rejoin”

- ft26runtimeoverride `/run/systemd/system/k3s.service.d/90-retirement-no-restart.conf` tạoexclusive [Service]Restart=no, daemon-reloadPASS; Restartno vàK3svẫnactive xácminh, khôngstopvoterởbướcnày.
- Background ba8wfpaku completed exit1/ACK_TIMEOUT_STOP, khôngchạyremoteft26stop/NodeDELETE. Freshdirectmembership vẫn3names/3healthy, server-2membermới cònnguyên; Nodeannotations remove vàremoved-node-name đềuđãbiếnmất.
- Đọc pinnedpublicK3s member_controller.go: khi removed-node-namecũ khácnode-namehiệntại, sync branch chỉxóahairemoveannotations rồireturnpatch, khôngRemovePeer. Giải thíchtimeout bằngstaleACKfromfirstremoval; khôngphảiquorumfail. Khôngblindreremove.
- Background brr8aqwzo completed exit0 sau rootcause: xácminhft26Restartno/active; fresh3healthy + UID/RV/actualname vàkhôngstaleACK/request, patchremove mới; ACKnewname/directtwohealthy→ft26disable--now/inactive+disabled→UIDdeleteNode/APIreadyzPASS. Chỉcònft84/ft176/ft0/server-1, ft26gỡhoàntấtkhỏiK3s/etcd; EC2chưaterminate.
- Background b5xe9qjea completed exit1 SyntaxError quotednewline tại remoteft70 trước thựcthi; khôngpolicy/membermutation từattempt. Sửa truyền newline bằngbytes([10]), ft70runtimeRestartno/activePASS quaSSHstdin riêng, khôngrestart.
- Background b4agoklyl: FT70_REMOVED_ACK_SINGLE_FT84_HEALTHY rồi exit1 ởexpectedinactivecheck, actualfailed/disabled. Freshft70systemctlshow Restartno/MainPID0/ActiveStatefailed/SubStatefailed/UnitFileStatedisabled/ExecMainStatus1; K3sđãthoátsaupermanentremoval, khôngcònprocess. Khôngresetfailed/start/rejoinđểlàmđẹptrạngthái.
- SSHft84freshdirectmemberlistchỉft84healthy, ACKserver-1-97aeb60f/UIDđúng; DELETEserver-1 vớiUIDpreconditionPASS. Exact3Nodesft84/ft176/ft0đềuReady/APIreadyzok. HaioldNodesđãgỡ, K3sdisabled/notrunning; EC2chưaterminate.
- APIConfigMapwrite/read/UIDdeleteprobeattempt bịclassifierDENIED trước thựcthi, SharedClusterMutation yêu cầuexplicitprobeapproval; khôngConfigMapđượctạo, khôngretrytoolkhác.
- Independentread-onlypostcheckPASS:10appReady/nonterminating,7Eurekaapps mỗiapp1UP, namespaceUIDgiữnguyên,4serviceconfiguredreadiness/liveness200UP.

## Sau user “Duyệt nghiệm thu cuối”

- Approved ConfigMap probe thực thi trênft84: create unique retire-membership-probe marker khôngsecret, readback marker/UID, DELETE với UIDprecondition, getignore-not-found xácnhậnabsent; SINGLE_ETCD_API_CREATE_READ_UID_DELETE_PASS. KhôngprobeResourcecònsót.
- Attempt stop đúng oldcontainer flash-ticket-postgresql-standby-postgres-standby-1 và đặt restart=no trênft70 bịclassifierDENIED trước thực thi, InterfereWithWorkloads, cần specificapproval stop+restartpolicy. Khôngbackground/taskID/backup/dockerupdate/stop từattempt; khôngretrytool/peer.

## Stop standby / observation / AWS pre-delete refresh

- User “Duyệt dừng standby ft70”: background bimvubmqg completed exit0, old exact container stopped/restart=no, metadata backup /root/ft70-standby-retirement-before.json mode600; container/volume/data retained.
- User yêu cầu “quan sát tầm 3 phút thôi”: dừng background20min bfezuul1i, thay bằng3min bnbo9wxos. Keep-awake session_idle bịclassifierDENIED, khôngretry/changeOSsettings.
- bnbo9wxos completed exit0/THREE_MINUTE_OBSERVATION_PASS. Samples08:40:04/08:41:34/08:43:04UTC: singlehealthyft84member, exact3ReadyNodes/noMemoryDiskPIDPressure,10Readyapps/noTerminating/restart0, APIreadyzok. SolePGreceiverft176 streaming/quorum, synchronous_commiton/ANY1ft176; flush=replay từngsample0/40148470→0/4014CB08→0/4014FA58. Đây là3minspotchecks, không20min/load/SLAproof.
- AWSMCP STS+DescribeInstances/Volumes/Addresses refreshsuccess account549475121483/ap-southeast-2. ft26 i-061612d18e2378aac running/rootvol-017a73ec09fd89845 DeleteOnTerminationtrue/EIPallocationeipalloc-0023f9c071ce9fd18; ft70 i-04783fc4bdefacbca running/rootvol-004cd40194bec0194 DeleteOnTerminationtrue/EIPallocationeipalloc-00965e8211dc53684. Attachments đúngoldinstances, khôngnewconsumer. ChưaTerminateInstances/DeleteVolume/ReleaseAddress; sourceAMI snapshot khôngthuộccleanupmù.
