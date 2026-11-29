package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;

/**
 * Typed domain event emitted when Stripe confirms a paid subscription invoice
 * ({@code invoice.paid}). Designed as a clean extension point for downstream
 * fiscal invoicing (e.g. Brasatech VERI*FACTU subscription invoices, J52).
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
        String customerTaxId) {
}
