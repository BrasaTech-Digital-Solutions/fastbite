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

    /**
     * Claims {@code eventId} for processing.
     *
     * @return {@code true} if this delivery may handle the event: it is new, or an earlier claim was
     *         never completed and is older than {@link #STALE_CLAIM}; {@code false} for a duplicate.
     */
    boolean tryClaim(String eventId, String eventType, Instant receivedAt);

    /** Marks a claimed event as handled; later deliveries of it are duplicates. */
    void markProcessed(String eventId, Instant processedAt);

    /** Releases a claimed {@code eventId} when processing failed, so Stripe's retry is processed. */
    void release(String eventId);

    /** Deletes event ids received before {@code cutoff}. */
    int purgeOlderThan(Instant cutoff);
}
