\set ON_ERROR_STOP on
-- Run on booking_db as booking_owner or a role allowed to SET ROLE booking_owner.
-- Run in psql without --single-transaction.
SET ROLE booking_owner;

-- Sales report indexes that were first created directly on the production primary.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_orders_sales_event_created_state
  ON booking_schema.tbl_orders (event_id, created_at, lifecycle_state) INCLUDE (total);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_order_items_sales_order_id
  ON booking_schema.tbl_order_items (order_id) INCLUDE (quantity);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_event_sales_snapshot_status_owner_event
  ON booking_schema.tbl_event_sales_snapshots (event_status, organizer_subject, event_id);

DO $migration$
DECLARE
  index_name text;
BEGIN
  FOREACH index_name IN ARRAY ARRAY[
    'idx_orders_sales_event_created_state',
    'idx_order_items_sales_order_id',
    'idx_event_sales_snapshot_status_owner_event'
  ]
  LOOP
    IF NOT EXISTS (
      SELECT 1
      FROM pg_catalog.pg_index
      WHERE indexrelid = format('booking_schema.%I', index_name)::regclass
        AND indisready
        AND indisvalid
    ) THEN
      RAISE EXCEPTION '% is not ready and valid. Remove any invalid index before retrying.', index_name;
    END IF;
  END LOOP;
END;
$migration$;

RESET ROLE;
