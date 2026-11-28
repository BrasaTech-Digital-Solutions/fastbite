-- Sandbox pruning settings and state for live (promoted) production restaurants.

ALTER TABLE public.sandbox_pruning_settings
    ADD COLUMN IF NOT EXISTS live_idle_days INT NOT NULL DEFAULT 30;

ALTER TABLE public.sandbox_pruning_settings
    ADD COLUMN IF NOT EXISTS archive_retention_months INT NOT NULL DEFAULT 12;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS last_promoted_bundle_hash VARCHAR(64);

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS archived_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS archive_expires_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS archive_path VARCHAR(512);

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS archive_size_bytes BIGINT;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS archive_sha256 VARCHAR(64);

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS dropped_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS restored_banner_pending BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS live_notified_at TIMESTAMP WITH TIME ZONE;
