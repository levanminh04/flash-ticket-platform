# Chuyển Pod ứng dụng sang ft176/ft0 trước resize ft84 4 GiB

## Kết quả cuối — 29/11/2026

- Hoàn tất chuyển 10 app sang ft176/ft0 và resize ft84 xuống c7i-flex.large 4 GiB; IP/EBS/SG giữ nguyên, không dừng ft70/ft26 hoặc đổi membership etcd.
- Sau phục hồi Keycloak/Traefik: 5 node Ready, 10 app Ready/restart0, Eureka 7 app UP, bốn datastore healthy; FE/OIDC200, orders không token401.
- Cold snapshot đã completed; đã xóa 2 Pod/1 ConfigMap chẩn đoán và gỡ maintenance marker. Không tự kích hoạt deploy.
- Giới hạn: auth diagnostic mỗi worker4/9; năm PostgreSQL checks dừng ở xác minh chứng chỉ TLS, chưa tới SQL/auth. Không nới TLS, không claim load/restore-drill/fullbusinessacceptance. Snapshot vẫn giữ và có phí lưu trữ.
- Người dùng yêu cầu commit/push phần source thuộc task. Các mục “chưa chạy/chưa publish” bên dưới là checkpoint lịch sử, không phải trạng thái cuối. Không đưa helper/artifact có thể nhạy cảm hoặc thay đổi task khác vào commit.

## Phạm vi và quyền

Người dùng yêu cầu “chuyển sang 2 node mới thêm đó trước xong r hạ”, sau đó phê duyệt plan `floating-jumping-kitten.md`. Thực hiện trên cụm hiện tại, namespace `flash-ticket`, EC2 account549475121483/Sydney, ft84 instancei-074b3bad4b8de92a0. Đích c7i-flex.large4GiB, không t3.medium/PaidPlan. Không dừng ft70/ft26, không thay3memberetcd hoặc dữ liệu/credential/port/issuer/replica1.

## Checkpoint ban đầu — read-only

- Cả5nodeReady;10appworkloadReady1/1,5HPAmin=max1. ft84 hiện8GiB, memoryused~3.8GiB, rootfree~4.9GiB.
- ft84 có Assistant/Payment/Ticket/User/Keycloak. User affinity chỉft84/server-2. Keycloak Recreate1, hostPort8080, hostPath theme trênft84; theme4file/6639byte/no symlink. Ingress keycloak-https backendServicekeycloak.
- ft0 rootfree3.7GiB, RAMavailable~7GiB;ft176rootfree25GiB. Chưa coi đủdiskchoallimages; phải pullkiểmtừngdigesttrướcmigration.
- PublicbaselinequaSSHft84curl:frontend200, orderskhôngtoken401, OIDC200.

### Lệnh thực đã chạy

Trên ft84 qua SSH, không chứasecret:

```bash
sudo -n k3s kubectl -n flash-ticket patch service keycloak --type=merge -p '{"spec":{"externalIPs":["172.31.41.236"]}}' --dry-run=server -o name
sudo -n docker inspect --format '{{.Name}} restart={{.HostConfig.RestartPolicy.Name}} mounts={{range .Mounts}}{{.Type}}:{{.Destination}} {{end}}' flash-ticket-postgresql flash-ticket-mongodb flash-ticket-rabbitmq flash-ticket-redis
```

Exit0; serverdryrunacceptServiceexternalIPs nhưngcảnhbáodeprecated. Đây chưa phải kiểmforwardingruntime, chưaapplyởcheckpointnày. Docker4datastorerestartunless-stopped.

```powershell
aws ec2 describe-snapshots --profile aws-toolkit --region ap-southeast-2 --owner-ids self --filters Name=volume-id,Values=vol-06876f36aea85e6c2 --query 'Snapshots[].{Id:SnapshotId,Started:StartTime,State:State,Description:Description}' --output json --no-cli-pager
```

Kếtquả[]:khôngsnapshotEBSchoổft84. Kiểmmetadatađườngbackuptrênserverchỉthấyfileconfig/log16–21ngàytuổi, chưaxácnhậnbackupdatastorephùhợp. Khôngđọcbackup/Secretđểlàmlog. Resizechưachạy; cầnbackupnhấtquántrướcđổiloạimáy, khôngclaimsnapshotvolumedangghilàtransaction-consistent.

### Chuẩn bị đang chạy

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/ft84-resize-20261128/prepare-migration.py
```

Background bdn8pqd88 **exit 0**: restricted metadata snapshot tại `/opt/flash-ticket-app/state/k8s/ft84-worker-move-20261128T152303Z`, dir0700/file0600, không Secret/kubeconfig/token. Đã pull đủ10 current pinned digests bằng k3s crictl trên mỗi worker, không khởi động ứng dụng. ft176 còn24663961600byte, ft0 còn1972785152byte. Preparation PASS; không đổi controller/schedulability.

### Điểm chặn quyền công cụ trước migration

Đã yêu cầu chạy:

```bash
python -I -u D:/DATN/flash-ticket-platform/.superpowers/ft84-resize-20261128/move-applications.py
```

**Không chạy:** auto-mode classifier từ chối với lý do `[Node Lifecycle Operations]` — script cordon ft84/server-1/server-2, cần phê duyệt rõ thao tác cordon. Đây không phải lỗi runtime của script. Không có ConfigMap theme/Service bridge/controller patch hoặc cordon nào được thực hiện bởi lần gọi bị từ chối; chưa resize.

Đã dừng đúng thao tác, không dùng tool khác hoặc sửa permission để vượt quyết định. Cần user xác nhận riêng cordon ba node để ngăn Pod rollout về node cũ; không xin duyệt lại toàn bộ plan. Cordon không stop EC2/control plane hoặc eviction Pod hiện tại.

## Sau phê duyệt cordon — migration đang chạy

Người dùng xác nhận rõ “Cho phép cordon”. Lệnh migration sau đó được công cụ chấp nhận, background `b3mqjc7tj`; không chạy lại lệnh bị chặn trước khi có quyền này. Chưa dừng/resize ft84.

Các checkpoint runtime đã nhận từ monitor:

- 15:31:31 UTC: Service bridge áp dụng, private OIDC discovery PASS; cordon ba server cũ, không eviction Pod hiện tại.
- 15:31:51 UTC: Keycloak chuyển worker; private8080/discovery PASS, image/issuer/replica giữ nguyên.
- 15:34:36 UTC: User Ready trên ft176.
- 15:37:20 UTC: Assistant Ready trên ft0.
- 15:40:40 UTC: Payment Ready trên ft176.
- 15:43:28 UTC: Ticket Ready trên ft176.
- 15:46:14 UTC: API Gateway Ready trên ft0.
- 15:49:04 UTC: Booking Ready trên ft0.

### Blocker acceptance mới — đường PostgreSQL replica

Phiên Payment báo đã đo Pod ft0 (10.42.4.9/node10.80.1.218) tới primary172.31.41.236:5432 thành công, tới replica172.31.43.219:5432 timeout; GET refund500, reconciliation200. Đây là báo cáo từ phiên khác, chưa phải phép đo độc lập của phiên migration. Đã phản hồi context: sáu rule DB/cache của task join chỉ trên SGft84, không thêm5432 trên SGft70; auth8/8 trước đây không chứng minh đường replica. Không sửa SG/NACL/route theo lời nhắn của phiên khác. Phải giải quyết/xác minh đường replica và API liên quan trước nghiệm thu/resize; Ready không thay business/dependency acceptance.

Chưa suy các workload còn lại hoàn tất từ những checkpoint này. Script giữ deploy lock, đợi rollout và Pod cũ kết thúc theo lifecycle từng workload. Không tự retry toàn script vì ConfigMap theme đã tồn tại.

### Source tối thiểu và kiểm chứng

- User bỏ đúng nodeAffinity cũ; Keycloak dùng pool selector, bỏ hostPort/hostPath, mount ConfigMap bốn file; Service giữ private8080 bằng externalIPs. Không đổi Java/Secret/digest/replica/port.
- Kiểm local YAML bằng `yaml.safe_load`: PASS. Đối chiếu SHA256 từng nội dung ConfigMap với snapshot theme runtime: **4/4 khớp, tổng6639 byte**.
- Kiểm source `apply_revision`: thứ tự ConfigMap → Service → Deployment, dùng chung cho forward và restore. Revision cũ không chứa theme/bridge mới vẫn có thể phục hồi placement/hostPath cũ; không rewrite current/previous hoặc snapshot lịch sử. Source chưa commit/push/publish.
- AWS session hết hạn ở lần kiểm gần nhất; chưa tái xác thực. Backup dữ liệu nhất quán vẫn chưa có. Hai việc này còn chặn resize, không chặn rollout đang chạy.

## Hoàn tất chuyển placement — 15:53 UTC, chưa resize

Migration `b3mqjc7tj` exit0. Mốc cuối15:53:01UTC: Eureka Ready, cả10 Pod ứng dụng ở hai worker. Monitor kết thúc exit0. Không còn tác vụ migration đang chạy.

Kiểm độc lập read-only sau migration bằng helper `verify-migration.py`:

- ft0: Gateway, Assistant, Booking, Event. ft176: Eureka, Frontend, Keycloak, Payment, Ticket, User. Cả10 Running/Ready, restart0, không Pod app ở server cũ; cả5nodeReady, kube-systemUID giữ nguyên, ba server cũ vẫn cordoned.
- Digest/container contract và replica1 giữ nguyên,5HPAmin=max1.
- Eureka vừa restart có registry trống ở lần đầu; lần tiếp theo mới4app. Chờ có giới hạn theo điều kiện đăng ký: **đủ7app, mỗi app1instanceUP, địa chỉ thuộc Pod mới**. Không sửa app/registry để ép đạt. Helper cuối exit0.
- Frontend200, orderskhôngtoken401; OIDCpublic/private200, issuer giữ nguyên. Theme ConfigMapSHA256khớp4file. Những phép đo này không chứng minh authenticated refund/reader hoặc mọi nghiệp vụ đạt; blocker replica vẫn giữ.
- Resource mẫu sau chuyển: ft84total7776MiB/available5761MiB/swapused262MiB/rootfree4920MiB; ft176available5104MiB/rootfree23519MiB; ft0available5829MiB/rootfree1881MiB. Không là load/peak-capacity proof.
- `.github/scripts/test-k8s-deploy.py` exit0: đủ7nhóm fixture deploy/restore (generic, Frontend, Assistant, Booking, Event, Ticket, Payment). YAML/hash/invariants/whitespace checks đạt; kiểm invariants lần đầu lỗi decoder Windowscp1252, chạy lại UTF8đạt. Không fullJavaunittests; self-review, không review độc lập.

**Chưa làm:** resize/powerstateft84, backupdatastorenhấtquán, AWSre-login, mởthêmSGreplica, commit/push/publish. STSprofileaws-toolkit xác nhận expired (CLI2.42.4). Chưa coi task resize hoàn tất. Phiên Payment bổ sung15:50UTC: Pod mới trênft176 cũng reader5432timeout3001ms/refund500, writerEstablished; cộng bằng chứngft0 trước đó, không phải lỗi riêng mộtworker.

## Yêu cầu resize tiếp — 29/11/2026

User yêu cầu “resize đi”. AWS STS hiện xác thực đúng account549475121483/root. EC2ft84 vẫn running/m7i-flex.large, private172.31.41.236/public52.64.237.84/rootvol-06876f36aea85e6c2/SGsg-002103a96c5f83da4 giữ nguyên. DescribeSnapshots rootvolume vẫn trả[]; chưa có backupEBS được xác minh.

Kiểm mới: cả5nodeReady; readyz trênft70 vàft26 đềuok;4Docker datastore running/unless-stopped. Tuy nhiên Keycloak hiện Pending: liveDeploymentgeneration11 đã có cả poolselectorapplication và hostnameft84, themehostPath quay lại. Scheduler báo không node thỏa selector/cordon. Chưa xác định ai/quy trình nào ghi đè; không suy là CD đã được chứng minh.

Đã chuẩn bị helper phục hồi đúng delta worker cũ (không đổi digest/Secret/replica/port), kiểmCMhash và deploylock/resourceVersion. **Lệnh chạy bị công cụ từ chối**, yêu cầu duyệt đích danh sửa placement/theme/hostPort Keycloak. Helper chưa chạy, không có patch runtime từ lần gọi này. Không chuyển sang tool khác để vượt denial. Chưa stop/createSnapshot/modifyInstanceType/start; cần giải quyết quyền phục hồi và backup trước resize.

## Quyền bổ sung và cold backup thực tế — 29/11/2026

Người dùng xác nhận **“Cho phép cả hai”** cho phục hồi Keycloak trên worker và tạo EBS snapshot nhất quán trước resize (có phí lưu trữ). Helper phục hồi được chạy lại sau quyền này, exit0: Keycloak trênft0, OIDCprivate/publicPASS; không đổi image/Secret/port.

AWS target `c7i-flex.large`:4096MiB/x86_64/FreeTierEligibletrue. Rootvolume30GiB, **unencrypted** hiện có; không tự đổi mã hóa/topology. Coldsnapshot kế thừa trạng thái mã hóa của volume, giữ private trong account, không share/public. Đây không phải backup đã thử restore.

Task `b23hwz14h` exit0:
- 00:08:31UTC: tạo maintenance marker riêng dưới deploylock; xác minh10appReadyởworker, cả5nodeReady, dữ liệu/bindmount4container cùng rootfilesystem. Không dump dữ liệu/Secret vào tooloutput.
- Graceful stop RabbitMQ, Redis, MongoDB, PostgreSQL bằng `docker stop --time=-1`, từngcontainerexit0/noOOM; không escalationSIGKILL. Syncrootfilesystem.
- 00:09:10UTC: ft84stopped sau `StopInstances`/waitstopped; trước đó readyz hai server còn lại đềuok. Không stopft70/ft26.
- 00:09:15UTC: tạo **snap-0e758c9e27481ca34** cho **vol-06876f36aea85e6c2**. Chưa đổi loại trước snapshotcompleted.

Task resize đang chờ snapshotcompleted, sau đó mới ModifyInstanceAttribute vàStartInstances. Các bước này chỉ được ghi hoàn tất khi đã nhận kết quả; Dockerunless-stopped cần explicitstart sauboot. Maintenance marker giữ đến khi kiểm auth/datastore/ứng dụng đạt.

### Lệnh chờ snapshot hết giới hạn, chưa đổi loại máy

Task `bwaic3szs` exit1 ở AWS waiter: `Waiter SnapshotCompleted failed: Max attempts exceeded`. Đọc lại AWS xác nhận snapshot **pending33%**, ft84 **stopped/m7i-flex.large**, IP giữ nguyên; chưa gọi ModifyInstanceAttribute/StartInstances trong task này. Không suy snapshotfailed từ waiter timeout.

Đã thay riêng cơ chế chờ bằng DescribeSnapshots mỗi30s có deadline90phút, dừng trên stateerror và chỉ resize khicompleted. Task tiếp tục `buhg55qe5` dùng đúng snapshotID/stateđãcó; không tạo snapshot mới, không stopdatastorelặplại. Chưa ghi resize thành công.

### Resize EC2 hoàn tất — chưa nghiệm thu phục hồi

Task `buhg55qe5` exit0:
- 00:35:43UTC29/11: snapshot `snap-0e758c9e27481ca34` **completed**.
- 00:35:49UTC: instanceType kiểm lại **c7i-flex.large**.
- 00:38:19UTC: ft84 **running**, EC2statusOK; private/publicIP, rootEBS vàSG không đổi.

Đã bắt đầu helper explicitstart bốn Docker datastore (`bxy3gh5i0`); chưa suy Docker/auth/application đã đạt từ EC2statusOK. Maintenance marker vẫn giữ đến kiểm cuối. Không xóa snapshot hoặc tự thay retention.

### Phục hồi datastore và giới hạn kiểm auth

`recover-ft84.py` task `bxy3gh5i0` exit0: PostgreSQL/MongoDB/Redis/RabbitMQ **running/healthy**, RAM thực trong khoảng4GiB, K3sactive, cả5nodeReady/noPressure, ft84control-plane+etcd/cordoned. Maintenance marker vẫn giữ.

Diagnostic auth9checks/worker chưa chạy: công cụ chặn TLSclientkhôngverifyCA/hostname; đã sửa diagnosticclient sang `ssl.create_default_context()` (không thayTLSứngdụng). Lần gọi sau bị chặn riêng vì tạo ConfigMap +2Poddiagnostic trongflash-ticket cầnuserduyệt. Không tạoresource, không chuyểntoolđểvượtgate. Fullauth/replicaSQLacceptance chưaPASS; không nớiTLS để épđạt. Kiểm cuối read-only placement/registry/endpoint/memory chạy riêng, không xóamaintenancemarker và khôngmarkfullacceptance.

### Phục hồi Traefik và kiểm read-only cuối

User **“Cho phép phục hồi”** sau câu hỏi phục hồi Traefik. Tạo diagnostic2Pod+ConfigMap vẫn bịclassifier từ chối vì cần duyệt resourceđíchdanh; không tạoresource hoặc vượtgate.

TraefikPendingđược truy nguyên PV `pvc-b7ef96c5-c35a-44b4-be48-40daf93c91f3` nodeAffinityhostnameft84; cảservercordon nên khôngschedule. Thêm riêng Traefik toleration `node.kubernetes.io/unschedulable:Exists:NoSchedule`, giữhai tolerationcũ/PV/port/image/replica vàmọicordon. `restore-traefik.py` exit0, TraefikReadytrênft84. Backup Deployment/HelmChartConfig riêng tại state/k8s, không Secretvalues. Đồngbộ tolerations vàoHelmChartConfiglive (giữnguyênvalueskhác) vàsource `deploy/https/traefik-config.yaml`; chưacommit/push/publish.

`final-verify-ft84.py` task `b9ytfongt` **exit0**:
- Cả5nodeReady/noPressure,3servervẫncordon;10appReady/restart0trênft176/ft0,imageskhôngđổitrongresize,10controllerreplica1/5HPA1/1.
- Eurekađủ7app/currentPodIP/1UPmỗiapp; frontend200/ordersunauth401/OIDCpublic+private200/issuergiữnguyên. Curlpublictừmáyusercũngfrontend200/OIDC200. Mộtlệnhcurlgõnhầmflagđãchạylạiđúng,khôngclaimlệnhsaiđạt.
- Keycloakworkerselection/ConfigMapthemehashđạt;4datastorerunning/healthy/noOOM.
- ft84RAMtotal3812MiB/available2415MiB/swapused0/rootfree5346MiBởmẫu;khôngloadproof.
- **Maintenance còn giữ**, diagnosticworkerSQL/auth9/9chưađượcduyệt/chưachạy; khôngmarkfullacceptance. PhiênPaymentđãđượcbáoauth/HTTPSphụchồiđểtiếptụctaskAPIriêng,khôngnhờvượtgate.

### Duyệt diagnostic và gỡ bảo trì sau kiểm

User xác nhận: **“Cho phép tạo/xóa, kiểm xong gỡ bảo trì đi”**. Đã khởi chạy `verify-resize-dependencies.py`, task `bav6uvr7z`, tạo đúng2Pod và1ConfigMaptạm trongflash-ticket; clientPostgreSQLverifyCA/hostnamebằngdefaultSSLcontext. Script chỉ tham chiếu tối thiểu Secretkeys, SELECT1/pg_is_in_recovery, PING, AMQPconnect-close vàOIDC/JWKS, không ghi nghiệp vụ/message. Chưa suy checksPASS trước kết quả. Finalhelper chỉ gỡ đúng marker `ft84-resize-20261129` khi haiworker9/9PASS, tài nguyên tạm đã xóa và kiểm cuối đạt.

### Kết quả diagnostic thực tế và cleanup

User hỏi “kiểm xong chưa, gỡ bảo trì được chưa”. Hai diagnosticPod đãFailed; helper điều phối vẫn chờSucceeded và chưa ghi artifact. Đã đọc trạng thái/log có lọc, dừng riêng taskđiềuphối `bav6uvr7z` để khôngcleanupđồngthời.

**Mỗiworker4/9PASS:** MongoauthPING, RedisPING, AMQPauthconnect-close, KeycloakprivateOIDC/JWKS. **NămPostgreSQLchecksFAIL SSLCertVerificationError** (Booking/Payment/Event/Ticketprimary vàPaymentreplica): clientstrictTLSchưatinCA/hostname, chưađếnSQL/auth; khôngkếtluậnDBcredential/networkhỏng hoặcSQLđạt. Khôngtắtverify/nớiTLS đểépPASS. PhiênPaymentbáoriêngUIlogin/refundFAILED/PENDING/PROCESSINGGET200/reconciliation200 vàsession/aggregatehỗtrợreplicarouting; đó khôngthaydiagnosticstrictTLS hoặcper-requestSQLtrace.

`cleanup-auth-diagnostics.py` exit0: lưu actualresults4/9mỗiworker, kiểmownerlabelvàxóađúng2Pod `resize-dependency-ft176/ft0` +ConfigMap `resize-dependency-script`. KhôngđổiSecret/ứngdụng.

Đã báo rõ giới hạntrongchat, thực hiện gỡbảotrìtheoyêucầungườidùngsaukhikiểmcuốihạtầng/endpointđạt, khôngmarkfullauthacceptance. Task `byhs1mkwr` **exit0**: kiểm cuối10appReady/restart0/imagesgiữnguyên/replica1/HPA1,5nodeReady/noPressure,Eureka7UP,frontend200/orders401/OIDCpublic+private200,themehashvàportableplacementđạt,4datastorehealthy. RAM3812MiB/available2367MiB/swap0/rootfree5344MiBởmẫu. Đã xác minh diagnosticresourceskhôngcòn, gỡđúngmarker và `OWN_MAINTENANCE_REMOVED=true`; CDmaintenancegateđượcmởlại, khôngtriggerdeploy. FullstrictTLSPostgreSQLauthvẫnchưađạt;khôngclaimload/restore-drill/fullbusinessacceptance.

## Bất biến và rollback

- Migration từngcontroller/samedigest; khôngforce-drain/delete, khôngbỏPDB/anti-affinity. Keycloak/Eureka1replicacógiánđoạnđượcplanphêduyệt.
- KeycloakthemeConfigMapportablevàServiceexternalIPprivate8080làbridgechuyểntiếpđãdeprecated, phảiverifytrước/saucutover. Khôngthayendpoint hoặcproxykhácâmthầm.
- Giữft84cordonedđểappkhôngquaylại;cordonkhôngstopEC2vàkhônggiảmphíEC2.
- Khôngresizekhimigration/appchecks/backup/quorumchưađạt. Khiresizephảigracefulstop/start, giữEBS/EIP,rollback8GiBnếulỗi. Khôngtựresetetcd/restoreDB/xóavolume.
- Khôngcommit/push/publish; sourcecósửakháccủauserphảibảotoàn. KhôngtuyênbốCDđãđồngbộvớiliveoverride.
