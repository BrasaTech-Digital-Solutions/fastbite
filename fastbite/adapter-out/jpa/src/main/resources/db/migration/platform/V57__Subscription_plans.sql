-- Subscription plans as data: platform admins create plans and price versions in the admin console
-- ("Planes") without a code change. FastBite creates each version's Stripe Product and Price itself
-- (found again by its lookup key); STRIPE_RESTAURANT_PRICE_ID is no longer needed.

CREATE TABLE IF NOT EXISTS public.subscription_plans (
    -- Stable: what tenant_locations.plan names (FREE, RESTAURANT, ...)
    code VARCHAR(32) PRIMARY KEY,
    name_es VARCHAR(80) NOT NULL,
    name_en VARCHAR(80) NOT NULL,
    name_pt VARCHAR(80) NOT NULL,
    -- BASE: the location's plan. ADDON is reserved for add-ons (not usable yet)
    kind VARCHAR(16) NOT NULL DEFAULT 'BASE',
    -- LOCATION: one subscription per location. NIF is reserved for add-ons billed per NIF (not usable yet)
    billing_scope VARCHAR(16) NOT NULL DEFAULT 'LOCATION',
    active BOOLEAN NOT NULL DEFAULT TRUE,
    -- Kept for its subscribers, not offered to owners
    hidden BOOLEAN NOT NULL DEFAULT FALSE,
    sort_order INT NOT NULL DEFAULT 0,
    trial_days INT NOT NULL DEFAULT 30,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_by VARCHAR(160),
    CONSTRAINT subscription_plans_kind CHECK (kind IN ('BASE', 'ADDON')),
    CONSTRAINT subscription_plans_scope CHECK (billing_scope IN ('LOCATION', 'NIF'))
);

-- Which plan has which feature; the features themselves come with the code (PlanFeature)
CREATE TABLE IF NOT EXISTS public.subscription_plan_features (
    plan_code VARCHAR(32) NOT NULL REFERENCES public.subscription_plans (code),
    feature VARCHAR(40) NOT NULL,
    PRIMARY KEY (plan_code, feature)
);

-- Versioned prices: a version never changes; a new price is a new version, for new subscriptions only
CREATE TABLE IF NOT EXISTS public.subscription_plan_prices (
    id VARCHAR(36) PRIMARY KEY,
    plan_code VARCHAR(32) NOT NULL REFERENCES public.subscription_plans (code),
    version INT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    unit_amount BIGINT NOT NULL,
    billing_interval VARCHAR(8) NOT NULL,
    tax_behavior VARCHAR(12) NOT NULL,
    -- Null until FastBite creates (or finds) them in Stripe for that mode (test / live)
    stripe_test_product_id VARCHAR(128),
    stripe_test_price_id VARCHAR(128) UNIQUE,
    stripe_live_product_id VARCHAR(128),
    stripe_live_price_id VARCHAR(128) UNIQUE,
    -- fastbite_<code>_v<version>: how the Stripe price is found again
    lookup_key VARCHAR(160) NOT NULL UNIQUE,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_by VARCHAR(160),
    CONSTRAINT subscription_plan_prices_version UNIQUE (plan_code, version),
    CONSTRAINT subscription_plan_prices_amount CHECK (unit_amount > 0),
    CONSTRAINT subscription_plan_prices_interval CHECK (billing_interval IN ('month', 'year')),
    CONSTRAINT subscription_plan_prices_tax CHECK (tax_behavior IN ('exclusive', 'inclusive'))
);

-- The price version a location's subscription was sold with (counts per version; old versions stay valid)
ALTER TABLE public.tenant_billing ADD COLUMN IF NOT EXISTS plan_price_id VARCHAR(36);

-- Today's plans, unchanged: Free (no Stripe price, 2.5 % fee on online orders) and Restaurant
-- (EUR 49 a month + VAT, every feature but the AI importer)
INSERT INTO public.subscription_plans (code, name_es, name_en, name_pt, kind, billing_scope, active, hidden,
        sort_order, trial_days, created_at, created_by)
VALUES ('FREE', 'Gratis', 'Free', 'Gratuito', 'BASE', 'LOCATION', TRUE, FALSE, 0, 0, CURRENT_TIMESTAMP, 'V57'),
       ('RESTAURANT', 'Restaurante', 'Restaurant', 'Restaurante', 'BASE', 'LOCATION', TRUE, FALSE, 10, 30,
        CURRENT_TIMESTAMP, 'V57');

INSERT INTO public.subscription_plan_features (plan_code, feature)
VALUES ('RESTAURANT', 'ANALYTICS'),
       ('RESTAURANT', 'BULK_OPERATIONS'),
       ('RESTAURANT', 'REVIEW_COLLECTOR'),
       ('RESTAURANT', 'KDS_TIMERS');

INSERT INTO public.subscription_plan_prices (id, plan_code, version, currency, unit_amount, billing_interval,
        tax_behavior, lookup_key, active, created_at, created_by)
VALUES ('6f1c2a57-0000-4000-8000-000000000001', 'RESTAURANT', 1, 'eur', 4900, 'month', 'exclusive',
        'fastbite_restaurant_v1', TRUE, CURRENT_TIMESTAMP, 'V57');

-- Every subscription so far was sold with the only price there was: Restaurant v1
UPDATE public.tenant_billing SET plan_price_id = '6f1c2a57-0000-4000-8000-000000000001'
WHERE subscription_id IS NOT NULL AND plan_price_id IS NULL;
