package es.brasatech.fastbite.application.billing;

import es.brasatech.fastbite.application.verifactu.VerifactuRepository;
import es.brasatech.fastbite.domain.billing.BrasatechInvoice;
import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;
import es.brasatech.fastbite.domain.verifactu.VerifactuStatus;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Brasatech's own invoices (J52) and their VERI*FACTU chain, kept in the platform schema apart from
 * every restaurant's tickets and chains. Methods marked "in a transaction" must run inside
 * {@link #transactions()}; the rest open their own short one.
 */
public interface BrasatechInvoiceStore {

    /** This store's transactions: one pooled connection each, never held during a network call. */
    TransactionOperations transactions();

    /** Brasatech's VERI*FACTU chain, in the same transactions. */
    VerifactuRepository records();

    Optional<BrasatechInvoice> findById(String id);

    /** The invoice issued for a Stripe source: a paid Stripe invoice, a credit note or a refund key. */
    Optional<BrasatechInvoice> findBySource(String sourceId);

    /**
     * The next number of a series, gap-free: in a transaction, the series row stays locked until it
     * ends, and a rollback gives the number back.
     */
    int nextNumber(String series);

    /**
     * Adds an invoice, in a transaction.
     *
     * @throws AlreadyIssuedException when an invoice for the same source exists already
     */
    void insert(BrasatechInvoice invoice, Instant createdAt);

    /** Queues the invoice email (PDF attached) to the location's owner, in a transaction. */
    void enqueueMail(BrasatechInvoice invoice, Instant now);

    /**
     * Locks Brasatech's invoice of a Stripe invoice (not a corrective one) and returns what was
     * refunded or credited on it so far, in a transaction.
     */
    Optional<RefundState> lockForCorrection(String stripeInvoiceId);

    /** Stores what Stripe says was refunded or credited on an invoice, in a transaction. */
    void saveRefundState(RefundState state);

    /**
     * Counts a credit note once, in a transaction.
     *
     * @return false when it was counted before (a redelivered event)
     */
    boolean addCreditNote(String creditNoteId, String invoiceId, long totalCents, long refundCents, Instant at);

    /** The corrective invoices of an invoice, oldest first. */
    List<BrasatechInvoice> correctionsOf(String invoiceId);

    /** Newest first, with the state of each one's latest VERI*FACTU record. */
    List<Listed> list(int offset, int limit);

    int count();

    /** A location's invoices, newest first. */
    List<Listed> listForLocation(String tenantId);

    /** Paid Stripe invoices waiting for an admin, unassigned first, newest first. */
    List<Unmatched> unmatched(int limit);

    Optional<Unmatched> findUnmatched(String stripeInvoiceId);

    /**
     * Locks an unmatched invoice's row until the transaction ends, in a transaction. Serialises a
     * refund that arrives while an admin assigns the invoice with that assignment.
     */
    Optional<Unmatched> lockUnmatched(String stripeInvoiceId);

    /**
     * Marks an unmatched invoice as assigned, in a transaction, only if nobody assigned it before.
     *
     * @return false when it was assigned already (or is unknown)
     */
    boolean markUnmatchedAssigned(String stripeInvoiceId, String tenantId, String admin, String invoiceId, Instant at);

    /** Keeps a paid invoice that could not be issued (such as one above the simplified limit), once. */
    void keepUnmatched(SubscriptionInvoicePaidEvent event, String reason, Instant at);

    /**
     * Keeps a refund or credit note of a Stripe invoice that waits for an admin, once per source id,
     * in a transaction. It is corrected when the admin assigns the invoice.
     *
     * @return false when it was kept before
     */
    boolean addPendingCorrection(String stripeInvoiceId, PendingCorrection change, Instant at);

    /** The refunds and credit notes kept for a Stripe invoice and not applied yet, oldest first. */
    List<PendingCorrection> pendingCorrections(String stripeInvoiceId);

    /** Marks a kept refund or credit note as applied, in a transaction. */
    void markPendingApplied(String sourceId, Instant at);

    /**
     * A refund or credit note of a Stripe invoice.
     *
     * @param sourceId    the credit note id, or the refund key {@code refund:<charge>:<amount_refunded>}
     * @param totalCents  CHARGE: everything refunded on the charge so far; CREDIT_NOTE: the credit note's total
     * @param refundCents CREDIT_NOTE: the part refunded to the card
     */
    record PendingCorrection(String sourceId, String kind, long totalCents, long refundCents) {
        public static final String CHARGE = "CHARGE";
        public static final String CREDIT_NOTE = "CREDIT_NOTE";
    }

    /** An invoice in a list, with the AEAT's answer to its latest VERI*FACTU record. */
    record Listed(BrasatechInvoice invoice, VerifactuStatus status, String error) {

        public String statusName() {
            return status == null ? "NONE" : status.name();
        }
    }

    /**
     * What Stripe has refunded or credited on one of Brasatech's invoices.
     *
     * @param chargeRefundedCents   the highest {@code amount_refunded} seen on its charge
     * @param creditNoteRefundCents the part of its credit notes that was refunded to the card
     * @param creditNoteTotalCents  the total of its credit notes
     */
    record RefundState(BrasatechInvoice invoice, long chargeRefundedCents, long creditNoteRefundCents,
            long creditNoteTotalCents) {

        /** What its corrective invoices should add up to: credit notes plus refunds made without one. */
        public long correctedTarget() {
            long target = creditNoteTotalCents + Math.max(0, chargeRefundedCents - creditNoteRefundCents);
            return Math.min(target, invoice.totalCents());
        }
    }

    /**
     * A paid Stripe invoice Brasatech has not invoiced.
     *
     * @param reason NO_LOCATION (its subscription names no known location) or FISCAL_DATA_REQUIRED
     *               (above the simplified-invoice limit without the location's fiscal details)
     */
    record Unmatched(String stripeInvoiceId, String subscriptionId, long amountPaidCents, String currency,
            Instant receivedAt, String reason, SubscriptionInvoicePaidEvent event, String assignedTenantId,
            String assignedBy, Instant assignedAt, String invoiceId) {

        public boolean assigned() {
            return assignedAt != null;
        }
    }

    /** An invoice for the same Stripe source exists already: the second call is a no-op. */
    class AlreadyIssuedException extends RuntimeException {
        public AlreadyIssuedException(String sourceId) {
            super("An invoice was issued already for " + sourceId);
        }
    }
}
