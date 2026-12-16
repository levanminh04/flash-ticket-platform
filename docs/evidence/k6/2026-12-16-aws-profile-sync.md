# AWS demo synchronization — 16 December 2026

Reference: [local throughput handover](2026-12-16-local-throughput-handover.md), final profile in section 4. This rollout does not run a capacity or load test.

## Applied application settings

Six deployments retain their already deployed optimized image digests. Gateway uses a 512 MiB heap and 896 MiB limit; Booking, Payment, Ticket, Event and User use 320 MiB heaps and 640 MiB limits. G1 is selected for all except Ticket. Explicit ConfigMap references take precedence over stale Secret values. Seven HPAs remain min=max=1.

Booking writer/reader pools are 16/2, Payment 18/2, Ticket 9/2, Event 1/4. Booking accept/result consumers are 4/4; Payment completed/decision/issuance are 3/4/4; Ticket issuance is 4. Availability TTL is 2 seconds; buyer order, Payment read and buyer ticket caches are disabled with zero TTL. Business outboxes poll at 100 ms with 4 waves and a 200 ms drain budget, using wave sizes 32/100/32. Cancellation/refund/Event poll intervals match the final profile. Event compression and a public Event Gateway route cache (1 second, 16 MiB) are enabled; global response caching is disabled.

VNPay remains the real project sandbox endpoint, not a mock. Ticket delivery mock remains false. Public test-event filtering and its separate demo Redis namespace remain enabled. A fully paginated public check found 140 events and no test titles; home discovery also had no test titles and a known test detail returned 404.

## PostgreSQL migration and checks

The live tables are named `tbl_outbox_messages`, whereas the canonical SQL calls them `outbox_messages`. These two statements were executed individually, outside a transaction, on their respective primary databases:

```sql
-- booking_db
CREATE INDEX CONCURRENTLY IF NOT EXISTS outbox_unpublished_message_idx
ON booking_schema.tbl_outbox_messages(message_id) WHERE published_at IS NULL;
-- payment_db
CREATE INDEX CONCURRENTLY IF NOT EXISTS outbox_unpublished_message_idx
ON payment_schema.tbl_outbox_messages(message_id) WHERE published_at IS NULL;
```

Both indexes are ready and valid, with the expected key and predicate. The index audit found no invalid indexes on any of the five PostgreSQL instances. WAL compression is LZ4 on all five, with fsync, synchronous_commit and full_page_writes on. Primary commit_delay/commit_siblings are 2000/2; the logical reader retains 0/5. Outbox reloptions and autovacuum scale factors were already at the documented defaults.

Booking, Payment and Ticket publications now explicitly include their business tables and exclude operational outbox/cache invalidation tables. Existing subscriptions were refreshed with copy_data=false; each retained a running worker. No business data or constraints were removed.

## Deployment topology differences

The local benchmark has one combined business primary and a 12 CPU Docker VM. AWS uses separate primary instances and an existing logical reader. Existing AWS PostgreSQL memory quotas/shared_buffers/max_wal_size are retained rather than reducing every database to the local combined-process budget; they are capacity settings, not a throughput improvement proven on AWS. Kubernetes swap policy is retained. EC2 instances still have 8 GiB RAM.

User currently uses MongoDB, so the handover's User PostgreSQL 5/2 pool values have no active configuration target. No fictitious PostgreSQL pool setting is added to User. Generator VU/arrival-rate settings are not activated because load testing is explicitly paused. The local mock checkout and mock delivery settings are intentionally excluded for the demo.

Machine-readable before/after settings, index definitions, runtime environment comparisons, replication checks and demo visibility evidence are stored locally under `D:/datn/.build-tools/aws-*profile*.json` and `demo-verification.json`. These contain no credentials. The source manifests are the durable application profile; deployment applies the same profile on future releases.
