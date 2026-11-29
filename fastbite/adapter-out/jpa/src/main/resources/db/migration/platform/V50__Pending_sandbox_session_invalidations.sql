CREATE TABLE IF NOT EXISTS public.pending_sandbox_session_invalidations (
    owner_username VARCHAR(120) PRIMARY KEY,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    claimed_at TIMESTAMP WITH TIME ZONE,
    last_error VARCHAR(500),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_pending_sandbox_session_invalidations_due
    ON public.pending_sandbox_session_invalidations (next_attempt_at);
