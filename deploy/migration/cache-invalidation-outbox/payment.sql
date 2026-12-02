-- Chỉ chạy bằng migrator trên payment_db đã được xác minh và được duyệt DDL/GRANT.
-- psql phải dùng ON_ERROR_STOP=1; không chạy lại bootstrap trên database hiện có.
BEGIN;
SET LOCAL ROLE payment_owner;

CREATE TABLE payment_schema.tbl_cache_invalidation_jobs (
    id uuid PRIMARY KEY,
    generation_keys jsonb NOT NULL,
    created_at timestamptz NOT NULL,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL,
    last_error_code text,
    row_version bigint NOT NULL DEFAULT 0,
    CONSTRAINT cache_invalidation_keys_shape CHECK (
        CASE WHEN jsonb_typeof(generation_keys) = 'array' THEN
            jsonb_array_length(generation_keys) > 0
            AND NOT jsonb_path_exists(generation_keys, '$[*] ? (@.type() != "string")')
        ELSE false END
    )
);

CREATE INDEX idx_cache_invalidation_jobs_due
    ON payment_schema.tbl_cache_invalidation_jobs (next_attempt_at, created_at, id);

REVOKE ALL ON payment_schema.tbl_cache_invalidation_jobs FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE
    ON payment_schema.tbl_cache_invalidation_jobs TO payment_app;
COMMIT;
