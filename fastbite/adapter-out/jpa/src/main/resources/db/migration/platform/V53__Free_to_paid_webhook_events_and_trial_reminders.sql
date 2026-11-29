-- Verified Stripe webhook deliveries, keyed by Stripe's event id. A row is claimed before the event
-- is handled and stamped processed_at afterwards. An unprocessed claim older than a few minutes
-- (an instance crashed while handling it) may be claimed again; a processed one is a duplicate.
CREATE TABLE IF NOT EXISTS public.stripe_webhook_events (
    event_id VARCHAR(128) PRIMARY KEY,
    event_type VARCHAR(128) NOT NULL,
    received_at TIMESTAMP WITH TIME ZONE NOT NULL,
    processed_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX IF NOT EXISTS stripe_webhook_events_received_idx
    ON public.stripe_webhook_events (received_at);

-- Trial reminder emails (7 days and 1 day before the trial ends), each sent once per location.
ALTER TABLE public.tenant_billing
    ADD COLUMN IF NOT EXISTS trial_reminder_7d_sent_at TIMESTAMP WITH TIME ZONE;

ALTER TABLE public.tenant_billing
    ADD COLUMN IF NOT EXISTS trial_reminder_1d_sent_at TIMESTAMP WITH TIME ZONE;

-- J65: when a renewal payment failed (past_due). Orders stay open for a 3-day grace period from it.
ALTER TABLE public.tenant_billing
    ADD COLUMN IF NOT EXISTS past_due_since TIMESTAMP WITH TIME ZONE;

-- Paid platform invoices that could not be matched to a location (no tenant in the subscription
-- metadata, or an unknown tenant). Kept for reconciliation by Brasatech's invoicing (J52).
CREATE TABLE IF NOT EXISTS public.stripe_unmatched_invoices (
    invoice_id VARCHAR(128) PRIMARY KEY,
    subscription_id VARCHAR(128),
    amount_paid_cents BIGINT NOT NULL,
    currency VARCHAR(8),
    stripe_event_id VARCHAR(128),
    received_at TIMESTAMP WITH TIME ZONE NOT NULL
);
