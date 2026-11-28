-- Undo grace period after restore, hide/undo timestamps on pruning state, and dynamic email payload.

ALTER TABLE public.sandbox_pruning_settings
    ADD COLUMN IF NOT EXISTS undo_grace_days INT NOT NULL DEFAULT 7;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS last_hidden_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE public.sandbox_pruning_state
    ADD COLUMN IF NOT EXISTS last_undone_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE public.account_email_outbox
    ADD COLUMN IF NOT EXISTS payload VARCHAR(500);
