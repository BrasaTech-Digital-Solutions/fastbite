package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;

/**
 * Typed domain event emitted when Stripe confirms a paid subscription invoice
 * ({@code invoice.paid}). Brasatech's own VERI*FACTU invoices (J52) are issued from it.
 *
 * @param totalCents   what the invoice comes to, tax included (Stripe {@code total})
 * @param taxCents     the tax Stripe computed; 0 when Stripe has no tax data
 * @param description  the plan line of the invoice, such as "1 × Restaurant (at €49.00 / month)"
 * @param periodStart  the period the plan line covers; null when Stripe does not say
 * @param stripePriceId the Stripe price of the plan line: names the plan version charged; null when
 *                      Stripe does not say (the invoice is then named as before)
 */
public record SubscriptionInvoicePaidEvent(
        String stripeEventId,
        String invoiceId,
        String subscriptionId,
        String customerId,
        String tenantId,
        String ownerUsername,
        long amountPaidCents,
        long subtotalCents,
        long taxCents,
        String currency,
        Instant paidAt,
        String hostedInvoiceUrl,
        String invoicePdfUrl,
        String customerEmail,
        String customerName,
        String customerTaxId,
        long totalCents,
        String description,
        Instant periodStart,
        Instant periodEnd,
        String stripePriceId) {

    public SubscriptionInvoicePaidEvent(String stripeEventId, String invoiceId, String subscriptionId, String customerId,
            String tenantId, String ownerUsername, long amountPaidCents, long subtotalCents, long taxCents,
            String currency, Instant paidAt, String hostedInvoiceUrl, String invoicePdfUrl, String customerEmail,
            String customerName, String customerTaxId, long totalCents, String description, Instant periodStart,
            Instant periodEnd) {
        this(stripeEventId, invoiceId, subscriptionId, customerId, tenantId, ownerUsername, amountPaidCents,
                subtotalCents, taxCents, currency, paidAt, hostedInvoiceUrl, invoicePdfUrl, customerEmail, customerName,
                customerTaxId, totalCents, description, periodStart, periodEnd, null);
    }

    public SubscriptionInvoicePaidEvent(String stripeEventId, String invoiceId, String subscriptionId, String customerId,
            String tenantId, String ownerUsername, long amountPaidCents, long subtotalCents, long taxCents,
            String currency, Instant paidAt, String hostedInvoiceUrl, String invoicePdfUrl, String customerEmail,
            String customerName, String customerTaxId) {
        this(stripeEventId, invoiceId, subscriptionId, customerId, tenantId, ownerUsername, amountPaidCents,
                subtotalCents, taxCents, currency, paidAt, hostedInvoiceUrl, invoicePdfUrl, customerEmail, customerName,
                customerTaxId, amountPaidCents, null, null, null);
    }

    /** The same paid invoice handed to another location (an unmatched invoice assigned by an admin). */
    public SubscriptionInvoicePaidEvent forLocation(String tenant, String owner) {
        return new SubscriptionInvoicePaidEvent(stripeEventId, invoiceId, subscriptionId, customerId, tenant, owner,
                amountPaidCents, subtotalCents, taxCents, currency, paidAt, hostedInvoiceUrl, invoicePdfUrl,
                customerEmail, customerName, customerTaxId, totalCents, description, periodStart, periodEnd, stripePriceId);
    }
}
