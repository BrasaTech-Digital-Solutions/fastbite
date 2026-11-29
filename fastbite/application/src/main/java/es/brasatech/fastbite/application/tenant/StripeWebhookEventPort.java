package es.brasatech.fastbite.application.tenant;

import java.time.Duration;
import java.time.Instant;

/**
 * Durable deduplication store for verified Stripe webhook events keyed by Stripe {@code event.id}.
 * Safe on several instances: the event id is the primary key, so only one delivery wins a claim.
 */
public interface StripeWebhookEventPort {

    /** An unprocessed claim older than this belongs to a crashed delivery and may be claimed again. */
    Duration STALE_CLAIM = Duration.ofMinutes(5);

    /** How long processed event ids are kept. Stripe stops retrying after three days. */
    Duration RETENTION = Duration.ofDays(30);

    /** Outcome of {@link #tryClaim}. */
    enum Claim {
        /** This delivery handles the event (new, or a stale unfinished claim taken over). */
        CLAIMED,
        /** The event was already handled: acknowledge it. */
        DONE,
        /** Another delivery is handling it right now: ask Stripe to retry later, it may still fail. */
        IN_FLIGHT
    }

    Claim tryClaim(String eventId, String eventType, Instant receivedAt);

    /** Marks a claimed event as handled; later deliveries of it are {@link Claim#DONE}. */
    void markProcessed(String eventId, Instant processedAt);

    /** Releases a claimed {@code eventId} when processing failed, so Stripe's retry is processed. */
    void release(String eventId);

    /** Deletes event ids received before {@code cutoff}. */
    int purgeOlderThan(Instant cutoff);

    /**
     * Keeps a paid platform invoice that matches no location, for reconciliation by J52.
     * Idempotent by invoice id.
     */
    void recordUnmatchedInvoice(String invoiceId, String subscriptionId, long amountPaidCents, String currency,
            String stripeEventId, Instant receivedAt);

    /**
     * The same, keeping everything an admin needs to issue Brasatech's invoice later (customer, tax,
     * period). Idempotent by invoice id.
     */
    default void recordUnmatchedInvoice(es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent invoice,
            Instant receivedAt) {
        recordUnmatchedInvoice(invoice.invoiceId(), invoice.subscriptionId(), invoice.amountPaidCents(),
                invoice.currency(), invoice.stripeEventId(), receivedAt);
    }
}
