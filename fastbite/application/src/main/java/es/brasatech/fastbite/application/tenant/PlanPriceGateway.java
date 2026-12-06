package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanPrice;

/** Creates (or finds again) the payment provider's product and price of a plan version. */
public interface PlanPriceGateway {

    record StripeIds(String productId, String priceId) { }

    boolean configured();

    /**
     * Finds or creates the Stripe Product of the plan and the Price of the version, idempotently: a
     * price with the version's lookup key is reused when its terms match, otherwise both are created
     * with idempotency keys. Never called while a database connection is held.
     *
     * @throws IllegalStateException when Stripe cannot be reached or a price with the lookup key has
     *                               other terms
     */
    StripeIds ensure(PlanDefinition plan, PlanPrice version);

    /** The price configured before plans were data ({@code STRIPE_RESTAURANT_PRICE_ID}), or null. */
    default String legacyRestaurantPriceId() {
        return null;
    }
}
