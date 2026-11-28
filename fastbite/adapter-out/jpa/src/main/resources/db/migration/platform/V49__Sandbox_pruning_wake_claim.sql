-- Multi-instance wake-up claim and delayed cleanup of restored sandbox archives.

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS wake_token VARCHAR(64);

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS wake_expires_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS restored_archive_path VARCHAR(512);

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS restored_archive_delete_after TIMESTAMP WITH TIME ZONE;
