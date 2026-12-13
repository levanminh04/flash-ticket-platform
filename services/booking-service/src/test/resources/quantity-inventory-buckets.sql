-- Align the checked-in integration fixture with the existing bucket entities.
-- Production already uses this layout; this file is only loaded into Testcontainers.
ALTER TABLE booking_schema.tbl_ticket_type_inventory ADD COLUMN inventory_bucket_count integer;
CREATE TABLE booking_schema.tbl_ticket_type_inventory_buckets (
  id uuid PRIMARY KEY,
  ticket_type_id uuid NOT NULL REFERENCES booking_schema.tbl_ticket_type_inventory(ticket_type_id),
  event_id uuid NOT NULL,
  bucket_no integer NOT NULL,
  configured_capacity bigint NOT NULL,
  held bigint NOT NULL,
  purchased bigint NOT NULL,
  row_version bigint NOT NULL,
  CONSTRAINT ticket_type_inventory_bucket_type_no_uq UNIQUE(ticket_type_id,bucket_no),
  CONSTRAINT ticket_type_inventory_bucket_bounds_ck CHECK (
    bucket_no >= 0 AND bucket_no < 30 AND configured_capacity >= 0 AND held >= 0
    AND purchased >= 0 AND purchased <= configured_capacity AND held <= configured_capacity - purchased)
);
CREATE INDEX ticket_type_inventory_bucket_event_type_idx
  ON booking_schema.tbl_ticket_type_inventory_buckets(event_id,ticket_type_id);
ALTER TABLE booking_schema.tbl_ticket_type_inventory_buckets OWNER TO booking_owner;
GRANT SELECT, INSERT, UPDATE, DELETE ON booking_schema.tbl_ticket_type_inventory_buckets TO booking_app;
ALTER TABLE booking_schema.tbl_reservation_allocations ADD COLUMN inventory_bucket_id uuid
  REFERENCES booking_schema.tbl_ticket_type_inventory_buckets(id);
