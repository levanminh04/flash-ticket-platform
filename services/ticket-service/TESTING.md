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

## Trạng thái lịch sử — 28/11/2026, 03:35Z

- **Production:** writer-only, reader **OFF** sau đợt nghiệm thu BUYER; live/protected
  env false, GitHub Secret `ENV_TICKET_SERVICE` đã đồng bộ false lúc03:25:51Z.
- **Runtime:** revision `1795764750-dcc822291127-180523`, 1 Ready/Available,
  restart0/HPA1/1/healthUP/EurekaUP; Pod trênserver-2, không oldPod/readerconnection.
- **BUYER:** đã có tài khoản test và đăng nhập đúng Keycloak production; writer GET
  hai order/vé200/counts1+2, unauth401/missing404. Reader-enabled12GET200/bodyparity.
  Không còn thiếu tài khoản; không ghi credential/token/ID nghiệp vụ vào hồ sơ.
- **Chưa đạt:** proof theo từng request về physical reader + WAL→replay→response15s;
  đợt kiểm tiếp gặp timeout10s. Standby có counter đọc nghiệp vụ tích lũy, nhưng
  sampling chưa gắn được với từngGET; không kết luận reader không hoạt động.
- **Ngoài Ticket:** frontend từng0Ready/public503 lúc03:30Z, tự trở lại1Ready/public200
  lúc03:35Z; chưa xác định liên hệ với timeout, không sửa/restartfrontend.
- **Gate:** chưa nghiệm thu15s=>OFF/NO-GO. **Toàn bộ plan chưa hoàn tất**; không dùng
  latency/health/JDBC hoặc dữ liệu cũ khớp nhau thay prooffreshness.
- **Scope:** không business/QR/port/HBAchange, không tạo fixture hoặc chạy localtests;
  khôngcommit/push hồ sơ. Các mục bên dưới là lịch sử theo mốc.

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

## Baseline production writer-only — triển khai thành công 27/11/2026

Sau delta M24, commit `d3c2f5942bb91eb03c5e4b98cf355659b79a954d` được push riêng Ticket.
[CD45939455894](https://github.com/levanminh04/flash-ticket-platform/actions/runs/45939455894)
xác nhận đúng SHA, verify/publish/deploy chỉ Ticket đều success. CI22PostgreSQL IT
và227fast tests đạt0fail/error/skip; Spotless120filesclean, SpotBugs0finding/0error.
Không chạy localtests sau user pivot, không merge main/deploy Event hoặc Payment.

Image digest: `sha256:aef1e003982bbbc34ade2dab30f9a77f3f89fc0ebc5dafbabd3abdb4057ade46`.
Revision: `1795753480-d3c2f5942bb9-4078536`.
Previous rollback: `1795712044-1cca546c5d29-3063685`.

SSH qua ft84/contextdefault/namespaceflash-ticket sau CD xác minh:
- Một non-terminating Ticket Pod Ready/Available, restart0, scheduler đặt server-1
  (ft70); không pinningnode, required hostname anti-affinity đúngTicket/namespace.
- HPAmin=max1/current1; rolling0unavailable/1surge, minReady75s, grace180s; khôngPDBTicket.
- Readiness/livenessHTTP trảUP; groupreadiness gồmreadinessState+db(writer),
  liveness chỉlivenessState. LiveSecret và snapshots đều reader=false.
- Eureka xác minh đúng currentUID/IP/port8084/statusUP tại toàn bộ1registry đang có.
- Current/previous đủ6snapshotfiles; imagepointerkhớp; QRring source/current/previous
  semantic bằng nhau, không đổi key. Rollback chưa cần thực thi.

Đây là baselinewriter-only đã chạy production, **chưa bật đọc phụ**. Không GRANT,
không provision ticket_reader hoặc cập nhật secretreader, không marker/business
fixture/faultdrill lênprod. Chưa chứng minh horizon15s, trafficzero-error khi CD,
physicalreadrouting hoặc SagaE2E;22PGtests không phải các physicalT1–T5 chưa viết.
LocalRabbitMQWindows vẫn giữ nguyên; không tạoDockerfixture từ các approval cũ.

## Reader activation — lịch sử gate TLS ban đầu

User “Duyệt reader Ticket” cho preflight84/70, dedicated login/ACL2tables,
protectedsecret vàactivationlist. Primary metadata đạt recovery=false/ssl=on,
standby ft70 streaming/quorum/replaygap0; role ticket_reader chưa tồn tại. Hai bảng
đúngticket_owner/noRLS, PUBLIC không schemaUSAGE/tableSELECT. Standby SQL qua
admin local xác minh recovery=true,ssl=on,listen*,replaynotpaused. Chưa businessreads.

Probe theo ngoại lệ `sslmode=require` (khôngverifyCA/hostname) bị tool chặn trước
execution; không đổi công cụ để vượt. Saferprobe xác minh certificate mặc định
exit2/verifycode20: chain chưa được defaulttrust xác minh. Không cài CA/đổiTLSserver.
Chưa chạy script provision, chưa tạo role/password/ACL/env/secret hoặc bật reader;
production giữ writer-onlybaseline. Cần xác nhận rõ ngoại lệTLSrequire đúng
PostgreSQL ticket_db trên ft70 trước khi tiếp tục phần phụ thuộc.

## Reader activation — checkpoint sau duyệt TLS, 27/11/2026

User đã “Duyệt TLS require”: probe từ ft84 và ft70 tới standby thương lượng
TLS1.3, không verify CA/hostname theo ngoại lệ đã duyệt. Không cài CA hoặc đổi TLS
server. Probe xuất phát từ ft26 bị công cụ chặn trước thực thi; chưa kiểm được
đường mạng từ node ứng viên này, không đổi placement hoặc công cụ để né gate.

Provisioning trên ft84 dừng hai lần trước khi tạo credential/role/ACL hoặc sửa env:
- Lần đầu `PermissionError` khi tạo thư mục bảo vệ. Sau kiểm quyền, đã tạo riêng
  `/opt/flash-ticket-app/secrets/ticket-reader` với owner/group ubuntu, mode700;
  không đổi parent hoặc thư mục QR.
- Lần tiếp theo `AssertionError: BASELINE_CHANGED` ngay guard đầu vì main CD đã
  thay revision. Truy vấn sau lỗi xác minh `ticket_reader` vẫn chưa tồn tại.
  Không cập nhật env, K8s Secret, GitHub Secret hoặc bật reader.

Source `origin/main` tại `dcc82229112737305317b3d199881ae4e085a00f` là merge PR
[levanminh04/flash-ticket-platform#56](https://github.com/levanminh04/flash-ticket-platform/pull/56).
Đối chiếu với d3c2f59 không có delta ở source Ticket, manifests Ticket, shared
deploy script hoặc env template Ticket. Trong
[CD45940354401](https://github.com/levanminh04/flash-ticket-platform/actions/runs/45940354401),
ba job Ticket verify/publish/deploy đã success; toàn workflow còn in_progress
ở lần đọc, không kết luận trạng thái các service khác.

SSH ft84 đã xác minh baseline mới:
- Current `1795754705-dcc822291127-4113930`; previous là baseline d3c2f59.
- Image `sha256:7a7d5515628757ddba0d0bf20e5d915888b6e224b0dc08638028c6df26cf38d3`.
- Ready=Available=1, release annotation đúng current; snapshot đủ6files, readerfalse.
- Snapshot ConfigMap/HPA và QR data khớp baseline d3c2f59; không in giá trị secret.

Lượt kiểm cuối ft84 nhằm xác nhận role/directory/env/liveSecret bị classifier
ProductionReads chặn trước execution; **không có bằng chứng mới từ lượt này**,
chưa xác nhận directory rỗng hoặc liveSecret của revision mới bằng lượt kiểm đó.
Không retry hoặc đổi baseline constant trong script để chạy provisioning lại.
**Activation chưa hoàn tất**: role/ACL replay, credential/secret sync và reader
runtime chưa thực hiện; freshness15s/physical routing/Saga vẫn chưa chứng minh.
Chỉ cập nhật hồ sơ local, không chạy local tests, commit/push hoặc deploy thêm.

## Retry sau duyệt ft84/ft26 TLS — 27/11/2026

User xác nhận “Duyệt ft84/ft26 TLS”; probe SSH từ đúng hai host tới PostgreSQL
ft70:5432 đã đạt TLS1.3. Lượt đọc metadata standby trực tiếp trên ft70 ban đầu
bị gián đoạn bởi classifier timeout; sau “Try again”, công cụ từ chối Production
Reads vì cần xác nhận nêu ft70. Không thực thi phần bị chặn, không truy vấn thay
qua host hoặc phiên khác.

Preflight chỉ ft84 được phép chạy, guard đầu báo `BASELINE_CHANGED` trước mutation.
Đọc state sau đó xác nhận current mới `1795764750-dcc822291127-180523`, previous
`1795754705-dcc822291127-4113930`; image
`sha256:f12713240e704b400facb74cc1b5ac472154b1b3bfdb46afe8cbdefe94af579e`.
Deployment Ready=Available=1, annotation release khớp current; không maintenance.
Thư mục reader vẫn rỗng và role ticket_reader count0.

Đối chiếu hai snapshot trên ft84: Deployment/ConfigMap/HPA/envSecret/QRSecret bằng
nhau ngoài image/release; live envSecret và QRSecret khớp snapshot writer-only.
Metadata primary xác nhận recovery=false, ssl=on, standby streaming/replaygap0
ở thời điểm lấy mẫu; cả3node Ready/no-cordon/no-taint. Đây là quan sát từ primary,
không thay kiểm recovery/replay/ACL trực tiếp tại standby hoặc chứng minh capacity.
Remote release deploy script SHA256 khớp checkpoint Ticket đã kiểm
`2fdd1dd7b094a69febb8f1f4cadb9790b366022aa31ceae4ec6127eaac5dc9e3`.
Chưa đối chiếu provenance image mới với CI; chưa đổi expected baseline trong script.

Không tạo role/GRANT/credential, không sửa env/secret, không rollout hoặc kích hoạt
reader trong lượt retry này. Còn gate đọc metadata PostgreSQL ticket_db trên ft70
bằng SSH/sudo Docker có sẵn; tiếp tục giữ reader OFF.

## Sau duyệt đọc PG ft70 — 27/11/2026

User “Duyệt đọc PG ft70”: SSH đúng ft70, sudo Docker/psql metadata đạt recovery=true,
ssl=on, replay=not paused và ticket_reader count0. ft84 xác minh current vẫn
`1795764750-dcc822291127-180523`, thư mục reader rỗng, snapshot readerfalse.
Capacity requests tại mẫu: ft84 CPU875m/memory2476Mi; server-1 CPU0/memory0;
server-2 CPU500m/memory1664Mi. Đây là snapshot, không cam kết capacity sau này.

Đã xác minh run45940354401 attempt2/head dcc8222: Ticket verify/publish/deploy
success, publish log có đúng digest f1271324… đang chạy; toàn workflow failure
không được báo là toàn bộ CD thành công. Remote script và4manifest/template
Ticket SHA256 khớp bytes Git exact dcc8222.

Operational script local ignored được cập nhật expected baseline mới đã đối chiếu,
thêm cùng flock deploy.lock của CD và kiểm live envSecret khớp baseline, directory
reader rỗng trước mutation. Invocation thực tế:

```text
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=15 ft84 python3 - < services/ticket-service/target/provision-ticket-reader.py
```

Đây là bản ghi command đã yêu cầu bằng Git Bash, không phải recipe chạy lại. Công cụ từ chối Remote Shell Writes **trước execution**:
cần xác nhận ghi ft84 cho CREATE ROLE/GRANT/protected env. Chưa tạo credential,
role/ACL, env/K8sSecret/GitHubSecret hoặc rollout. Không retry qua công cụ/peer.
Reader vẫn OFF; task chưa hoàn tất.

## Sau duyệt ghi Ticket ft84 — 27/11/2026, reader chưa kích hoạt

User “Duyệt ghi Ticket ft84” cho provisioning role/ACL/protected env và phần secret/
rollout Ticket đã trình. Guard baseline/current/liveSecret/directory trước mutation
đạt. Đã chạy bằng Git Bash:

```text
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=15 ft84 python3 - < services/ticket-service/target/provision-ticket-reader.py
```

Script giữ cùng global deploy.lock với CD, exit0 lúc13:36:53Z:
- CREATE ROLE ticket_reader LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE
  NOREPLICATION NOBYPASSRLS; không membership ticket_owner.
- CONNECT ticket_db, USAGE ticket_schema, SELECT tbl_issuances/tbl_tickets;
  default_transaction_read_only=on. Một DB transaction, không business-row writes.
- Credential sinh trên server, env readerfalse và reader.pgpass mode600 trong
  directory700. Backup `writer-env-before-reader-20261127T133653Z` mode600.
- ACL commit LSN `0/3D6C02B8`; không in password/env/keyring.

SSH ft70/sudo Docker/psql kiểm metadata xác minh replay đã vượt commit LSN,
recoverytrue/notpaused; role flags đúng, membership0, schemaCREATEfalse, đúng2table
cóSELECT, khôngDML/ownership/SELECTtablekhác hoặc sequenceUSAGE/UPDATE. Lượt ACL
query đầu exit3/SQLSTATE42809 do hàm has_sequence_privilege được đánh giá trên
non-sequence; query metadata sửa bằng CASE theo relkind rồi trả count0. Không đổi
ACL hoặc business để query kiểm qua.

Reader TCP login từ ft84 bằng psql trong container PostgreSQL có sẵn: credential
nạp từ protected pgpass vào file tạm600, trap xóa sau command; không password trên
CLI/env, không in secret hoặc business rows. **Login thất bại** do PostgreSQL
ft70 `pg_hba.conf rejects connection` cho ticket_reader/ticket_db từ ft84, SSL.
Chưa chạy tới SELECT zero-row/REPEATABLE READ trong probe này.

Metadata HBA ft70 cho thấy chỉ2allow hostssl booking_db/booking_admin từft84/ft26,
sau đó line4 `host all all all reject`; đây là root cause chặn reader Ticket.
HBA đang dùng `/run/postgres-reader-tls/pg_hba.conf`, bind read-only từ host
`/var/lib/flash-ticket-ft70-reader-tls-staging/config.dlA43oBK/listener/pg_hba.conf`.
Không sửa HBA, TLS/listener, restart/reload hoặc nhờ peer làm thay. Muốn đi tiếp
cần duyệt riêng allow hostssl SCRAM cho ticket_db/ticket_reader từ node hợp lệ,
giữ nguyên Booking/replication/deny và backup/reload/no-restart/rollback.

Đã yêu cầu đồng bộ protected env readerfalse qua SSH pipe trong memory tới
`gh secret set ENV_TICKET_SERVICE --repo levanminh04/flash-ticket-platform`;
công cụ từ chối Secret-Store Writes trước execution, cần xác nhận đúng secret/
repository. **GitHub Secret chưa được cập nhật**, không file secret local.

Kiểm cuối13:43Z trên ft84 đạt: current vẫn1795764750-dcc822291127-180523,
Ready=Available1, protected env readerfalse/non-readerlines bằng backup/modes600;
live envSecret và QRSecret bằng baseline. Không rollout/K8sSecret update/activation.
Role đã tạo được giữ ở trạng thái chuẩn bị, không chạy lại provisioning/rotate.
Chưa chứng minh reader business routing/freshness15s/Saga; plan chưa hoàn tất.

## Sau duyệt HBA + GH Secret — 27/11/2026

User “Duyệt HBA + GH Secret”: precheck HBA/currentbaseline đạt. Đã chạy bằng Git Bash:

```text
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=15 ft70 sudo -n python3 - < services/ticket-service/target/update-ticket-reader-hba.py
```

15:53:47Z exit0: backup HBA `pg_hba.conf.before-ticket-20261127T155347Z` mode600;
thêm3hostssl SCRAM cho đúngticket_db/ticket_reader, source node172.31.41.236/32,
172.31.43.219/32,172.31.44.164/32 trước reject-all. In-place write giữ inode/owner/
mode do HBA là filebind; pg_hba_file_rules hợp lệ, trừ3rulemới thì bằng toàn bộ
rulecũ. pg_reload_conf=true, container StartedAt không đổi, standby recoverytrue/
notpaused. Không restart/đổiTLS/Booking/replication hoặc mởCIDR rộng.

Readerlogin từft84 sauHBA đãPASS TLS/readOnly/REPEATABLE_READ/healthSQL thật và
SELECTzero-row2table; elapsed170ms tại mẫu, không đọc businessrows hoặc chứngminh
freshness15s đầu-cuối.

GitHub Secret ENV_TICKET_SERVICE tại levanminh04/flash-ticket-platform đã được
đồng bộfalse15:55:34Z rồitrue15:57:57Z sauchuẩnbịprotectedenvtrue. ChỉpipeSSH/inmemory
vào ghsecretset, khôngsecretstdout/localfile. Có protectedbackup reader-env-before-
activation và activation-baseline đểrollback, không đổi8keysngoàireader.

Lệnh rollout dưới bị classifier ProductionDeploy từ chối trước execution:

```text
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=15 ft84 python3 - < services/ticket-service/target/activate-ticket-reader.py
```

Chưa deploy/restart/activation hoặc observation thread nào chạy, logfileactivation
chưa tồn tại. Lượt command ghsecretset đưaGHflag vềfalse cũng bị classifier chặn
trước execution, yêu cầuuserghi đủtênsecret/repository. Khôngretry/đổitool/nhờpeer.

**Trạng thái16:03Z:** đã khôi phục riêng protectedenvft84 vềfalse từbackup, live
K8sSecretflagfalse/Ready=Available1/current1795764750-dcc822291127-180523khôngđổi.
**GitHub Secret vẫn ở giá trị cập nhật true cuối cùng, chưa khôi phục false**;
CDTicket tiếp theo có thể đưa flagtrue trở lại. Đã báo user và phối hợp Payment
khôngdispatchTicket. Đây là config-source mismatch cần giải quyết, không báođồngbộ
hoàn tất hoặc planxong. Chờduyệtriêng rolloutproductionft84 và ghiENV_TICKET_SERVICE
đúngrepo, gồmkhôiphụcfalsekhibịchặn/lỗi. Khôngfixturelocal/prod/Gitcommit/push.

## Quyền rollout và preview — 27/11/2026

User chọn **“Rollout và đồng bộ”** trong dialog ghi rõproductionft84 và secret
ENV_TICKET_SERVICE/repositorylevanminh04/flash-ticket-platform, gồm bậttrue/restorefalse
khibịchặn/lỗi. Đã chuẩn bị lại protectedenvtrue từbackupfalse, syncGHtrue exit0
lúc16:05Z, không đổi credential/businessconfig. Gate rollout kếtiếp yêu cầu preview.

Kubernetes `kubectl apply --dry-run=server` cho candidate Secret/Deployment/ConfigMap/
HPA/QRSecret đều exit0; giữimagef1271324…, chỉ8readerkeys/releaseannotation/explicit
nodeAffinitynull effective, khôngpersistcluster/cậpnhậtpointer. Preview không in
secretvalues và xácnhậnbusiness/QR/ConfigMap/HPAkhôngđổi. Công cụ vẫn chặn BlindApply;
không đổi công cụ. User chọn **“Duyệt apply Ticket”** trong dialog cho phép đúng
1lầnrolloutft84, bỏ yêu cầupreviewbổsung, giữsameimage/writerrollback/runtimechecks.
Sau đó commandactivate-ticket-reader.pyđã được chấp nhận chạy nền, taskbqmka43ey;
đang chờexit/evidence, **chưa kết luận rollout hoặc reader runtime thành công**.
Không tự khởi chạy rollout khác hoặc chạy lại nếu lỗi.

## Rollout thực tế, NAT và gate freshness — 27/11/2026

Lệnh activation taskbqmka43ey exit0: `DEPLOY_OK ticket-service
1795795784-dcc822291127-1067131`, previous/writer-baseline
1795764750-dcc822291127-180523, cùngimagef1271324….
Trong51mẫu/2s, minAvailable1/minHealthyReadyPods1, healthHTTP85ok/0fail,
observationErrors0. Đây là healthsampling, không bằng chứng zero-errorGateway
hoặc worker/businessoverlap. Postcheck live/env/snapshottrue, non-readersecret/QR
bằngbaseline, Podticket-service-54fbbddf9d-qc8xk trênserver-1/IP10.42.1.43,
Ready/Available1/restart0/HPA1/1/noPDB/anti-affinity/readiness/liveness/EurekaUP.

Postcheck đầu readerConnections0 nên **không nghiệm thu reader từ readinessUP**.
SanitizedPGlogs có114HBArejects cho source172.18.0.1, khôngpasswordauthfailure.
Dockerinspect xácminhstandbygateway172.18.0.1/address172.18.0.2: Podcùngft70 bịNAT,
không dùngsourceprivateIPnode. User chọn **“Duyệt NAT /32”** cho đúng1rule
hostssl ticket_db ticket_reader 172.18.0.1/32 scram-sha-256; đãbackup600
pg_hba.conf.before-ticket-nat-20261127T161733Z, giữinode và toànrulecũ, reload
khôngrestart/khôngrolloutapp lầnnữa. Postcheck16:18Z readerConnections1,
applicationNamePostgreSQLJDBCDriver/sourceNAT/sslAlltrue/healthProbeConnections1;
recoverytrue/notpaused/HBAerrors0. KhôngcònoldPodterminating; hạtầngreaderđạt.

User chọn **“Duyệt test BUYER”**, cho phép tìm tài khoản test ở .env,
services/ticket-service/.env, services/booking-service/.env. Lượt tìm key banđầu
bị CredentialExploration chặn trước approval, không bypass; sauapproval tìm chỉ
keynames: khôngtài khoảnBUYERứngdụng, chỉcredentialhạtầng. Không dùngbootstrap/
DB/mail/brokeraccount hoặcPostmanexport đểthay; chưalogin/gọiGETbusiness.

**Gate §7 spec: chưa chứng minh freshness15s => OFF/NO-GO.** Chưa effective-tail/
cancellation/end-to-end APIproof; readerconnection/170msmetadata khôngthaybằngchứngnày.
LầnchuẩnbịOFFđầu dừng `BlockingIOError` vìglobaldeploy.lockbận, chưađổiflag; chờlock
thayvìphálock/dừngjobkhác. Sauđó protectedenv và GHENV_TICKET_SERVICE đãsyncFALSE
lúc16:22Z. Preview writerrollback5resourcesserverdryrun đạt, chưapersistcluster.
Rollback bị toolchặn vìboundaryNATkhôngrolloutappnữa; user chọn riêng
**“Duyệt rollback ft84”** choexactsnapshot1795764750-dcc822291127-180523.
Taskrollbackb22z6yg2iđãchạynền, đangchờexit/postcheck; khôngchạylạireader.

Role/ACL4HBAallowexact(nodeIPs+NAT) được giữchuẩnbị; noTLSweaken/port/topology/
businesswrites. NghiệmthuGET/routing/freshness15svẫnPENDING, khôngbáoplancomplete.

## CD đồng thời sau rollback — 27/11/2026

Rollback `b22z6yg2i` exit0, `DEPLOY_OK` writer-only baseline
`1795764750-dcc822291127-180523`; current/previous đều baseline tại lúc command
kết thúc. Postcheck tiếp theo không đạt vì một CD khác đã ghi lại env/live readertrue.
Không dùng exit0 rollback để kết luận runtime cuối còn OFF.

Đọc state16:30Z thấy revision `1795796882-4d572255879c-1103969`, envmtime16:26:47Z,
live/snapshottrue và1PodReady. Đối chiếu:
- Main `4d572255879ca65f5e1a0609a26c9e50a85a362a` là merge
  [levanminh04/flash-ticket-platform#58](https://github.com/levanminh04/flash-ticket-platform/pull/58).
- [CD46032374296](https://github.com/levanminh04/flash-ticket-platform/actions/runs/46032374296)
  bắt đầu16:17:40Z, Ticket verify/publish skipped, deploy completed success16:29:52Z.
- Ticket source/manifests/template không delta so với dcc8222; cùngimagef1271324…,
  writer-baseline/previous vẫn1795764750…, ConfigMap/HPA/QRsnapshot khớpwriter.
- Lần syncGHfalse16:22Z không ngăn job đãqueue dùng env đã nhận trước đó. Không
  sửa/hủy workflow hoặc dùng release mới làm bằng chứng nghiệm thu15s.

User chọn **“Khôi phục OFF”** sau khi được trình CD đồng thời và exactbaseline:
đã giữ deploy.lock, chuẩn bị lại envfalse, resync đúngGHsecretfalse, serverdryrun
5resources đạt. Một lần recoveryrollback mới task`bdweoy2zy` được chạy, logprotected
`concurrent-cd-recovery-rollback.log`; đang chờexit/finalpostcheck. Không tựretry
reader hoặc can thiệp Payment/Event. Applicationbusiness/listeners/workers hashes
vẫn khớp baseline; không chạy localtests hoặc commit/push.

## Kết quả phục hồi cuối — 27/11/2026, 16:37Z

Recovery task`bdweoy2zy` exit0/DEPLOY_OK writerbaseline1795764750-dcc822291127-180523.
Nativekubectlwait chờ Pod cũ kết thúc, finalcheck task`bokuafp3p` exit0:
- Current/previous đều writerbaseline, imagepointer và sameimagef1271324… khớp.
- Live envSecret bằng snapshotfalse; protectedenvfalse; GitHub Secret đãsetfalse
  thành công16:32:49Z, chỉ kiểm metadata timestamp sau ghi, không đọc lại secretvalue.
- QR nguồn/live/snapshot không đổi; businesssecret bằng snapshotwriter.
- Podticket-service-9549c8f-r7vxt/server-2/10.42.2.52, 1Ready/Available/restart0,
  HPA1/1/placementđộng, readiness/livenessUP và EurekacurrentUID/IP/UP khớp.
- TerminatingPods0; ft70 pg_stat_activity ticket_reader count0, standbyrecoverytrue/
  replaynotpaused. Role/HBA đã chuẩn bị được giữ nguyên, khôngrotatecredential.

Không còn rollout do phiên này chạy hoặc config-source mismatch đã biết tại mốc
kiểm cuối. Không claim đã chặn mọi CD tương lai; CD đồng thời phải recheck nguồnflag
vàbaseline. Task còn PENDING nghiệmthuAPI/business/freshness15s; localphysicalT1–T5/
fullhook/BrokerIT không chạy theo userpivot, không báo các phần đó PASS.
Bằng chứng healthsampling không thay cho Gatewaytraffic/worker-overlap/zero-error.
Hồ sơ local chưacommit/push; không tiết lộ token/password/QR hoặc businessrows.

## Nghiệm thu BUYER có dữ liệu sẵn — 28/11/2026

User cấp tài khoản test BUYER trực tiếp; chỉ dùng form Keycloak production của
ứng dụng, không ghi email/password/token hoặc ID order/vé vào hồ sơ. Runtime
recheck03:05Z vẫnwriterbaseline1795764750-dcc822291127-180523/readerfalse/Ready1.
Đăng nhập qua UI thành công, roleBUYER vàGETorders200; trangđầu10orders/trong45,
có2COMPLETED. Chọn2ordercủaBUYERhiệncó, khôngtạo/chỉnh dữliệu:
- Writer GETtickets2/2HTTP200, counts1và2khớpquantityorder, uniqueIDs, khôngQR/cipher
  responsefield. Elapsed1291msvà270ms là mẫu response, khôngdatafreshness.
- KhôngBearer=>401; randommissingorder=>404. Chưa cóforeignorderfixture nênkhông
  suy404missing làproofownershiptoànbộ.

User chọn **“Duyệt nghiệm thu reader”**: chophép một rolloutTicketft84+cậpnhật
ENV_TICKET_SERVICE repoexact, sau serverdryrun, và rollback/OFFnếukhôngđạt.
Serverdryrun5resourcesPASS,8readerkeysonly/sameimage/QRbusinessunchanged;
env/GHsyncTRUE, activationtaskb7ngqldx1exit0/current1795835828-dcc822291127-2215543,
previouswriterbaselinecũ/imagef1271324…. Healthsampling44mẫu/minAvailable1/
minHealthy1/77HTTPok/0fail/0observationerrors. Pod6bd58f96c9-t9p2l trênft84,
ReadyAvailable1/restart0/HPA1/1/healthEurekaUP; business/QRsnapshotunchanged.

Trong reader-enabledphase,12GETticketsHTTP200/bodybằngwriterbaseline,latency255–1240ms.
Đây là parity/availability, **chưa chứng minh các GETđó dùngreader**. Không expose
actuatormetrics, không tựmởendpoint/chỉnhJava/GUClogging/ACL/faultđểtạoproof.
Boundedread-onlypg_stat_activitysamplewindow300mẫu100ms chỉ thấyhealthqueries281,
ticket/issuanceSQLsamples0. Window2000mẫu10ms córecovery/notpaused/caughtupalltrue,
health1997/maximumreaderconnections2, businessSQL/COMMITsamples0. Naturalwriter
flushLSN0/3D9DB7B8đãreplaytrướcwindow; chưa chứngminh snapshotGETthuộcreader hoặc
commit→replay→responsehorizon15s. Khôngtạomarkerbusiness đểbù.

NhómGETsau bịTimeoutError10s, dừngkhônglặpđểtestqua. Kiểmtiếp Ticketreadiness200UP,
khôngcácSQLtimeout/HBA/passworderrorcategory trong500applogrows5phútđượcquét;
exactwriterhealthSQLasconfiguredticket_ownerđạt. Access tokenđãhếthạnởlượtkiểm
sau; **chưa xácđịnh nguyênnhân timeout**, khôngquykếtDB/Authchỉtừbằngchứngnày.
DiagnosticsPlaywrighttrảrawrequestheaderởlỗitimeout; khôngcopyheader/tokenvàohồsơ,
khônglưufilecredential. CácprobeAPItiếptheo phảicatch/sanitizeerror,giới hạnđầu ra.

Nghiệmthuphysicalrouting/freshness15schưađạt=>ápdụnggateOFF. Serverdryrunwriter
rollback5resourcesđạt; protectedenvfalsevàGHsecretfalseđãsync03:26Z. Rollback
bi5lrnwy4đãchạynền trongphạmviđợtduyệt; đangchờexit/finalruntimecheck,khôngbáo
readerOFFruntimechỉtừenvfalsehoặcđánhdấutoànplanhoàntất. Khônglocaltests/business
writes/QR/check-in/redelivery/port/HBAchangestrongđợtnày.

## Kết quả cuối đợt BUYER — 28/11/2026, 03:35Z

Rollbackbi5lrnwy4exit0/DEPLOY_OKwriterbaseline; finalwait/postcheckbo35vxdprexit0
lúc03:29:36Z. Current/previous1795764750-dcc822291127-180523, sameimagef1271324…;
live/protectedenvfalse, GHsecretfalseđãsync03:25:51Z. Pod9549c8f-twwzx/server-2/
10.42.2.55, ReadyAvailable1/restart0/HPA1/1, healthEurekaUP/QRbusinessunchanged,
terminating0/readerconnections0/standbyreplayrunning. Role/HBAgiữchuẩnbị; không
chạm các rule Event mới hoặc dùng toànbackupHBA cũ.

Finalbrowserreload để refreshBUYERsession gặpHTTP503/trangroot;03:30Zboundary
read-only: frontend0Ready/0Available/internalunreachable/publicroot503,
api-gateway1Ready/internal+publicGETordersnoBearer401,Ticket1Ready.03:35Zfrontend
1Ready/1Available/publicroot200 mà không cófrontendmutationtừphiênnày. Khôngquy
nguyênnhân503/timeoutchoriêngreader; chưarootcause, khôngtựsửaservicekhác.

Cumulativepg_stat_user_tablesft70: tbl_issuances indexScans13/indexRowsFetched13;
tbl_tickets seqScans39/seqRowsRead1209. **Có bằng chứng standby đã đọc bảng nghiệp
vụ**, phù hợp13calls×3ticketsqueries, nhưngkhôngcócounterbaseline/timeboundsnên
chưaattributetừngGET/đo15s. Sampling0businessSQL không chứngminhkhôngroutingreader.
Đợt kiểm sau cần đo before/after/tablecounter hoặc quan sát nguồn theo request
cùng timing envelope; không tựmởSQLlog/metrics/attachagent để bù bằngchứng.

Đã xóa context private của probe trong browserprocess và logout phiên test qua
Keycloak chínhthức. Khônglưupassword/tokenvàofile/rule/repo, khôngcopyrawtimeout
header vào tài liệu. Không tạo order/pay/QR/check-in/redelivery hoặc dữ liệu test.
**Kết luận:** writer/APIparityđạt trongcácmẫu; readerfreshness15s/timeoutrootcause
chưa nghiệmthu, readerOFF và planPENDING. Không yêu cầu lại tài khoản vìđãcó.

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
