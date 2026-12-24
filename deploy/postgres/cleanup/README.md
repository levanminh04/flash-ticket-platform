# Load-test residue cleanup (2026-12-24)

`2026-12-24-loadtest-residue.sh` removes database rows left behind by the
November/December 2026 load tests. It keeps every real business row and only
deletes rows older than `CUTOFF`:

| Target | Kept | Removed |
|---|---|---|
| `booking` | 95 real orders + items, their outbox/inbox rows, `booking.sales-configured` / `booking.event-cancelled` inbox, sales snapshots and seat inventory of events still present in `event_db`, orders' reservations/allocations/idempotency keys | test `booking.accept-payment` inbox rows, test `booking.issuance-result` inbox rows (unless id listed in `KEEP_MESSAGE_IDS`), published outbox rows of deleted orders, test `CREATE_ORDER` idempotency requests, orphan reservations/allocations, inventory and snapshots of deleted events |
| `payment` | 44 order snapshots, attempts/charges/confirmations/sagas of real and refund-source orders, refunds and refund runs/items, finance snapshots/payouts, `payment.finance-configured.v1` / `payment.event-cancelled.v1` outbox, their inbox rows | leftover inbox/outbox rows, charges, confirmations, sagas and attempts of test orders |
| `ticket` | all issuances/tickets/deliveries, their inbox/outbox rows, `ticket.access` / `ticket.cancellation` inbox, access snapshots of events still in `event_db` | test issuance inbox/outbox rows, deliveries of missing issuances, orphan snapshots |

## Safety properties

- `MODE=dry-run` (default) prints the row count per table and touches nothing.
- `assert_no_pending_outbox` aborts if `tbl_outbox_messages` still has any row
  with `published_at is null`, so cleanup never races an active producer.
- Deletes are batched by `ctid` in `BATCH` (default 20000) rows with a short
  sleep, then `ANALYZE` runs at the end.
- Outbox rows are only removed when `published_at is not null` and
  `occurred_at < CUTOFF`.
- Dry-run and apply should use the same `CUTOFF` value.

## Run

Inside the cluster (e.g. a `postgres:16-alpine` debug pod with the service
secret env; copy the script to `/tmp`). `EVENT_IDS` is the comma separated list
of `event_schema.tbl_events.id` values:

```bash
EVENT_IDS=$(psql -h 10.110.1.252 -p 5432 -U "$PG_USER" -d event_db -Atc \
  "SET ROLE event_owner; select string_agg(id::text, ',') from event_schema.tbl_events")
CUTOFF="$(date -u +'%Y-%m-%d %H:%M:%S+00')"

# dry-run each database first
TARGET=booking MODE=dry-run CUTOFF="$CUTOFF" EVENT_IDS="$EVENT_IDS" bash /tmp/cleanup.sh
TARGET=payment MODE=dry-run CUTOFF="$CUTOFF" EVENT_IDS="$EVENT_IDS" bash /tmp/cleanup.sh
TARGET=ticket  MODE=dry-run CUTOFF="$CUTOFF" EVENT_IDS="$EVENT_IDS" bash /tmp/cleanup.sh

# then apply with the same CUTOFF
```

Notes:
- Stop the service's worker before a large cleanup (or run in a maintenance
  window) so batch deletes do not compete with the outbox workers.
- `ticket` uses `KEEP_MESSAGE_IDS` to protect `booking.issuance-result` inbox
  rows that the booking service may still reference; pass the ids of the tickets
  `tbl_issuances.order_id` list if in doubt.
- `booking` keeps all `tbl_reservations` whose `order_id` is a real order; the
  rest are load-test reservations.
