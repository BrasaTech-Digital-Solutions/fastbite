package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * One version of a plan's price ({@code public.subscription_plan_prices}). A version never changes once
 * it is created: a new price is a new version, for new subscriptions only, and existing subscriptions
 * keep the Stripe price they were sold with. Its Stripe Product and Price are created by FastBite
 * per mode (test and live separately, idempotently, found again by {@link #lookupKey()}); each mode's
 * ids are null until then.
 *
 * @param taxBehavior {@link #TAX_EXCLUSIVE} (amount + VAT) or {@link #TAX_INCLUSIVE} (VAT included)
 * @param active      may be sold to new subscribers; the highest active version is the plan's current one
 */
public record PlanPrice(String id, String planCode, int version, String currency, long unitAmountCents,
        String interval, String taxBehavior,
        String stripeTestProductId, String stripeTestPriceId,
        String stripeLiveProductId, String stripeLivePriceId,
        String lookupKey, boolean active, Instant createdAt, String createdBy) {

    public static final String MONTH = "month";
    public static final String YEAR = "year";
    public static final String TAX_EXCLUSIVE = "exclusive";
    public static final String TAX_INCLUSIVE = "inclusive";
    public static final String EUR = "eur";
    public static final Set<String> INTERVALS = Set.of(MONTH, YEAR);
    public static final Set<String> TAX_BEHAVIORS = Set.of(TAX_EXCLUSIVE, TAX_INCLUSIVE);
    /** 10 000 € a period: far above any plan, low enough to catch a typo in cents. */
    public static final long MAX_UNIT_AMOUNT_CENTS = 1_000_000L;

    /** The Stripe lookup key of a version, such as {@code fastbite_restaurant_v1}. */
    public static String lookupKey(String planCode, int version) {
        return "fastbite_" + planCode.toLowerCase(Locale.ROOT) + "_v" + version;
    }

    public boolean taxInclusive() {
        return TAX_INCLUSIVE.equals(taxBehavior);
    }

    public String stripeProductId(StripeMode mode) {
        if (mode == null) return null;
        return mode == StripeMode.LIVE ? stripeLiveProductId : stripeTestProductId;
    }

    public String stripePriceId(StripeMode mode) {
        if (mode == null) return null;
        return mode == StripeMode.LIVE ? stripeLivePriceId : stripeTestPriceId;
    }

    public boolean hasStripePrice(StripeMode mode) {
        String id = stripePriceId(mode);
        return id != null && !id.isBlank();
    }

    public boolean hasTestStripePrice() {
        return hasStripePrice(StripeMode.TEST);
    }

    public boolean hasLiveStripePrice() {
        return hasStripePrice(StripeMode.LIVE);
    }

    /** Whether a Stripe price id belongs to this version in either test or live mode. */
    public boolean matchesStripePriceId(String stripePriceId) {
        if (stripePriceId == null || stripePriceId.isBlank()) return false;
        return stripePriceId.equals(stripeTestPriceId) || stripePriceId.equals(stripeLivePriceId);
    }

    /** Whether a Stripe price has exactly this version's terms (one unit per interval). */
    public boolean matches(String stripeCurrency, Long stripeUnitAmount, String stripeTaxBehavior,
            String stripeInterval, Long stripeIntervalCount) {
        return currency.equalsIgnoreCase(stripeCurrency == null ? "" : stripeCurrency)
                && stripeUnitAmount != null && stripeUnitAmount == unitAmountCents
                && taxBehavior.equals(stripeTaxBehavior)
                && interval.equals(stripeInterval)
                && stripeIntervalCount != null && stripeIntervalCount == 1L;
    }

    public PlanPrice withStripe(StripeMode mode, String productId, String priceId) {
        Objects.requireNonNull(mode, "mode");
        return mode == StripeMode.LIVE
                ? new PlanPrice(id, planCode, version, currency, unitAmountCents, interval, taxBehavior,
                        stripeTestProductId, stripeTestPriceId, productId, priceId, lookupKey, active, createdAt, createdBy)
                : new PlanPrice(id, planCode, version, currency, unitAmountCents, interval, taxBehavior,
                        productId, priceId, stripeLiveProductId, stripeLivePriceId, lookupKey, active, createdAt, createdBy);
    }

    public PlanPrice withActive(boolean newActive) {
        return new PlanPrice(id, planCode, version, currency, unitAmountCents, interval, taxBehavior,
                stripeTestProductId, stripeTestPriceId, stripeLiveProductId, stripeLivePriceId,
                lookupKey, newActive, createdAt, createdBy);
    }
}
