CREATE TABLE IF NOT EXISTS public.admin_audit_log (
    id UUID PRIMARY KEY,
    admin_username VARCHAR(160) NOT NULL,
    action_type VARCHAR(64) NOT NULL,
    target_owner VARCHAR(160),
    target_tenant VARCHAR(160),
    summary_old VARCHAR(1000),
    summary_new VARCHAR(1000),
    reason VARCHAR(500),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_admin_audit_log_created
    ON public.admin_audit_log (created_at DESC);

CREATE INDEX IF NOT EXISTS idx_admin_audit_log_admin
    ON public.admin_audit_log (admin_username);

CREATE INDEX IF NOT EXISTS idx_admin_audit_log_owner
    ON public.admin_audit_log (target_owner);

CREATE INDEX IF NOT EXISTS idx_admin_audit_log_tenant
    ON public.admin_audit_log (target_tenant);

CREATE TABLE IF NOT EXISTS public.job_last_runs (
    job_name VARCHAR(64) PRIMARY KEY,
    last_run_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_status VARCHAR(24) NOT NULL,
    last_summary VARCHAR(500),
    last_error VARCHAR(1000),
    duration_ms BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS public.pending_owner_deletions (
    owner_username VARCHAR(160) PRIMARY KEY,
    requested_by VARCHAR(160) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
    erase_after TIMESTAMP WITH TIME ZONE NOT NULL,
    erased_at TIMESTAMP WITH TIME ZONE,
    claim_token VARCHAR(64),
    claim_expires_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX IF NOT EXISTS idx_pending_owner_deletions_erase_after
    ON public.pending_owner_deletions (erase_after);

CREATE TABLE IF NOT EXISTS public.pending_sandbox_owner_deletions (
    owner_username VARCHAR(160) PRIMARY KEY,
    action VARCHAR(16) NOT NULL,
    erase_after TIMESTAMP WITH TIME ZONE,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    claimed_at TIMESTAMP WITH TIME ZONE,
    last_error VARCHAR(500),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_pending_sandbox_owner_deletions_due
    ON public.pending_sandbox_owner_deletions (next_attempt_at);
