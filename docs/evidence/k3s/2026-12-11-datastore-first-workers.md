# Chuyển datastore — nhật ký vận hành 11/12/2026

- User duyệt spec rồi yêu cầu chuyển ngay, bỏ test/probe. Sau khi biết account 517820486461 bị ban, user cho tìm dữ liệu trên sondimid hoặc local. Không tiếp tục phụ thuộc login account đó.
- Đã start control plane sondimid `i-074b3bad4b8de92a0` để đọc volume; private/public vẫn `172.31.41.236` / `52.64.237.84`. Docker app/datastore cũ đều exited; không start các container dữ liệu cũ.
- Đã start phios `i-0558ca67eedb2fd95` / ft176 và `i-0770fd851abc946e3` / ft0 để tìm nguồn gần nhất. IP giữ nguyên. Redis/Rabbit hotfix trên ft176 tự start theo restart policy; ft0 không có Docker.

## Nguồn còn lại

| Dịch vụ | Host | Volume | Tình trạng quan sát |
|---|---|---|---|
| PostgreSQL ưu tiên | ft176/phios | flash-ticket-postgresql-standby_standby-data | 1.8G; PGDATA `standby`; có `promoted-by-cd`, không thấy standby.signal/recovery.signal; container exited 08/12/2026 14:21:47Z |
| PostgreSQL dự phòng | ft84/sondimid | flash-ticket-postgres-data | 603M; exited 30/11/2026 09:32:14Z |
| Redis hotfix | ft176/phios | flash-ticket-hotfix_redis-data | 20K; running sau khi start host; lần stop trước 10/12/2026 |
| Rabbit hotfix | ft176/phios | flash-ticket-hotfix_rabbitmq-data | 2.0M; running; hostname rabbitmq; lần stop trước 10/12/2026 |
| Redis cũ | ft84/sondimid | flash-ticket-redis-data | 25M; có dump.rdb và multipart AOF manifest/base; exited 30/11 |
| Rabbit cũ | ft84/sondimid | flash-ticket-rabbitmq-data | 5.1M; có cookie và full node data; hostname rabbitmq; exited 30/11 |
| MongoDB | ft84/sondimid | flash-ticket-mongo7-data | 501M; WiredTiger; mongo:7.0; exited 30/11 |
| Mongo configdb | ft84/sondimid | 6f64967c1092510168502e3b3bd83fd87475fb93883ffb11e413bbe742909ec1 | 4K |

`pg_controldata` đọc bằng container tạm read-only, network none trên ft176: cluster `shut down`, system identifier 7705267052587024421, checkpoint 3/4C7A7300, timeline 2, checkpoint time 08/12/2026 14:21:46Z, max_connections 150. Chưa query row counts hoặc start PG nguồn. Tên container standby không phản ánh role thực vì đã có marker promote.

Image IDs: PG `sha256:f9a7b9ebf6f56201f949db745e47bc423c0f0f8294bafe991cc10bf74b029657`; Redis `sha256:d9436322172a5b482c187bf1f363d3c4fea086fcca6b9c8a94de8f0f39ed3193`; Rabbit `sha256:54cb013d76cd1fd6c0a0708f34062ad61c452bb6f016b434c6c33f1a765d2b58`; Mongo7 `sha256:8bb4442761a63a8dda452744082cdac9644b429807eb977b42324a63cef59ca4`. Image ID là local digest; không nhầm với registry RepoDigest khi pull.

Ruling: ưu tiên PG phios đã promote thay vì PG cũ trên sondimid vì checkpoint mới hơn. Không gộp hai lịch sử DB. Redis/Rabbit giữ cả hotfix mới và volume cũ; chưa xóa hoặc chọn bỏ bản nào. Mongo tìm được bản 30/11, không khẳng định có dữ liệu sau ngày đó.

## Backup local/server

- Local `deploy/postgres/backups/consolidation-20261017-171811/{booking,event,payment,ticket}_db.dump`, 17/10/2026; quá cũ so với volume trên host.
- ft84 có 6 file db-0.dump tới db-5.dump trong `/opt/flash-ticket-app/state/k8s/retire-ft70-ft26-20261129T041752Z/postgres-backup/`.
- ft84 có `/opt/flash-ticket-infra/backup/flash-ticket-mongodb-data-backup-20261107.tar.gz`.
- Không thấy dump/backup tương ứng trong ba checkout local flash-ticket-local-only/k8s-demo/docker-fix theo đuôi đã tìm. Docker daemon local không phản hồi trong 8 giây; chưa đọc được volume Docker local, không coi là không có dữ liệu.

## Chuẩn bị đích

- lvm1112 có 4 EC2 running, key names 1/2/3/4 không thấy private key tương ứng ở `.ssh`, Downloads root hoặc D:/DATN root.
- EC2 Instance Connect API đã cho phép key tạm với existing public key ft-workers-20261128, không cần user cung cấp private key.
- Windows ssh-keyscan gặp KEX unsupported với Ubuntu26.04; Git bundled ssh-keyscan/ssh dùng được. Đã đối chiếu ED25519 host fingerprint qua authenticated AWS GetConsoleOutput (không dùng latest vì log có thể thiếu fingerprint), ghi public known-host vào C:/Users/sondimid/.codex/tmp/aws-lvm1112-known-hosts.
- SSH bằng key tạm vào i-070b543b7f4e49651 thành công; Docker chưa cài. Các host còn lại chưa inventory; chưa stop/resize/terminate EC2 đích.
- Trạng thái trước khi thực thi tiếp đã được thay bằng nhật ký bên dưới. Không có smoke test/giao dịch thử/load test được chạy.

## Tiến độ thực thi sau khi user duyệt dùng dữ liệu khôi phục

- VPC mới lvm1112 đã tạo theo yêu cầu: `vpc-01f756c5c1bcd4269` (`10.110.0.0/16`), subnet `subnet-01f1bf2e979d70678` (`10.110.1.0/24`, ap-southeast-2a), IGW/route table internet và route peering. Security Group đích `sg-00fe7f40b07772ba9`.
- Dừng 4 EC2 lvm1112 cũ để giải phóng quota mà vẫn giữ EBS: `i-070b543b7f4e49651`, `i-05021dfb882aef5d6`, `i-0408a6d5a73729269`, `i-040ce4c5a6ee8b4f4`.
- Tạo 4 EC2 trong VPC mới (đúng quota 8 vCPU): PostgreSQL primary `i-0f071fec94d006922` / `10.110.1.11`, PostgreSQL standby `i-0b345f9c66c1389db` / `10.110.1.12`, infra `i-093087a53feeee6cb` / `10.110.1.13`, worker `i-09708a01f33182706` / `10.110.1.21`. Datastore hosts không cài K3s. Worker chưa join cluster.
- Cài Docker trên 4 host. PostgreSQL promoted source từ phios `ft176` được copy vào volume primary. Container `flash-ticket-postgresql-primary` chạy PostgreSQL 16.15; log báo database ready. Standby được `pg_basebackup` từ primary và bắt đầu stream WAL trên timeline 2. Đây là trạng thái runtime từ logs, không chạy query nghiệp vụ.
- Redis/Rabbit hotfix volumes trên phios `ft176` và MongoDB volume/configdb trên sondimid `ft84` đã được copy sang volumes của infra. Ba container Redis 7.4.11, RabbitMQ 4.3.6-management và MongoDB 7.0 đã được khởi chạy. Redis dùng password nguồn trong file máy chủ quyền 0600; không ghi secret vào evidence. Chưa mở traffic ứng dụng sang datastore mới.
- Cluster namespace `flash-ticket` đang maintenance: Deployments/StatefulSets ứng dụng và discovery/broker/cache đã scale về 0 từ bước trước; control plane `ft84` còn Ready. Hiện các node `ft0`, `ft176` Ready; `ft12`, `ft126`, `ft183`, `ft197`, `ft205`, `ft243`, `ft254`, `ft7` NotReady; `ft84` Ready/SchedulingDisabled. Đây là inventory đọc, chưa bật các worker NotReady.
- Repo có thay đổi manifest và workflow CD để khi deploy sẽ dùng PostgreSQL `.11/.12`, Redis/Rabbit/Mongo `.13`. Chưa commit/push, chưa chạy workflow, do convention chung yêu cầu production rollout qua CI/CD và không dùng SSH để patch runtime. App Secrets/ConfigMaps trên cluster vì vậy vẫn đang giữ endpoint cũ; không đánh dấu datastore cutover hoàn tất.
- Không chạy smoke tests, probe ứng dụng, giao dịch, hoặc load test theo yêu cầu. Các kiểm tra tình trạng container/replication chỉ là theo dõi kết quả triển khai. Source volumes/instances chưa bị xóa hoặc terminate.
- Chưa resize/rejoin/phân bổ worker đủ số lượng. Chưa đạt mục tiêu `1 control plane + 13 worker Ready`; không khẳng định Pod xuyên VPC hoặc ứng dụng đã kết nối endpoint mới.

## Cập nhật cutover 12/12/2026

- PR #111 đã merge vào `main` tại `dc95ea25c70b2f31784ca067db732895490a03ba`. CD run `48825843208` deploy Discovery, API Gateway, User, Event, Ticket, Booking, Payment và Assistant; Keycloak rollout thất bại vì `pg_hba.conf` từ chối `keycloak_admin` vào `keycloak_db` từ `10.90.1.14`.
- Đã bật lại EC2 `i-07e2167f55b35a27e` (`ft-four-workers-04`, `10.90.1.14`) theo plan; node `ft126` trở lại `Ready`, cho phép Pod Keycloak cũ kết thúc.
- Đã thêm 12 ingress rules trên `sg-00fe7f40b07772ba9`: TCP `5432`, `6379`, `5672`, `27017` từ ba VPC CIDR `172.31.0.0/16`, `10.80.0.0/16`, `10.90.0.0/16`. Các lần CD trước khi sửa HBA vẫn báo timeout do luật HBA thiếu; không coi mở SG là đủ.
- CD retry `48829310885` tiếp tục thất bại do HBA. Đã chuẩn bị trong nhánh `codex/postgres-hba-allow-worker-vpcs` một snippet chỉ cho `keycloak_db/keycloak_admin` qua TLS từ ba CIDR worker và action workflow `postgres-worker-access`, dùng SSH bastion qua CI/CD để cập nhật HBA và reload PostgreSQL. Thay đổi này chưa được merge/chạy; Keycloak hiện chưa Ready. Frontend CD job đã deploy, nhưng chưa kiểm tra chức năng đăng nhập.
- Không chạy test, transaction hoặc chủ động probe cổng. Bằng chứng là trạng thái rollout, events, log lỗi hiện hữu và metadata AWS đọc được. Nghiệm thu ứng dụng và việc join/resize số worker còn lại chưa hoàn tất.
