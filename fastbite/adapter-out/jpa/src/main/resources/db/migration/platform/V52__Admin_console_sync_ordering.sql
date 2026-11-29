ALTER TABLE public.pending_sandbox_owner_deletions
    ADD COLUMN IF NOT EXISTS claim_token VARCHAR(64);

ALTER TABLE public.pending_sandbox_owner_deletions
    ADD COLUMN IF NOT EXISTS seq BIGINT NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS public.sandbox_owner_deletion_watermarks (
    owner_username VARCHAR(160) PRIMARY KEY,
    last_undo_seq BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);
