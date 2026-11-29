package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;

/**
 * Hook for Brasatech's own invoicing of paid platform subscriptions (VERI*FACTU, J52).
 * <p>
 * Called from the Stripe webhook on {@code invoice.paid}, after the subscription was re-read from
 * Stripe, for invoices of a subscription linked to the location and with an amount above zero
 * (trial-start invoices of 0 € are not handed over). No bean is registered yet: J52 adds one.
 * <p>
 * Contract: be idempotent by {@link SubscriptionInvoicePaidEvent#invoiceId()}. An exception fails the
 * webhook and Stripe delivers the event again, so the same invoice can arrive more than once. Keep the
 * call short (store the event and issue the fiscal record from a job): it runs inside the webhook
 * request, with a pool of two database connections.
 */
public interface SubscriptionInvoicePaidPort {

    void onInvoicePaid(SubscriptionInvoicePaidEvent event);
}
