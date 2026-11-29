package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;

/**
 * Hook for Brasatech's own invoicing of paid platform subscriptions (VERI*FACTU, J52).
 * <p>
 * Called from the Stripe webhook on {@code invoice.paid}, after the subscription was re-read from
 * Stripe, for invoices with an amount above zero whose subscription metadata names a known location
 * (trial-start invoices of 0 € are not handed over). Paid invoices that match no location are kept in
 * {@code stripe_unmatched_invoices} for reconciliation. No bean is registered yet: J52 adds one.
 * <p>
 * Contract: J52 must enforce {@code UNIQUE(invoice_id)} in its own storage; this hook does not deduplicate
 * invoices. Be idempotent by {@link SubscriptionInvoicePaidEvent#invoiceId()}. An exception fails the
 * webhook and Stripe delivers the event again, so the same invoice can arrive more than once. Keep the
 * call short (store the event and issue the fiscal record from a job): it runs inside the webhook
 * request, with a pool of two database connections.
 */
public interface SubscriptionInvoicePaidPort {

    void onInvoicePaid(SubscriptionInvoicePaidEvent event);
}
