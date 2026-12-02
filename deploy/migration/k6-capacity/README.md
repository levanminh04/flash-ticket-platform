# Full-flow capacity: restore-only assets

**Trạng thái:** tài sản local đang kiểm; chưa chạy maintenance, Docker/K8s apply, copy hoặc start datastore. Không áp trực tiếp template `maintenance.yaml`. Thiết kế/plan được duyệt không phải bằng chứng đã chuyển live.

- Thiết kế: [full-flow](../../../docs/superpowers/specs/2026-11-30-full-flow-capacity-design.md).
- Trình tự có thẩm quyền: [plan Tasks5–9](../../../docs/superpowers/plans/2026-11-30-full-flow-capacity-plan.md).
- `*.compose.yaml`: chỉ start từ imported data, không initializer, không tự tạo volume/network, restart policy `no` trong window. Không dùng chung `-f` với Compose provisioning cũ.
- `inventory.env.example`: tên biến, không chứa giá trị thật. Tạo inventory riêng theo host tại `/opt/flash-ticket-infra`, quyền0600; không lưu populated file vào repo.
- `render-maintenance.py`: đọc JSON chỉ gồm `frontendImage`, `webHost`, `issuer`; ghi **file mới**, không kubectl/network. Image phải là frontend digest đã xác minh; realm lấy đúng canonical issuer, không mặc định `flash-ticket`.
- `maintenance.yaml`: frontend image hiện có/nginx5173, singleton Recreate, application role, GET discovery/certs exact-only. Catch-all HTTPS trả503/Retry-After; rewrite path ngăn public `/healthz` trả200. HTTP redirect và ACME HTTP challenge không thay. Chưa chứng minh behavior trên Traefik thực.

## Điều kiện trước outage — chưa thực hiện

1. Xác minh cluster UID/namespace và STS/EC2 ownership thực. Đích dự kiến: PGprimary ft197/account517820486461, PGstandby ft176/account014299850355, Redis ft254, Mongo/Rabbit ft205, ingress ft183. Không suy từ alias.
2. Có source release commit và published digests traceable của Java mới. Chưa có quyền Git/publish thì dừng đúng boundary, không gắn dirty tree với SHA cũ. Có access đúng hai A records ZoneDNS/Nhân Hòa và rollback capacity trước outage.
3. Xác minh disk/inodes/mount/UID/GID/image digest/architecture/runtime thực; min4GiB free sau staging. Đối chiếu **mọi** external WAL/tablespace/symlink/config mount. Hai PG templates chỉ có data+TLS+standby secrets: nếu inventory phát hiện mount bổ sung thì **STOP trước start**, bổ sung mount riêng đã kiểm, không bỏ qua vì seed guard pass.
4. `RESTORE_NETWORK` phải là bridge network được kiểm trên đúng host. Primary/standby mappings publish5432 trên private IP, không inherit host networking. Phải kiểm source IP thực của replication/Pod sau Docker NAT rồi mới chốt HBA/SG; không nới public/broad CIDR. Mismatch với protected replication config/cert/source networking thì không start.
5. Chỉ điền image dạng `repository@sha256:64hex` từ source inventory và pull đúng digest. Compose `:?` chặn thiếu biến nhưng không tự chứng minh digest/version, ownership, data contents hoặc network an toàn. Chạy `config --quiet` với env-file đúng host; không in full config có đường dẫn/secret.
6. Redis: copy cả RDB nếu có và **toàn bộ** multipart AOF directory, manifest/base/incr. Protected `redis.conf` phải giữ appenddirname, appendfilename, appendfsync, requirepass/ACL và relative paths; các file ACL/cert liên quan phải đủ. Không lấy config mặc định làm thay thế, không đưa password vào argv. Source AOF không bật hoặc cấu trúc khác → dừng, không init server mới.
7. Rabbit: giữ image/cookie/full mnesia/rabbit@rabbitmq/plugins/users/permissions/policies/30quorum queues. Source `deploy/rabbitmq/rabbitmq.conf` có import definitions: tạo bản protected tương đương **bỏ import directives**, không chạy lại definitions hoặc `post_start`. Không copy credential hook. Source additional config/advanced.config cần inventory/mount riêng trước start. Seed directory tồn tại không chứng minh Raft/message data đủ.
8. Mongo: source phải standalone WiredTiger; version/FCV/dbpath/auth/options phải được đối chiếu. Nếu source có replSet/keyFile/TLS/audit/options khác template, dừng để bổ sung đúng config, không ép standalone. Không dùng init admin env hoặc reset user.
9. Traefik: chưa tạo target Helm/PVC config từ chart thực. Trước apply phải đọc actual bundled chart schema/version, giữ1/Recreate, claim mới128Mi tại ft183, bảo vệ source PVC/reclaim, bỏ control-plane/unschedulable tolerations ở target, role ingress. Matching ServiceLB pool chỉ cho Traefik; không enable whitelist toàn cluster. Không đoán Helm value paths hoặc sửa nodeAffinity PVC nguồn.
10. Khóa rollout: phải chạy thử hai process qua **flock thật trên Linux**; fixture Windows dùng shim không chứng minh serialization. Giữ global lock trong suốt apply/check/restore; chưa khép kiểm này thì không chạy migration rollout.

## Trình tự window — đề xuất, KHÔNG PHẢI nhật ký đã chạy

- Phối hợp k6/CD/producers; snapshot protected image/config/env/Secrets/HPA/PDB/StatefulSet/Compose policies, operation SHA/epoch/services. Không có producer tự do trong window.
- Bind maintenance operation và marker; nắm global lock đúng owner. Render/apply maintenance khi các gate trên đạt; kiểm public POST/token/login/health/actuator đều503, chỉ exact GET discovery/certs được qua. Kubelet healthz trực tiếp vẫn200. Không đổi port hoặc JWT/ACL.
- Drain rồi dừng app/Keycloak/legacy producers; chứng minh không còn DB writer/TX, broker consumers/unacked xử lý hợp lệ. Ready queues không cần0, không purge. Không stop K3s/etcd.
- Clean-stop datastores, fence Compose/systemd/restart policies. Shutdown bất thường thì không copy. Ghi SOURCE_FENCED và sanitized checkpoints/LSN/system identifier/counts.
- Stream full cold data/config với numeric ownership/modes/symlinks qua pinned SSH tới empty imported target volumes; không chứa full archive tại ft84/Windows. Hash/mount mismatch thì không start.
- Standby nâng150/3GiB/512MiB, bỏCPUcap; protected primary_conninfo đúng newprimary và `application_name=ft176_standby`, giữ CA/passfile/TLS. Không promote/reseed. Trước lần target start đầu tiên ghi DESTINATION_STARTED/new epoch, kể cả nếu sau đó app chưa ghi.
- Start primary5GiB/150/1GiB từ data copy. Chỉ mở writer sau same lineage/streaming/sync quorum/replay checkpoint. Không write/init health hook trong lúc chờ sync. Sau đó Redis/Mongo/Rabbit theo read-only/authenticated gates trong plan; không repair/truncate/reset dữ liệu để start được.
- Stop old Traefik ACME writer, copy ACME protected sang claim mới đúng mode0600/UID. Start đúng1writer, giữ oldPVC. Pre-DNS SNI probe không thay nghiệm thu DNS; đổi đúng web/auth A records sau target maintenance/TLS đạt, kiểm public resolvers và Pod DNS.
- Đồng bộ canonical endpoints/CD + epoch. Bootstrap1 rồi final service tuần tự Event→Booking→Payment→Ticket→User→Assistant→Gateway→Frontend; Discovery/Keycloak singleton trước. Không ghi bootstrap thành successful final pointer, không bypass guard bằng env tùy ý.
- Chờ terminating JVM/pools đóng thật trước next rollout, không chỉ desired count. Target23app+Traefik; writer110/reader44 là admission budget, không chứng minh TPS. Kiểm actual Hikari/listener/outbox/scheduler bindings và backlog/locks/disk/TLS/auth. ft84 chỉ control-plane; giữ source volumes stopped backup.
- Chỉ mở public sau runtime gates; CD marker chỉ gỡ khi canonical source/epoch rollback đã đồng bộ. Quan sát20phút chỉ là kiểm ổn định, không phải full-flow benchmark.

## Hai nhánh rollback

- **Trước target start:** fence target; chứng minh chưa start; restore source policies/config/replication/sync/ingress/DNS theo snapshot. Chỉ mở public sau health/data/TLS thực đạt.
- **Từ DESTINATION_STARTED:** giữ maintenance; không restore stale source hoặc historical Secrets/DNS. Forward-fix hoặc stop/fence toàn bộ target writers và cold-copy authoritative data ngược sang **volume rollback riêng** đủ disk. Giữ cả source và target gốc; thiếu space thì dừng, không xóa backup để lấy chỗ.
- **Chỉ giảm capacity:** render release mới baseline với credentials/endpoints **epoch hiện tại**, không sửa snapshot lịch sử. Kết thúc benchmark restore đúng bốn gateway limiters bằng config release tương thích, không rewind datastore.

## Bằng chứng và giới hạn

- Contract tests local kiểm YAML/Compose interpolation bằng inventory fake, resource budgets, seed guards và maintenance routing text. Không chạy datastore/Traefik, không xác nhận volume/digest/CA/ACL/network/data và không chứng minh production admission.
- Ghi mốc vận hành thực ở evidence riêng chỉ sau khi chạy, có host/namespace/lệnh/exit/checkpoints và NOT RUN rõ. Không đưa secret/cookie/ACME key/business payload vào evidence.
- Provider/SMTP campaign do phiên k6 chốt riêng. Không chạy load thật, fake IPN hoặc mass email từ task này. Infra ready không đồng nghĩa Saga/issued/completed đã nghiệm thu.

## Bổ sung 02/12/2026: secondary workloads (không phải nhật ký migration)

Quy trình riêng: [budget node, activation và rollback](secondary-workloads.md).
Profile v2 giữ Booking HPA2–7/pool6/2; chỉ Assistant/User/Event dùng secondary placement.
Ngân sách mỗi datastore là500m/3Gi, bao gồm system Pods; không áp tự động từ CD.
Các mục lịch sử phía trên không phải bằng chứng rằng activation này đã chạy.
