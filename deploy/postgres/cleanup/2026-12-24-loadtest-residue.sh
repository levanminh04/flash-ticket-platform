#!/usr/bin/env bash
# One-off retention cleanup for data left behind by the November/December 2026
# load tests. Real business rows are kept; processed test inbox/outbox rows,
# test idempotency keys, orphan deliveries and inventory for deleted events are
# removed in small batches.
#
# Usage inside a postgres:16-alpine pod that has the service secret env:
#   TARGET=booking|payment|ticket MODE=dry-run|apply \
#   EVENT_IDS="uuid,uuid,..." [KEEP_MESSAGE_IDS="uuid,..."] bash cleanup.sh
#
# MODE defaults to dry-run. Outbox rows that were never published and rows
# created after CUTOFF are never touched.
set -euo pipefail

TARGET="${TARGET:?TARGET is required (booking|payment|ticket)}"
MODE="${MODE:-dry-run}"
BATCH="${BATCH:-20000}"
SLEEP="${SLEEP:-0.1}"
CUTOFF="${CUTOFF:-$(date -u +'%Y-%m-%d %H:%M:%S+00')}"
EVENT_IDS="${EVENT_IDS:?EVENT_IDS is required}"
KEEP_MESSAGE_IDS="${KEEP_MESSAGE_IDS:-}"

log() { printf '[%s] %s\n' "$(date -u +%H:%M:%S)" "$*"; }

psql_q() {
  psql -X -q -v ON_ERROR_STOP=1 -Atc "SET ROLE ${ROLE}; $1"
}

# Service secrets carry PG_RW_HOST/PG_RW_PORT/PG_USER/PG_DB; map them to libpq
# variables so every psql call uses the same connection.
export PGHOST="${PGHOST:-${PG_RW_HOST:-}}"
export PGPORT="${PGPORT:-${PG_RW_PORT:-5432}}"
export PGUSER="${PGUSER:-${PG_USER:-}}"
export PGDATABASE="${PGDATABASE:-${PG_DB:-}}"
export PGSSLMODE="${PGSSLMODE:-require}"
[ -n "${PGPASSWORD:-}" ] || { echo "PGPASSWORD is required" >&2; exit 1; }

count_rows() {
  psql_q "select count(*) from $1 where $2"
}

# Delete matching rows in batches using ctid so large tables neither hold long
# locks nor generate one giant transaction/WAL spike.
batch_delete() {
  local table="$1" where="$2" total removed=0 n
  total="$(count_rows "$table" "$where")"
  log "$table: to_delete=$total"
  [ "$total" = "0" ] && return 0
  [ "$MODE" = "apply" ] || return 0
  while :; do
    n="$(psql_q "with d as (delete from $table where ctid = any(array(select ctid from $table where $where limit $BATCH)) returning 1) select count(*) from d")"
    removed=$((removed + n))
    [ "$n" = "0" ] && break
    log "  $table: removed=$removed/$total"
    sleep "$SLEEP"
  done
  log "  $table: done removed=$removed"
}

# Abort before touching anything if live producers still have unpublished
# outbox rows; retention must never race active messaging.
assert_no_pending_outbox() {
  local pending
  pending="$(psql_q "select count(*) from ${SCHEMA}.tbl_outbox_messages where published_at is null")"
  if [ "$pending" != "0" ]; then
    echo "ABORT: $SCHEMA.tbl_outbox_messages has $pending unpublished rows" >&2
    exit 1
  fi
}

sql_list() {
  printf "'%s'" "$(printf '%s' "$1" | sed "s/,/','/g")"
}

case "$TARGET" in
  booking)
    ROLE=booking_owner
    SCHEMA=booking_schema
    assert_no_pending_outbox
    EVENTS_SQL="$(sql_list "$EVENT_IDS")"
    KEEP_ORDERS="(select id from ${SCHEMA}.tbl_orders)"
    KEEP_INBOX_IDS_SQL="''"
    if [ -n "$KEEP_MESSAGE_IDS" ]; then KEEP_INBOX_IDS_SQL="$(sql_list "$KEEP_MESSAGE_IDS")"; fi

    batch_delete "${SCHEMA}.tbl_inbox_messages" \
      "processed_at < '$CUTOFF' and consumer_name = 'booking.accept-payment' and (response_payload->>'orderId' is null or response_payload->>'orderId' not in (select id::text from ${SCHEMA}.tbl_orders))"
    batch_delete "${SCHEMA}.tbl_inbox_messages" \
      "processed_at < '$CUTOFF' and consumer_name = 'booking.issuance-result' and message_id::text not in (${KEEP_INBOX_IDS_SQL})"
    batch_delete "${SCHEMA}.tbl_outbox_messages" \
      "occurred_at < '$CUTOFF' and published_at is not null and aggregate_id not in $KEEP_ORDERS and message_type not in ('booking.sales-configured.v1','booking.event-cancelled.v1')"
    batch_delete "${SCHEMA}.tbl_idempotency_requests" \
      "created_at < '$CUTOFF' and (resource_id is null or resource_id::text not in (select id::text from ${SCHEMA}.tbl_orders))"
    batch_delete "${SCHEMA}.tbl_reservation_allocations" \
      "order_id not in $KEEP_ORDERS"
    batch_delete "${SCHEMA}.tbl_reservations" \
      "order_id not in $KEEP_ORDERS"
    batch_delete "${SCHEMA}.tbl_seat_inventory" \
      "event_id::text not in ($EVENTS_SQL) and event_id not in (select event_id from ${SCHEMA}.tbl_orders)"
    # Child inventory tables first: every one of them references
    # tbl_event_sales_snapshots(event_id), so snapshots can only go last.
    batch_delete "${SCHEMA}.tbl_promotion_usages" \
      "event_id::text not in ($EVENTS_SQL) and event_id not in (select event_id from ${SCHEMA}.tbl_orders)"
    batch_delete "${SCHEMA}.tbl_promotion_inventory" \
      "event_id::text not in ($EVENTS_SQL) and event_id not in (select event_id from ${SCHEMA}.tbl_orders)"
    batch_delete "${SCHEMA}.tbl_ticket_type_inventory_buckets" \
      "event_id::text not in ($EVENTS_SQL) and event_id not in (select event_id from ${SCHEMA}.tbl_orders)"
    batch_delete "${SCHEMA}.tbl_ticket_type_inventory" \
      "event_id::text not in ($EVENTS_SQL) and event_id not in (select event_id from ${SCHEMA}.tbl_orders)"
    batch_delete "${SCHEMA}.tbl_sector_inventory" \
      "event_id::text not in ($EVENTS_SQL) and event_id not in (select event_id from ${SCHEMA}.tbl_orders)"
    batch_delete "${SCHEMA}.tbl_purchase_limits" \
      "event_id::text not in ($EVENTS_SQL) and event_id not in (select event_id from ${SCHEMA}.tbl_orders)"
    batch_delete "${SCHEMA}.tbl_event_sales_snapshots" \
      "event_id::text not in ($EVENTS_SQL) and event_id not in (select event_id from ${SCHEMA}.tbl_orders)"
    ;;
  payment)
    ROLE=payment_owner
    SCHEMA=payment_schema
    assert_no_pending_outbox
    KEEP_ORDERS="(select order_id from ${SCHEMA}.tbl_order_payment_snapshots union select order_id from ${SCHEMA}.tbl_refunds union select order_id from ${SCHEMA}.tbl_event_refund_items)"
    KEEP_ORDERS_TEXT="(select order_id::text from ${SCHEMA}.tbl_order_payment_snapshots union select order_id::text from ${SCHEMA}.tbl_refunds union select order_id::text from ${SCHEMA}.tbl_event_refund_items)"

    batch_delete "${SCHEMA}.tbl_inbox_messages" \
      "processed_at < '$CUTOFF' and consumer_name not in ('payment.finance-configured.v1','payment.event-cancelled.v1') and (response_payload->>'orderId' is null or response_payload->>'orderId' not in $KEEP_ORDERS_TEXT)"
    batch_delete "${SCHEMA}.tbl_outbox_messages" \
      "occurred_at < '$CUTOFF' and published_at is not null and aggregate_id not in $KEEP_ORDERS and message_type not in ('payment.finance-configured.v1','payment.event-cancelled.v1')"
    batch_delete "${SCHEMA}.tbl_payment_confirmations" \
      "confirmed_at < '$CUTOFF' and order_id not in $KEEP_ORDERS"
    batch_delete "${SCHEMA}.tbl_payment_sagas" \
      "created_at < '$CUTOFF' and order_id not in $KEEP_ORDERS"
    batch_delete "${SCHEMA}.tbl_charges" \
      "recorded_at < '$CUTOFF' and order_id not in $KEEP_ORDERS"
    batch_delete "${SCHEMA}.tbl_payment_attempts" \
      "started_at < '$CUTOFF' and order_id not in $KEEP_ORDERS"
    ;;
  ticket)
    ROLE=ticket_owner
    SCHEMA=ticket_schema
    assert_no_pending_outbox
    EVENTS_SQL="$(sql_list "$EVENT_IDS")"
    KEEP_ISSUANCE_ORDERS="(select order_id::text from ${SCHEMA}.tbl_issuances)"

    batch_delete "${SCHEMA}.tbl_inbox_messages" \
      "processed_at < '$CUTOFF' and consumer_name = 'ticket.issuance' and (response_payload->>'orderId' is null or response_payload->>'orderId' not in $KEEP_ISSUANCE_ORDERS)"
    batch_delete "${SCHEMA}.tbl_outbox_messages" \
      "occurred_at < '$CUTOFF' and published_at is not null and (payload->>'orderId' is null or payload->>'orderId' not in $KEEP_ISSUANCE_ORDERS)"
    batch_delete "${SCHEMA}.tbl_ticket_deliveries" \
      "requested_at < '$CUTOFF' and issuance_id not in (select id from ${SCHEMA}.tbl_issuances)"
    batch_delete "${SCHEMA}.tbl_event_access_snapshots" \
      "event_id::text not in ($EVENTS_SQL)"
    ;;
  *)
    echo "Unknown TARGET: $TARGET" >&2
    exit 1
    ;;
esac

if [ "$MODE" = "apply" ]; then
  log "ANALYZE $SCHEMA tables"
  psql -X -q -v ON_ERROR_STOP=1 -c "SET ROLE ${ROLE}; ANALYZE;" >/dev/null
fi
log "done TARGET=$TARGET MODE=$MODE CUTOFF=$CUTOFF"
