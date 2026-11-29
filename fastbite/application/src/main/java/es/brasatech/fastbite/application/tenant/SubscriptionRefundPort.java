package es.brasatech.fastbite.application.tenant;

/**
 * Hook for the corrective invoices of refunded or credited subscription invoices (J52), called from
 * the Stripe webhook outside any database transaction. Idempotent by the Stripe id: the same refund
 * or credit note can arrive more than once, and in either order.
 */
public interface SubscriptionRefundPort {

    /**
     * {@code charge.refunded} on the charge of a paid subscription invoice.
     *
     * @param amountRefundedCents everything refunded on the charge so far
     */
    void onChargeRefunded(String stripeInvoiceId, String chargeId, long amountRefundedCents);

    /**
     * {@code credit_note.created} on a paid subscription invoice.
     *
     * @param refundCents the part of the credit note refunded to the card
     */
    void onCreditNote(String stripeInvoiceId, String creditNoteId, long totalCents, long refundCents);
}
