-- Sandbox pruning settings, audit trail, per-location pruning state, and location creation timestamp.

ALTER TABLE public.tenant_locations
    ADD COLUMN IF NOT EXISTS created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP;

CREATE TABLE IF NOT EXISTS public.sandbox_pruning_settings (
    id INT PRIMARY KEY,
    dry_run BOOLEAN NOT NULL DEFAULT TRUE,
    idle_warn_days INT NOT NULL DEFAULT 26,
    idle_hide_days INT NOT NULL DEFAULT 33,
    promote_warn1_days INT NOT NULL DEFAULT 45,
    promote_warn2_days INT NOT NULL DEFAULT 55,
    promote_deadline_days INT NOT NULL DEFAULT 60,
    promote_hide_grace_days INT NOT NULL DEFAULT 7,
    updated_by VARCHAR(160),
    updated_at TIMESTAMP WITH TIME ZONE
);

INSERT INTO public.sandbox_pruning_settings (
    id,
    dry_run,
    idle_warn_days,
    idle_hide_days,
    promote_warn1_days,
    promote_warn2_days,
    promote_deadline_days,
    promote_hide_grace_days
)
SELECT 1, TRUE, 26, 33, 45, 55, 60, 7
WHERE NOT EXISTS (SELECT 1 FROM public.sandbox_pruning_settings WHERE id = 1);

CREATE TABLE IF NOT EXISTS public.sandbox_pruning_settings_audit (
    id UUID PRIMARY KEY,
    changed_by VARCHAR(160) NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    changes_summary VARCHAR(2000) NOT NULL
);

CREATE INDEX IF NOT EXISTS sandbox_pruning_settings_audit_changed_idx
    ON public.sandbox_pruning_settings_audit (changed_at DESC);

CREATE TABLE IF NOT EXISTS public.sandbox_pruning_state (
    tenant_id VARCHAR(128) PRIMARY KEY,
    last_login_at TIMESTAMP WITH TIME ZONE,
    idle_warned_at TIMESTAMP WITH TIME ZONE,
    promote_warn1_at TIMESTAMP WITH TIME ZONE,
    promote_warn2_at TIMESTAMP WITH TIME ZONE,
    promote_deadline_notified_at TIMESTAMP WITH TIME ZONE,
    last_stage VARCHAR(40),
    next_action VARCHAR(40),
    next_action_at TIMESTAMP WITH TIME ZONE,
    dry_run_would_action VARCHAR(40),
    dry_run_would_at TIMESTAMP WITH TIME ZONE,
    last_evaluated_at TIMESTAMP WITH TIME ZONE,
    claim_token VARCHAR(64),
    claim_expires_at TIMESTAMP WITH TIME ZONE
);
