package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanFeature;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The subscription plans, their features and their versioned prices, as data (platform schema). */
public interface SubscriptionPlanPort {

    record Catalog(List<PlanDefinition> plans, List<PlanPrice> prices) {
        public Catalog {
            plans = plans == null ? List.of() : List.copyOf(plans);
            prices = prices == null ? List.of() : List.copyOf(prices);
        }
    }

    /** Every plan with its features, and every price version of every plan. */
    Catalog load();

    /** @throws IllegalArgumentException when a plan has that code already */
    void insertPlan(PlanDefinition plan);

    void updatePlanFlags(String code, boolean active, boolean hidden);

    void replaceFeatures(String code, Set<PlanFeature> features);

    /**
     * Adds the plan's next price version (the plan row is locked while its number is taken, so two
     * instances never give the same number), active, without Stripe ids yet.
     */
    PlanPrice insertPrice(String planCode, String currency, long unitAmountCents, String interval,
            String taxBehavior, String createdBy, Instant now);

    void setPriceActive(String priceId, boolean active);

    /**
     * Keeps the Stripe Product and Price of a version for the given mode, unless that mode already has a
     * Stripe price stored (then the stored one wins). Never touches the other mode's columns.
     *
     * @return the version as stored
     */
    PlanPrice storeStripe(String priceId, StripeMode mode, String stripeProductId, String stripePriceId);

    /** Finds a price version by its Stripe price id in either test or live mode. */
    Optional<PlanPrice> findByStripePriceId(String stripePriceId);

    /** Live subscriptions (not canceled, not expired) per price version id. */
    Map<String, Integer> subscriberCounts();

    /**
     * A location's subscription is to a price version: the billing row remembers the version, and the
     * location's plan becomes the version's plan (its features follow).
     */
    void linkSubscription(String tenantId, String planCode, String planPriceId);

    /** The price version a location's subscription was sold with, if it has one. */
    Optional<String> subscribedPriceId(String tenantId);
}
