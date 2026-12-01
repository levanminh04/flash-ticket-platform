# Eight workers — ADMITTED / VERIFIED

**Cập nhật GHCR 30/11:** digest frontend đã publish và kiểm download/hash toàn bộ blob + Docker pull thành công. Ngoại lệ thiếu registry trong các checkpoint lịch sử bên dưới đã được giải quyết; xem [bằng chứng GHCR](2026-11-30-frontend-ghcr.md).

**Kết quả cuối:** admission2026-11-29T23:51:46Z; post-check2026-11-29T23:52:18Z (30/11 theo giờ Việt Nam). Tám worker Ready/schedulable/applicationpool, không còn validation taint ở config/API, k3s-agent active, metrics đủ, không pressure. Diagnostic task đã dọn sạch;10workload/HPA/services và ConfigMap ứng dụng giữ baseline đã kiểm. Frontend được phân phối offline; GHCR vẫn thiếu digest đó.

| Worker | Private IP | Account |
|---|---|---|
| ft12 | 10.90.1.11 | 598597900865 |
| ft243 | 10.90.1.12 | 598597900865 |
| ft7 | 10.90.1.13 | 598597900865 |
| ft126 | 10.90.1.14 | 598597900865 |
| ft197 | 10.100.1.11 | 517820486461 |
| ft254 | 10.100.1.12 | 517820486461 |
| ft205 | 10.100.1.13 | 517820486461 |
| ft183 | 10.100.1.14 | 517820486461 |

Mỗi máy2vCPU/8GiB/20GiBgp3, tổng mới16vCPU/64GiB RAM. Không tăng replica/HPA hoặc ép ứng dụng chuyển node. Các checkpoint sau được giữ để kiểm toán.

## Verified results

- Network task btne8k4h3 exit0: 104/104 ordered Pod network paths (65536 bytes), DNS/Service checks PASS across eight new workers and three old nodes. NodeUID bindings in main-2 workspace network-checks.json.
- Auth retry bfx79z08y exit1: all eight nodes primary PostgreSQL/Mongo/Redis/Rabbit/Keycloak pass; all four replica DB checks fail SQLSTATE28000/HBA rejection. First auth parser also failed to parse JSON due to Pika warning; retry parser reads sanitized JSON line.
- Read-only ft176 docker mount inspection and SQL pg_hba_file_rules confirmed only old hosts and ft176 PodCIDR admitted; no new worker source rules.
- User explicitly approved “Cho phép HBA private”. apply-hba.py added exactly32 hostssl/scram-sha-256 rules: four existing DB/user pairs × hostIPs10.90.1.11–14/32 and10.100.1.11–14/32, before terminal reject. Preserved original rules/owner/mode. Host file /opt/flash-ticket-infra/postgres-standby/listener/pg_hba.conf, directory mounted read-only into replica container. Backup pg_hba.conf.before-main2-20261129T224905Z. pg_hba_file_rules error count0, pg_reload_conf=true, pg_is_in_recovery=true. No restart, role/password/TLS relaxation or application mutation.
- Auth task b81mjkg42 exit0 at2026-11-29T22:50:21.566267Z: eight Pods Succeeded,12/12 checks each (96/96). PostgreSQL read-only transaction SELECT1+recovery-role assertion/rollback/close for Booking/Payment/Event/Ticket on primary and replica; Mongo ping, Redis ping, Rabbit authenticated vhost connect/close, private Keycloak discovery/JWKS. Secret values never output. Artifacts auth-retry2-output.json and hba-apply-result.json in main-2 workspace.

## Actual commands

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/apply-hba.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/retry-auth-after-hba.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/run-image-check.py
```

Image task b6lnq9zjy exit1: five current application digest pulls/unpacks succeeded on ft12 (gateway/assistant/booking/discovery/event); frontend digest ghcr.io/levanminh04/flash-ticket-platform/frontend@sha256:7dcd0c1887d47576a1a0aad9d941dfa9d41f5e2866559356e84e47386de57502 fails resolve with registry NotFound. Expected non-executable /dev/null command prevents application entrypoint execution; pull failures are NOT PASS. Read-only Deployment jsonpath recheck still returns same frontend digest. Do not replace/publish/deploy frontend without approval. Other nodes/images not fully checked; no full-image/disk PASS.

## Offline frontend distribution diagnostics

The source ft0 local OCI manifest hashes to the exact requested frontend digest; config digest is `sha256:ef07dd7a6e77d4aab205f3dc6ab4f370b28b16a49de2ecb5cd5cad41472b8983`. This does not prove GHCR availability. The selected remediation streams the unchanged artifact privately over pinned SSH; no rebuild, publish or frontend rollout.

- `byf72islm` exit1: source export exit0, target import exit1, layer `bc1003776f2a4c6b666c599ee5e18cf6270b5825de8a6e19821c8966419091a1` short read (expected5253120, received5226496).
- `baucipwv9` exit1: ft12-only import `--local` still short read (received5246976); the import mode alone is not a fix.
- `bruupitf3` exit0: `--local` at both export and import succeeded on ft12, with exact frontend repoDigest/config verification.
- `bo9ve52ul` exit0: all eight workers now verified exact frontend repoDigest and config digest after private offline import. `frontend-distribution.json` records all8 PASS and registry_pull=false. This fixes offline distribution only, not GHCR publication.
- `bsiz9l2eo` exit0 at2026-11-29T23:36:55Z: 80/80 pull/unpack/runtime digest checks across10 live workload images×8workers; `/dev/null` expected StartError, business entrypoints not run. Frontend is explicitly offline, not registry pull proof.
- `b15x3ln2d` exit0: all runtime repoDigests present, k3s-agent active, validation taint still in config, root free14337290240–14563045376bytes across8nodes (>=4GiB).
- `b65wj2len` first network refresh exit1 with raw details not retained; no auth mutation occurred. Retry `bkb6ncccy` exit0: fresh104/104 network paths/DNS/Service and96/96 auth checks, auth final timestamp2026-11-29T23:39:43Z.
- Baseline check initially blocked on ticket readyReplicas2 during rollout; read-only `kubectl rollout status` succeeded. Follow-up found payment/ticket additive cache ConfigMap keys and private Redis172.31.41.236:6379, existing endpoints unchanged. Ruling: preserve other writer's cache changes, bind reviewed current ConfigMaps and image set, do not rollback. Final snapshot23:39:53Z:11nodes,8Ready/noPressure, old node UID/taints/cordon unchanged, HPA unchanged.
- Cleanup inventory initially failed because kubectl --raw and -o are mutually exclusive; fixed read-only metrics request, then11node metrics returned. Task-owned UID inventory saved; no delete in that step.
- Guard unittest7/7 and admission helper AST parse PASS. Admission attempt `bg5u5zx84` stopped before mutation due decode failure; corrected retry and final verification are recorded below.
- Read-only current baseline found only image changes for event/payment/ticket; replicas/readiness/HPA unchanged. Current image gate reads live workload digests; final snapshot must match that checked image set. No application rollback/mutation.
- Credit refresh 2026-11-29T23:18Z: main-2 FREE/ACTIVE actual140USD; friend FREE/ACTIVE184.767641USD. Using previously verified fixed unit rates, remaining estimate134.813USD/account through2026-12-11T00:00Z; margins5.187/49.955USD, excluding traffic/tax/delayed usage. Expected future40USD not counted.

## Cleanup / admission / final verification

`bg5u5zx84` exited1 at a read-only Deployment query because Windows CP1252 could not decode Unicode; no cleanup/config/API mutation had run. The helper was corrected to explicit UTF-8.

`b4f8iquke` exit0: held the real deployment lock; revalidated cluster/NodeUID/current workload+ConfigMap+HPA+service baseline, fresh network/auth/image/disk gates and metrics. Deleted only inventoried task resources with live owner/UID checks and API UID-precondition DeleteOptions; removed the task namespace (including its generated default CA/SA), auth initial/retry1/retry2/final Pods/ConfigMaps and failed pull Pod. No flash-ticket namespace/Secret/application resource deletion. No force-delete.

Per worker: root0600 backup `/etc/rancher/k3s/config.yaml.before-admission-main2-20261129`; atomically removed only `flash-ticket.io/worker-validation=pending:NoSchedule` from config, preserved other fields, no restart. JSON patch tested NodeUID/resourceVersion/old taints before removing only that exact taint from API. All8 audit rows and `admission.json` saved. Original ft84/ft176/ft0 UID/taints/cordon preserved.

`b53ta3g71` exit0: verified8Ready/schedulable/applicationpool/noPressure, no validation taint in config/API, all current runtime repoDigests present, agents active, root free14318247936–14543998976bytes (13.33–13.55GiB),10workloads/HPA/services stable, reviewed app ConfigMaps unchanged, diagnostic Pods absent. Local artifacts `verified-admitted.json`, `runtime-disk-admitted.json`.

Actual local commands, in order after image distribution (failed attempts retained in checkpoints):

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/distribute-frontend.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/run-image-check-v2.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/check-runtime-disk.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/refresh-network-auth.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/final-snapshot.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/inventory-cleanup.py
python -I -m unittest discover -s D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers -p test_guards.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/admit-workers.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/verify-admitted.py
```

## Limits / self-review

- Self-review by the author, no independent reviewer available; weaker than a fresh review. Checked scope/UID-safe cleanup/config backup/taint preservation/exact artifact/no secret logs and all gate artifacts. No production application test suite or load/HA/failover test run; these are infrastructure readiness gates, not application health certification.
- Frontend exact manifest is available in all8 local runtimes but missing from GHCR. New/rebuilt workers or image garbage collection may need the same offline distribution; do not interpret this as a registry fix. No image rebuild/rollback/publication performed.
- Budget is not a bill cap. Latest actual credits140/184.767641USD; estimate excludes traffic/tax/delayed usage. Main-2 margin remains thin. Deadline2026-12-11T00:00Z; no automatic stop/terminate schedule created.
- No workload restart/drain/scale, HPA change, old-node uncordon, control-plane/datastore/CNI/port change, key rotation, Git commit or push. Approved replica HBA addition is documented above. Audit workspace intentionally retained locally.
