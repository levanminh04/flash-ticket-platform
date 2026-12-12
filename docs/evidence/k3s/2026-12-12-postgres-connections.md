# PostgreSQL connection capacity — lvm1112

Warm-up QUANTITY caused PostgreSQL to reject new application connections with
`remaining connection slots are reserved for roles with the SUPERUSER attribute`.
Both servers were last observed with `max_connections=70`. Effective writer pools
are Booking 6, Payment 4, Ticket 4 per pod, up to 7 pods each: 98 connections.
Event adds up to 10 and Keycloak up to 20. Secret values 8/6 for Payment/Ticket
are stale; explicit ConfigMap references override them and container `printenv`
confirmed 4/4. Do not calculate capacity from those stale Secret entries.

User approved raising both databases to **150**, retaining current memory settings.
This removes the slot ceiling for the configured pool budget; it does not prove
the two-vCPU primary can sustain 200 new purchases/s.

## Deployment

After this workflow change is reviewed and merged:

```text
gh workflow run cd.yml --ref main -f action=postgres-connections -f service=postgresql
```

The existing PostgreSQL maintenance job and credentials are reused. Preflight both
hosts through ft84; discover the active Compose files from each exact container's
labels. Refuse non-PostgreSQL-16, unexpected roles/limits, absent streaming,
unexpected paths, Compose/runtime command drift or a cached image different from
the running image. Update one literal `max_connections` value in the live Compose
source, save a mode-600 backup, and compare the complete rendered model: only that
command argument may change. No migration/restore Compose file is applied.

Recreate **standby first**, verify 150 and streaming, then recreate primary and
verify its original role, unchanged memory/synchronous settings and streaming.
Finally recheck standby. Keep the same image, volumes, TLS and HBA. Database
connections briefly disconnect during each restart. Failure stops before changing
the next host; the job does not promote, re-seed or automatically downgrade a
standby after the primary limit has increased.

Run is idempotent at 150. The files must contain one literal setting and render to
the current command; unsupported configuration layouts stop before a restart.
Do not print full Docker/Compose configuration or environment to workflow logs.

## Verification and rollback

Workflow success requires both roles and streaming after the restart, not just
container Running. Inspect replication lag and application readiness before
resuming warm-up, then confirm Ready pods are registered UP in Eureka.

The source backup is `<active-compose-file>.before-connections-150`. Any rollback
must also go through CI/CD. Lower the primary first and verify it, then lower the
standby; a standby cannot run below the primary's `max_connections`. Do not use
the old restore manifests as rollback configuration. No automatic rollback is
attempted when runtime verification fails; preserve evidence for inspection.

Sources: [PostgreSQL 16 hot standby](https://www.postgresql.org/docs/16/hot-standby.html),
[Docker Compose config](https://docs.docker.com/reference/cli/docker/compose/config/).

## Docker-run layout found during CD

Run [48988954020](https://github.com/levanminh04/flash-ticket-platform/actions/runs/48988954020)
stopped at preflight: the live containers have no Compose labels. No database was
restarted. The maintenance action now also supports this Docker-run layout:

- Save original inspect metadata and desired create payload as root-only files
  under `/opt/flash-ticket-infra/postgres`; these include secrets and are never logged.
- Reuse the immutable running image ID, Config and HostConfig; change only the
  `max_connections` argument. Pin any anonymous volume to its original name.
- Preserve user-defined networks/aliases. Stop the original cleanly and rename it
  to `<name>-before-connections-150`; keep it stopped as a recovery copy.
- Create the replacement using the local Docker Engine API. Check image and mount
  identities before starting it. If create/start fails, remove only the replacement
  (without volumes), restore the original name and start the original.
- The original role, unchanged memory/synchronous settings and streaming are still
  required before touching the next database. A post-start verification failure
  stops the action for inspection; it does not lower a standby under the primary.

Subsequent runs at 150 only verify. An existing stopped backup blocks a repeat
replacement at 70 until the previous attempt has been inspected. No container or
volume pruning is performed. The active container remains configured at 150 on
Docker restart; the saved desired payload records the deployment configuration.

Status: runtime 150 is not yet verified; the first CD attempt did not restart DB.

Local verification of the Docker-run block used a disposable Docker Engine 28
container: recreate retained the immutable image, existing named volume, env and
memory limit while changing the command argument from 70 to 150. PostgreSQL SQL
responses were simulated for this mechanism test; it does not verify production
replication. Test containers/volume/temp files were removed. Workflow YAML, embedded
Python AST, Bash syntax, actionlint 1.7.12 and diff whitespace checks passed locally.

## Engine API preflight

Run [48990813240](https://github.com/levanminh04/flash-ticket-platform/actions/runs/48990813240)
passed both role/streaming inspections at 70. Standby replacement creation was
rejected by Docker; the original standby was renamed back and started, and primary
was not restarted. The previous action hid the Docker response, so the exact
rejection is not proven from that run.

The action now reads the server API version instead of pinning 1.41, reports a
bounded error message with environment values redacted, and first creates/removes
a stopped probe using the desired payload before any database stop. No probe is
started or removed with volumes. API/probe failure therefore leaves the original
database running. Local Docker API 1.48 accepted this preflight; YAML, Python AST,
Bash syntax, actionlint and diff checks passed. Runtime 150 is still unverified.
