-- Platform admin exceptions: legal holds, pruning exemptions, custom undo/name-hold
-- windows, NIF trial resets/grants, and delete-on-behalf audit trail.

CREATE TABLE IF NOT EXISTS public.admin_exceptions (
    id UUID PRIMARY KEY,
    exception_type VARCHAR(40) NOT NULL,
    target_type VARCHAR(16) NOT NULL,
    target_id VARCHAR(160) NOT NULL,
    int_value INT,
    reason VARCHAR(500) NOT NULL,
    created_by VARCHAR(160) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE,
    removed_by VARCHAR(160),
    removed_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX IF NOT EXISTS admin_exceptions_target_idx
    ON public.admin_exceptions (target_type, target_id);

CREATE INDEX IF NOT EXISTS admin_exceptions_type_removed_idx
    ON public.admin_exceptions (exception_type, removed_at);
