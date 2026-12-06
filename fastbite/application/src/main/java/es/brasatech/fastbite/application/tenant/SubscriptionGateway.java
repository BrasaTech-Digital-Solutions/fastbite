package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.PlanPrice;

public interface SubscriptionGateway {
    /** @param plan the plan the checkout is for (its metadata), or null when Stripe does not say */
    record Checkout(String id, String url, long expires, String tenant, String subscriptionId, boolean complete, String billingKey, String attempt,
            String plan) {
        public Checkout(String id, String url, long expires, String tenant, String subscriptionId, boolean complete, String billingKey, String attempt) {
            this(id, url, expires, tenant, subscriptionId, complete, billingKey, attempt, null);
        }
    }
    /**
     * @param supportedPrice one unit of a price FastBite created for a plan version (old versions too),
     *                       with the version's terms and the version's plan in its metadata
     * @param plan           the plan of that version, or null when the price is not supported
     * @param planPriceId    that version's id, or null when the price is not supported
     */
    record Subscription(String id, String customerId, String tenant, String owner, String billingKey,
            String status, long periodEnd, long trialEnd, boolean cancelAtPeriodEnd, boolean supportedPrice,
            String plan, String planPriceId) {
        public Subscription(String id, String customerId, String tenant, String owner, String billingKey,
                String status, long periodEnd, long trialEnd, boolean cancelAtPeriodEnd, boolean supportedPrice) {
            this(id, customerId, tenant, owner, billingKey, status, periodEnd, trialEnd, cancelAtPeriodEnd, supportedPrice, null, null);
        }
    }
    /** A checkout of one unit of a plan version's Stripe price. */
    Checkout createCheckout(BillingAccount account, PlanPrice price, String idempotencyKey);
    Checkout checkout(String id);
    /** Closes an open checkout so it can no longer be paid (another plan was chosen meanwhile). */
    default void expireCheckout(String id) { }
    Subscription subscription(String id);
    default void cancelImmediately(String subscriptionId) { }
    default Subscription cancelAtPeriodEnd(String subscriptionId) { return subscription(subscriptionId); }
    default Subscription resumeAtPeriodEnd(String subscriptionId) { return subscription(subscriptionId); }
    String portal(String customerId);
    default String portal(String customerId, String tenantId) { return portal(customerId); }
    boolean configured();
}
