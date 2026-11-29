-- J52: Brasatech's own VERI*FACTU invoices for the FastBite subscriptions it charges through Stripe.
-- Brasatech is the issuer, each location the recipient. Kept in the platform schema, apart from every
-- restaurant's tickets and record chains.

-- Gap-free numbering: one row per series and year (FB-2026, FBR-2026), locked while a number is taken.
CREATE TABLE IF NOT EXISTS public.brasatech_invoice_series (
    series VARCHAR(20) PRIMARY KEY,
    last_number INT NOT NULL
);

CREATE TABLE IF NOT EXISTS public.brasatech_invoices (
    id VARCHAR(36) PRIMARY KEY,
    -- What made it, once: the Stripe invoice id, the credit note id or the refund key
    source_id VARCHAR(160) NOT NULL UNIQUE,
    stripe_invoice_id VARCHAR(128) NOT NULL,
    invoice_type VARCHAR(2) NOT NULL,
    series VARCHAR(20) NOT NULL,
    seq_number INT NOT NULL,
    full_number VARCHAR(40) NOT NULL UNIQUE,
    issued_local TIMESTAMP NOT NULL,
    issued_offset VARCHAR(6) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    owner_username VARCHAR(128),
    issuer_nif VARCHAR(20) NOT NULL,
    issuer_name VARCHAR(120) NOT NULL,
    issuer_address VARCHAR(250),
    recipient_nif VARCHAR(20),
    recipient_name VARCHAR(120),
    recipient_address VARCHAR(250),
    simplified_reason VARCHAR(200),
    description VARCHAR(200) NOT NULL,
    period_start DATE,
    period_end DATE,
    base_cents BIGINT NOT NULL,
    vat_cents BIGINT NOT NULL,
    total_cents BIGINT NOT NULL,
    vat_rate DECIMAL(5, 2) NOT NULL,
    vat_assumed BOOLEAN NOT NULL,
    currency VARCHAR(8) NOT NULL,
    corrects_id VARCHAR(36),
    corrects_number VARCHAR(40),
    corrects_issue_date DATE,
    corrects_type VARCHAR(2),
    correction_reason VARCHAR(200),
    test_environment BOOLEAN NOT NULL,
    -- On invoices (not corrective ones): what Stripe has refunded or credited on them so far
    charge_refunded_cents BIGINT NOT NULL DEFAULT 0,
    credit_note_refund_cents BIGINT NOT NULL DEFAULT 0,
    credit_note_total_cents BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE (series, seq_number)
);
CREATE INDEX IF NOT EXISTS brasatech_invoices_tenant ON public.brasatech_invoices (tenant_id, issued_local);
CREATE INDEX IF NOT EXISTS brasatech_invoices_stripe ON public.brasatech_invoices (stripe_invoice_id);
CREATE INDEX IF NOT EXISTS brasatech_invoices_corrects ON public.brasatech_invoices (corrects_id);

-- Credit notes already counted, so a redelivered credit_note.created changes nothing.
CREATE TABLE IF NOT EXISTS public.brasatech_invoice_credit_notes (
    credit_note_id VARCHAR(128) PRIMARY KEY,
    invoice_id VARCHAR(36) NOT NULL,
    total_cents BIGINT NOT NULL,
    refund_cents BIGINT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

-- Brasatech's own VERI*FACTU chain: its own installation, never mixed with a restaurant's chain.
CREATE TABLE IF NOT EXISTS public.brasatech_verifactu_chain (
    chain VARCHAR(10) NOT NULL PRIMARY KEY,
    last_record_id VARCHAR(36),
    records INT NOT NULL,
    claimed_at BIGINT
);
INSERT INTO public.brasatech_verifactu_chain (chain, last_record_id, records)
SELECT 'REAL', NULL, 0 WHERE NOT EXISTS (SELECT 1 FROM public.brasatech_verifactu_chain WHERE chain = 'REAL');
INSERT INTO public.brasatech_verifactu_chain (chain, last_record_id, records)
SELECT 'TRAINING', NULL, 0 WHERE NOT EXISTS (SELECT 1 FROM public.brasatech_verifactu_chain WHERE chain = 'TRAINING');

CREATE TABLE IF NOT EXISTS public.brasatech_verifactu_records (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    invoice_id VARCHAR(36) NOT NULL,
    chain VARCHAR(10) NOT NULL,
    sequence_number INT NOT NULL,
    invoice_type VARCHAR(2) NOT NULL,
    issuer_nif VARCHAR(20) NOT NULL,
    issuer_name VARCHAR(120),
    invoice_number VARCHAR(60) NOT NULL,
    issue_date DATE NOT NULL,
    generated_local TIMESTAMP NOT NULL,
    generated_offset VARCHAR(6) NOT NULL,
    tax_total DECIMAL(12, 2) NOT NULL,
    amount_total DECIMAL(12, 2) NOT NULL,
    previous_issuer_nif VARCHAR(20),
    previous_invoice_number VARCHAR(60),
    previous_issue_date DATE,
    previous_fingerprint VARCHAR(64),
    fingerprint VARCHAR(64) NOT NULL,
    qr_url VARCHAR(500) NOT NULL,
    corrected_issuer_nif VARCHAR(20),
    corrected_invoice_number VARCHAR(60),
    corrected_issue_date DATE,
    amends_record_id VARCHAR(36) UNIQUE,
    amends_after_rejection BOOLEAN,
    cancellation BOOLEAN NOT NULL,
    cancellation_without_record BOOLEAN,
    training BOOLEAN NOT NULL,
    status VARCHAR(30) NOT NULL,
    attempts INT NOT NULL,
    last_error VARCHAR(500),
    csv VARCHAR(100),
    submitted_at TIMESTAMP,
    UNIQUE (chain, sequence_number)
);
CREATE INDEX IF NOT EXISTS brasatech_verifactu_records_status
    ON public.brasatech_verifactu_records (chain, status, sequence_number);
CREATE INDEX IF NOT EXISTS brasatech_verifactu_records_invoice
    ON public.brasatech_verifactu_records (invoice_id);

CREATE TABLE IF NOT EXISTS public.brasatech_verifactu_installations (
    chain VARCHAR(10) NOT NULL PRIMARY KEY,
    installation_number VARCHAR(100) NOT NULL UNIQUE,
    multiple_billings BOOLEAN NOT NULL
);

-- Paid Stripe invoices waiting for an admin keep what is needed to issue them later.
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS reason VARCHAR(30);
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS customer_id VARCHAR(128);
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS customer_email VARCHAR(254);
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS customer_name VARCHAR(200);
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS tenant_hint VARCHAR(64);
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS total_cents BIGINT;
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS tax_cents BIGINT;
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS paid_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS period_start TIMESTAMP WITH TIME ZONE;
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS period_end TIMESTAMP WITH TIME ZONE;
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS description VARCHAR(200);
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS assigned_tenant_id VARCHAR(64);
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS assigned_by VARCHAR(128);
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS assigned_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE public.stripe_unmatched_invoices ADD COLUMN IF NOT EXISTS brasatech_invoice_id VARCHAR(36);
