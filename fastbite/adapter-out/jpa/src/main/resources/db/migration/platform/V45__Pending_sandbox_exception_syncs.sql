-- Retry queue for mirroring production admin exceptions (create/remove) to a linked sandbox.

CREATE TABLE IF NOT EXISTS public.pending_sandbox_exception_syncs (
    exception_id UUID PRIMARY KEY,
    action VARCHAR(16) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    claimed_at TIMESTAMP WITH TIME ZONE,
    last_error VARCHAR(500),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS pending_sandbox_exception_syncs_next_idx
    ON public.pending_sandbox_exception_syncs (next_attempt_at);
