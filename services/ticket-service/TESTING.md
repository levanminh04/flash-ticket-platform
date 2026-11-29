# Kiểm tra Ticket

## Redis cache danh sách vé — local execution 29/11/2026, chưa triển khai

### Sửa lifecycle test theo yêu cầu chạy lại

- Sửa thân `TicketPostgresIT.database()`: reset riêng ticket_schema trong DB test đã qua guard một lần/JVM, tránh domain còn từ lượt Maven trước. DDL production và schema khác không đổi.
- Thử readiness PING deadline15s với client200ms: combined lượt1 đạt48/48 và static gates, nhưng lượt2 Redis vẫn lỗi lệnh SETNX sau PING và warm-cache fallback9lần; PostgreSQL/routing/broker43/43 tiếp tục đạt, lỗi domain không tái diễn. Log `target/redis-cache-fix-combined-{1,2}.log`. Readiness retry không đủ và đã bỏ, không coi lượt1 là proof ổn định.
- Sửa tiếp thân `TicketRedisCacheIT.setUp()`: client Redis khỏe của functional IT dùng connect/command timeout2s + một PING, không retry. Tách khỏi client outage200ms và production200ms được F1 kiểm cấu hình; không sửa production hoặc bỏ assertion. Redis diagnostic: rejected/eviction/ACL0, slowlog một SET75.894ms; chưa chứng minh chính xác phần trễ nằm ở JVM, scheduler hay Docker network. Test mới kiểm chức năng, không chứng minh response deadline200ms production. Không phát sinh class/method/chữ ký/annotation mới.
- Fast verify sau sửa: **250 tests, 0 failures/errors/skips; BUILD SUCCESS**, Spotless124filesclean, SpotBugs0finding/error; log `target/redis-cache-fix-fast-verify.log`. JaCoCo dùng append=false, không clean target, không còn cảnh báo execution-data mismatch ở lượt này.
- Fixture mới: PostgreSQL/Rabbit0817375de5a9 và Redis4d99171ea09a. Lần gọi combined đầu dừng trước Maven vì generated Redis env CRLF bị guard từ chối; đã normalize LF đúng file fixture, không nới guard hoặc thay secret/config.
- **Kết quả source cuối:** full fast verify **250/250PASS** (`target/redis-cache-fix-fast-final.log`); combined verify **48/48PASS ở cả hai lượt JVM mới trên cùng fixture** (`target/redis-cache-fix-combined-final-1.log`, `target/redis-cache-fix-combined-final-2.log`). Mỗi combined gồm Redis5 + PostgreSQL25 + routing15 + broker3, 0 failures/errors/skips. Cả ba lượt BUILD SUCCESS, Spotless124filesclean, SpotBugs BugInstance0/Error0.
- Hai lượt Redis: 100calls baseline mockDB100→warm0, unavailable fallback sample33ms/83ms. Đây là proof chức năng và giảm lời gọi business khi cache hit, không phải benchmark HTTP/DB thật hoặc SLA200ms. Lỗi setup DB không tái diễn khi chạy lại; client khỏe2s không chứng minh production200ms ổn định. Các kết quả fail trước sửa bên dưới giữ làm lịch sử.
- Đã cleanup DB/Rabbit0817375de5a9 và Redis4d99171ea09a theo label; xác nhận không còn owned containers/PGvolumes/network, xóa generated credential/config/env và giữ logs. Scoped diff whitespace + bash syntax PASS. Chưa commit/push/deploy.

- Implementation: [Logic Redis cache danh sách vé](docs/redis-ticket-list-cache.md). Spec/plan local đã được duyệt qua BRAINSTORMING, WRITING-PLANS và EXECUTING-PLANS. Cache GET list TTL10s cố định, buyer generation/payload buyer+order; AFTER_COMMIT khi phát vé đổi trạng thái, check-in USED và worker VOID. QR JSON/PNG/probe không cache; owner/count/RR giữ ở miss, Redis lỗi fallback DB.
- Đã thêm test unit/controller/config; mở rộng PostgreSQL/Spring physical tests và Redis integration test riêng. Toàn bộ Java test source được testCompile trong fast suite; điều này không chứng minh các `*IT` đã chạy.
- Lần full fast suite trước format đạt **250 tests, 0 failures/errors/skips**, nhưng `verify` lúc đó **FAIL ở Spotless** do filter đường dẫn không match. Hai lần format filter ban đầu không có hiệu lực hoặc sai regex; đã dùng regex đúng và format scoped11files,9files changed. Chưa coi lần `apply` là full verify PASS.
- Final Maven verify trên source đã format bằng **JDK21: exit0/BUILD SUCCESS**; **250 tests, 0 failures/errors/skips**, Spotless124filesclean, SpotBugs check BugInstance0/Error0. Log ignored: `target/redis-cache-verify-final.log`. `bash -n .github/scripts/test-ticket-replica.sh` và guard file fixture thiếu trả INVALID_FIXTURE_FILE đúng trước network; scoped diff không whitespace errors.
- JaCoCo report có cảnh báo execution data cũ không khớp một số TicketService/nested classes sau thay đổi bytecode. Không dùng report coverage hiện tại làm bằng chứng; không xóa toàn bộ target vì còn fixture/evidence của user. Build/test/SpotBugs status bên trên vẫn theo output thật.
- Sau user “Cho dựng fixture”: dựng PostgreSQL16.15 primary/physical standby + Rabbit4.3.6 riêng (id f5d5d26dc1d5), Redis7.4.11 riêng (id d546bcf6f879), chỉ loopback và env-file test. Giữ port25432/25433/25434/6379, outage endpoint1 xác nhận không có TCP listener. Lần prepare đầu gặp race initdb socket-only; sửa wait_db cũ probe TCP127.0.0.1 và cleanup lần dựng dở9dbf8613aca8 trước khi dựng lại thành công.
- Combined IT lần đầu: **48 tests, 0 failures, 1 error, 0 skips; BUILD FAILURE**. PostgreSQL25/25, physical routing15/15, broker3/3 đạt. Redis lỗi1/5 tại SETNX do Lettuce connection initialization vượt200ms; PING sau lỗi vẫn PONG. Không che kết quả fail hoặc suy nguyên nhân từ lần chạy lại.
- Chạy riêng Redis lại, **không đổi source/timeout/port**: **5 tests, 0 failures/errors/skips; BUILD SUCCESS**, log `target/redis-cache-it-retry.log`. SETNX/TTL10s không sliding/corrupt JSON/outage đã chạy với Redis thật; fallback sample20ms. Sample100calls: mock business/DB100 khi TTL0, warm0; baseline16.36ms/warm958.56ms không đại diện DB thật, không chứng minh giảm latency hoặc tăng HTTP throughput.
- Combined verify tiếp theo **FAIL: 22 tests, 0 failures, 18 errors, 0 skips** (`target/redis-cache-combined-verify.log`); không tới Spotless/SpotBugs ở lượt này. Redis tái hiện lỗi handshake200ms ở R4. Các suite DB lỗi setup do tái dùng DB từ JVM trước: schemaInitialized chỉ tồn tại trong JVM, trong khi DDL CREATE DOMAIN không idempotent; domain nonempty_text còn trên fixture. Đây không phải18 lỗi assertion nghiệp vụ và không thay kết quả physical43/43 của lượt đầu. Không đổi production timeout hoặc sửa DDL production để che lỗi test.
- Redis suite có một lượt5/5PASS nhưng chưa ổn định khi JVM khởi động lạnh; chưa có lượt combined48/48PASS. Chưa nghiệm thu toàn bộ runtime/gate cuối. Fast verify250PASS là lượt đã ghi riêng, không phải lượt combined cuối.
- Đã cleanup đúng ownership: DB/Rabbit fixturef5d5d26dc1d5 (3containers,2PGvolumes,network), Redisd546bcf6f879; xóa các generated credential/config/env của hai fixture, giữ logs/identity không secret. Không tác động container khác.
- Loader `test-ticket-replica.sh run-cache` chỉ nạp file env test whitelist, không source/eval, không tạo/dừng Redis. Redis suite chỉ xóa exact keys random prefix của chính lần chạy; không KEYS/SCAN/FLUSHDB. Template: `redis-cache-test.env.example`.
- Chưa đo HTTP throughput/p95, chưa công bố mức cải thiện; R8 chỉ sample service-level khi có Redis thật. Chưa commit/push/deploy hoặc sửa env/Secret thật. Toàn bộ nội dung lịch sử và thay đổi TESTING.md có sẵn bên dưới được giữ nguyên.

## Routing mới — local execution 28/11/2026, chưa triển khai

- Theo plan `docs/java-workflow/plans/2026-11-28-ticket-read-write-routing-plan.md`: hai pool `app.db.write/read`, lazy router theo transaction readOnly, một JpaTransactionManager cho JPA/JDBC. Chỉ list vé theo order mở readOnly/RR; QR, check-in, redelivery, probe và workers giữ primary.
- Bỏ marker/WAL gate/facade/reader flags cũ. List chấp nhận eventual consistency, **không freshness15s hoặc fallback writer**; owner/counts/contract cũ giữ nguyên.
- Final combined physical: **35 tests, 0 failures/errors/skips** — TicketPostgresIT22 + TicketReadWriteRoutingIT10 + TicketSagaBrokerIT3. Đã kiểm JPA/JDBC cùng physical connection/role/PID, A1replica/RR/owner, outerwriteprimary, primaryexceptions dưới lag, readeroutage khôngfallback, atomiccommit/rollback và một manager/EMF cả hai mode.
- Full Maven verify chạy ngay sau physical: **234 tests, 0 failures/errors/skips**, Spotless119filesclean, SpotBugs0finding, BUILD SUCCESS. Targeted core46tests cũng đã đạt trước đó.
- User duyệt đổi riêng fixture test: PostgreSQL host25432/25433, Rabbitlocal25434; CIsharedRabbit5672/containerports không đổi. Không sửa Windows reservation hoặc productionport. Broker probe nonroot/check_running tránh cookie/startuprace; Dockerlabel JSON và bounded replaypause giữ guardcleanup. Fixture cuối178ee2d75040 đã dọn theo user duyệt:3containers/2PGvolumes/network, exit0; list theo label xác nhận không còn. Giữ logs/generatedfiles trong ignoredtarget.
- CI source đã thêm prepare/combined `TicketPostgresIT,TicketReadWriteRoutingIT,TicketSagaBrokerIT`/cleanup; chưa chạy CI. Maven `verify` thường không tự chạy `*IT` vì chưa có Failsafe.
- Env examples/configmap và Ticket guard/fixture old↔new rollback đã tích hợp vào source chung. Actual targeted Ticket và **full deploy7/7nhóm PASS**, exit0: Generic/Frontend/Assistant/Booking/Event/Ticket/Payment; kiểm PG source/budget/hostname và restore nguyên image/config/QR/state. Discovery17tests và rollout hooks PASS. Routing shell cần jq: **SKIPPED theo yêu cầu user**, không tính PASS; lần trước exit127 vì thiếu jq. Giữ nguyên test. **Không deploy riêng config mới với image cũ.** Physical IT đã đạt local; không suy thành nghiệm thu production hoặc quyền commit/push/deploy.

Từ `services/ticket-service`, Maven dùng Java **21** theo `pom.xml`, Enforcer yêu cầu
`[21,22)`. Các report ngày 26/10 và resource 119 bên dưới là bằng chứng lịch sử,
không chứng minh selective reader hoặc rollout một Pod hiện tại.

```powershell
rtk proxy .\mvnw.cmd -B -ntp verify
```

Gate chạy fast suite và check sẵn có: Enforcer, Spotless, JaCoCo, SpotBugs.
Không skip Enforcer khi máy dùng JDK khác; cấu hình JAVA_HOME/SDK Maven trong IDE.

## Chạy theo nhóm

```powershell
rtk proxy .\mvnw.cmd -B -ntp '-Dtest=TicketJsonTests,TicketContractTests' test
rtk proxy .\mvnw.cmd -B -ntp '-Dtest=EntityBehaviorTests,MapperTests' test
rtk proxy .\mvnw.cmd -B -ntp '-Dtest=SecurityConfigTests,KeycloakRealmRoleConverterTests,HttpErrorHandlingTests,TicketLoggingTests' test
rtk proxy .\mvnw.cmd -B -ntp '-Dtest=RuntimeConfigurationTests,TicketRabbitErrorHandlerTests,TicketServiceApplicationTests' test
```

| Nhóm | Kiểm được |
|---|---|
| JSON/contract | Wire types/nullability/coercion, totals/selection, cancellation rỗng và ID/version, probe union |
| Entity/mapper | Helper aggregate, inbox key, safe view/counts, outbox metadata round-trip, typed JSON |
| Security | JWT signature/issuer/expiry, role, route/method, Bearer challenge, stateless/default deny |
| HTTP/logging | Input/return validation, framework status/header, safe Problem/correlation, actual native formatter với sentinel |
| Rabbit/context | Shared converter, native fatal reject kể cả x-death, safe log, config binding, không declare topology, feature bean graph |

JWT key/JWKS HTTP server chỉ sống trong test process. Context test mock **6 repository
và JwtDecoder** để không gọi hệ thống ngoài; security tests riêng dùng token ký thật
và decoder thật. Mapper/Validator/JsonMapper được kiểm bằng implementation thực.

## Giới hạn

- Fast suite không cần Config Server/Eureka/PostgreSQL/Rabbit/SMTP thật.
- Mock repository không chứng minh JPA SQL/JSONB/bytea round-trip, optimistic locking,
  FK/unique/index hoặc quyền DB. Scaffold chưa thêm integration profile.
- Check parity DDL là review mapping, không phải runtime proof.
- Chưa kiểm phát vé/QR/SMTP, race check-in/cancel, inbox dedupe, relay/ACK/confirm hoặc Saga.
- JVM/Mockito có cảnh báo self-attachment; Spring Cloud có cảnh báo default cache.
  Không thêm dependency cache chỉ để che cảnh báo trong task scaffold.

Smoke theo [HANDOFF](HANDOFF.md) khi hạ tầng sẵn sàng. Nếu cần ghi fixture kiểm persistence,
dùng PostgreSQL test riêng áp đúng DDL/prefix; không insert/delete fixture vào DB triển khai.
Chỉ báo smoke/round-trip đã qua khi có kết quả thật.

Kết quả ngày 26/10/2026: Java 21 `verify` BUILD SUCCESS, **95 tests**, 0 failures/errors/skips;
Spotless sạch, SpotBugs 0 finding. Đây là fast suite, không phải runtime/persistence proof.

## Kiểm tra resource server 119

Đã dùng credential runtime để kết nối thực tới `3.106.109.119`, PostgreSQL qua SSH.
Xác nhận database/schema/role và quyền đọc 7 bảng; Hibernate schema validation đã qua
với annotation domain `nonempty_text` khớp DDL. RabbitMQ AMQP login/channel và 3 queue/binding
Ticket đã đối chiếu; discovery/JWKS Keycloak trả 200 với 4 assertion đạt.
Ticket boot với resource thật và health 200 / UP.

Probe dùng Java 21 với `-Duser.timezone=UTC`: JDBC bị server từ chối nếu JVM gửi `Asia/Saigon`.
Config Client/Eureka tắt và SMTP chưa cấu hình được loại riêng trong probe; central YAML
được nạp trực tiếp. Đây chưa phải kiểm tra toàn bộ stack hay persistence round-trip.
Không ghi dữ liệu nghiệp vụ, publish/consume message hoặc sửa schema/topology.

## Chuyển sang production — 27/11/2026

User yêu cầu “cứ imple ở prod đi, ko test local nữa”. Không chạy tiếp local
fixture/tests và không dừng RabbitMQ Windows. Facade `TicketReadService` đã được
viết đúng bảng duyệt, controller chỉ đổi constructor và GET list; F1 giữ wiring
suite cũ tương thích, chưa chạy suite sau delta. Không suy report227tests trước
facade là bằng chứng mới của source này. Chỉ format/compile/package không chạy
test để chuẩn bị artifact, rồi xác minh production/rollback trước triển khai.

Đóng gói sau facade: `mvn -f services/ticket-service/pom.xml -B -ntp
-Dmaven.test.skip=true package` với JDK21 exit0/BUILD SUCCESS, compile93source files;
Surefire ghi `Tests are skipped`. Artifact `target/ticket-service-0.0.1-SNAPSHOT.jar`.
Spotless scoped3files đạt; chưa chạy lại tests hoặc SpotBugs sau facade, không dùng
kết quả227tests trước đó để khẳng định source mới đã verify.

Preflight SSH đầu xác minh ft84 đúng user/hostname/cluster3nodes Ready, Ticket1Pod
Ready/Available, HPA1/2 và không PDB Ticket. Sau user “Duyệt Ticket prod ft84”,
preflight tiếp tục: nodes không cordon/taint, requests hiện tại còn chỗ cho surge;
snapshot đủ6files image/deployment/configmap/hpa/envSecret/QRSecret. Reader flag ở
env và snapshot false; QR ring semantic khớp snapshot, active key/length hợp lệ;
image state khớp snapshot. Không in secret/key-ring hoặc dùng record nghiệp vụ.
Chưa thay runtime, GRANT hoặc bật reader. Fixture/Saga/freshness15s vẫn chưa được
chứng minh, không đưa dữ liệu test lên production.

Artifact package có SHA256 `6f67ec0858e6663bfaf0e71870071531473a5e5a9999364c2c7120c2719bc232`.
Code Ticket chưa commit; không gắn artifact này vào Git SHA Event như image CI đã
kiểm. Pipeline build theo Git SHA/digest; thay shared deploy script trên main sẽ
recreate nhiều service, trái scope chỉ Ticket. Hướng đề xuất: commit/push riêng
Ticket lên dev/son rồi workflow_dispatch service=ticket-service, giữ CI gates,
không merge main/deploy Event hoặc Payment. User đã chọn “Duyệt Git/CD Ticket”:
cho phép commit/push scoped Ticket dev/son và CD chỉ Ticket; không merge main,
không publish phần Event/Payment mới. Shared script/fixture export riêng index
khớp đúng checkpoint local đã kiểm, không ghi đè working tree Payment.

## CI/CD Ticket exact commit1e1fde9 — gate chưa đạt

Sau user duyệt Git/CD,21Ticketfiles đã commit/push tại1e1fde9d6a52eae163888f9876c7979b8b07f43a.
Run [45938524908](https://github.com/levanminh04/flash-ticket-platform/actions/runs/45938524908)
chỉ service=ticket-service, không merge main. CI22existing PostgreSQL IT và227fast
tests đều đạt0failure/error/skip; Spotless120filesclean. Verify FAIL vì1SpotBugs
`US_USELESS_SUPPRESSION_ON_METHOD`: suppression EI_EXPOSE_REP2 trên constructor
TicketReadService/M24 không cần thiết. Publish/deploy skipped, production giữ
image/revision cũ,1Ready/Available đã xác minh lại quaSSH. Không rerun/bypassgate.
User “Duyệt delta M24” ngày27/11/2026: đã bỏ đúng annotation/import, giữ nguyên
constructor/logic, không chạy testlocal. Sau Event nhả Gitlock tại42fb651, chuẩn bị
commit/push riêng delta rồi CD chỉTicket trênSHA mới; không bỏCIgate hoặc merge main.
22PGtests không chứng minh physical routing/Saga hoặc15s.

## Fixture selective reader Ticket — lịch sử triển khai local đã dừng

Harness tại [test-ticket-replica.sh](../../.github/scripts/test-ticket-replica.sh),
chạy từ **repo root**, chỉ dùng PostgreSQL/RabbitMQ disposable. Template đầu vào ở
[src/test/fixtures/replica.env.example](src/test/fixtures/replica.env.example) không
chứa credential thật và không được dùng để bù biến production còn thiếu.

- `prepare` dự kiến tạo primary `postgres:16.15` ở loopback15432, physical standby
  cùng image ở loopback15433 và broker `rabbitmq:4.3.6-management` ở loopback5672.
  Nếu cổng xung đột thì dừng, không đổi cổng hoặc dừng container của người dùng.
- Generated env nằm trong `target/ticket-replica.<id>/replica.env`, chỉ credential
  synthetic với quyền file hạn chế. Không in/nộp file này hoặc nội dung env/log bí mật.
  `run` nạp đúng file qua loader, không `source`/`eval`, không dùng `.env` production.
- Chỉ primary được init schema canonical. Reader nhận DDL/grants/seed qua physical
  WAL replay; recovery=true và marker sau backup phải đạt trước test eligible.
- Cleanup kiểm ownership label rồi chỉ xóa tài nguyên của invocation và private
  vhost của fixture; không prune hoặc xóa service container của GitHub job.
- Chọn JDK21 cho Maven trước khi chạy; không skip Enforcer hoặc truyền credential
  bằng CLI/JVM. Các lệnh dưới là **recipe chưa kiểm runtime**, không phải report đạt.

```powershell
bash .github/scripts/test-ticket-replica.sh prepare
```

Dùng đúng đường dẫn generated env mà `prepare` báo (thay placeholder `<id>`), kể cả
cleanup sau lỗi setup; không chép mật khẩu ra terminal.

```powershell
bash .github/scripts/test-ticket-replica.sh run 'services/ticket-service/target/ticket-replica.<id>/replica.env' '-Dtest=TicketPostgresIT' test
```

```powershell
bash .github/scripts/test-ticket-replica.sh run 'services/ticket-service/target/ticket-replica.<id>/replica.env' '-Dtest=TicketPostgresIT,TicketSagaBrokerIT' test
```

```powershell
bash .github/scripts/test-ticket-replica.sh run 'services/ticket-service/target/ticket-replica.<id>/replica.env' verify
```

```powershell
bash .github/scripts/test-ticket-replica.sh cleanup 'services/ticket-service/target/ticket-replica.<id>/replica.env'
```

Trạng thái27/11/2026: shell syntax đã đạt; Docker `prepare` ban đầu bị công cụ từ chối
trước khi chạy image. Sau user “Duyệt Docker fixture”, preflight TCP phát hiện cổng
5672 đã có listener Windows PID6284 (không thuộc container Docker đang chạy); dừng
trước prepare, không đổi port hoặc dùng/dừng broker có sẵn. Read-only ancestry xác
nhận holder là Windows Service `RabbitMQ` (`erl.exe`→`erlsrv.exe`). User tiếp tục
“Duyệt dừng tạm”, nhưng lệnh Stop-Service bị classifier chặn trước thực thi vì cần
xác nhận nêu đầy đủ service; read-only sau đó vẫn Running/listen5672. Không retry
bằng công cụ/phiên khác; chưa tạo fixture. Dừng broker sẽ gián đoạn ứng dụng local
đang dùng nó, không được coi duyệt image là quyền đổi cấu hình/port. Harness prepare/run/cleanup, physical routing, ACL, snapshot,
probe race và Saga **chưa chạy/chưa được chứng minh**. T1–T5 và facade/controller
chưa triển khai; không dùng mock hoặc full fast suite thay cho integration proof.
T6/T7 config tests đạt4/4; fast suite hiện tại đạt227/227, không fail/error/skip;
Lần verify trước exit1 do SpotBugs báo suppression EI_EXPOSE_REP2 trên constructor
health là thừa. User “Duyệt delta M9” ngày27/11/2026; đã bỏ đúng annotation/import,
không đổi constructor/logic. Full `mvn -f services/ticket-service/pom.xml -B -ntp verify`
sau M9 (JDK21) exit0/BUILD SUCCESS:227tests/0fail/0error/0skip, Spotless119files sạch,
SpotBugs0finding/0error (log local ignored `target/ticket-verify-m9.log`).
Manifest-only đạt profile1/1/surge/dynamic placement và writer readiness.
Chưa deploy/activate reader, chưa đo freshness15s hoặc traffic
continuity trong CD; fixture không phải quyền GRANT/deploy production.

## Fixture script CD Ticket — local, không cluster

Từ repo root; fake kubectl/Eureka chỉ ghi temp directory của test. Ticket fixture
nạp manifest thật và gọi validator nhúng trong deploy script, không dùng bản sao
validator. QR key-ring/credential đều synthetic. Các lệnh này không chạy Docker:

```powershell
python .github/scripts/test-k8s-deploy.py --ticket-only
```

```powershell
python .github/scripts/test-k8s-deploy.py
```

```powershell
python .github/scripts/test-k8s-rollout-hooks.py --manifests-only
```

```powershell
bash -n deploy/scripts/deploy-k8s-service.sh
```

RED đầu: bật reader không baseline vẫn `DEPLOY_OK`; fixture thất bại đúng missing
guard. Targeted cuối `--ticket-only` đã exit0: recovery-1/no-PDB, source guards,
semantic QR/business baseline, final HPA drift và restore pointers đạt. Source
script/fixture khớp hash freeze. Full `python .github/scripts/test-k8s-deploy.py` sau
freeze cũng exit0:6nhóm K8s/Payment, Frontend, Assistant, Booking, Event và Ticket đều
đạt. `bash -n`/embedded Python syntax/manifest-only/diff-check đạt. Đây là fake
API/registry/semantic checks, không chứng minh traffic continuity/cluster hoặc
physical standby/Saga; toàn bộ Ticket task vẫn chưa hoàn tất.
Nhánh hook mặc định không có `--manifests-only` còn build/chạy runtime images khác;
phê duyệt PostgreSQL/RabbitMQ fixture không tự cấp quyền chạy các image đó.
