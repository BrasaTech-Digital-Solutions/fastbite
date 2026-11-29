package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.tenant.StripeWebhookEventPort;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;

/**
 * Each statement runs on its own auto-committed connection: a duplicate-key failure must not abort
 * a surrounding PostgreSQL transaction, and no connection is held while a Stripe event is handled.
 */
@Component
public class StripeWebhookEventJdbcAdapter implements StripeWebhookEventPort {

    private final DataSource source;

    public StripeWebhookEventJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public Claim tryClaim(String eventId, String eventType, Instant receivedAt) {
        if (eventId == null || eventId.isBlank()) {
            return Claim.CLAIMED;
        }
        String cleanId = eventId.strip();
        String cleanType = (eventType == null || eventType.isBlank()) ? "unknown" : eventType.strip();
        Instant now = receivedAt == null ? Instant.now() : receivedAt;
        try (Connection c = autoCommit()) {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    RegistrationJdbc.update(c,
                            "INSERT INTO public.stripe_webhook_events (event_id, event_type, received_at) VALUES (?, ?, ?)",
                            cleanId, cleanType, Timestamp.from(now));
                    return Claim.CLAIMED;
                } catch (SQLException e) {
                    if (!isDuplicateKey(e)) throw e;
                }
                // A claim that was never completed (crashed instance) can be taken over once it is stale.
                if (RegistrationJdbc.update(c,
                        "UPDATE public.stripe_webhook_events SET received_at = ? "
                                + "WHERE event_id = ? AND processed_at IS NULL AND received_at < ?",
                        Timestamp.from(now), cleanId, Timestamp.from(now.minus(STALE_CLAIM))) == 1) {
                    return Claim.CLAIMED;
                }
                try (var q = RegistrationJdbc.statement(c,
                        "SELECT processed_at FROM public.stripe_webhook_events WHERE event_id = ?", cleanId);
                        var row = q.executeQuery()) {
                    if (row.next()) {
                        return row.getTimestamp(1) != null ? Claim.DONE : Claim.IN_FLIGHT;
                    }
                }
                // Released between our statements: try to claim it once more.
            }
            return Claim.IN_FLIGHT;
        } catch (SQLException e) {
            throw new IllegalStateException("Stripe webhook events are unavailable.");
        }
    }

    @Override
    public void markProcessed(String eventId, Instant processedAt) {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        try (Connection c = autoCommit()) {
            RegistrationJdbc.update(c, "UPDATE public.stripe_webhook_events SET processed_at = ? WHERE event_id = ?",
                    Timestamp.from(processedAt == null ? Instant.now() : processedAt), eventId.strip());
        } catch (SQLException e) {
            throw new IllegalStateException("Stripe webhook events are unavailable.");
        }
    }

    @Override
    public void release(String eventId) {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        try (Connection c = autoCommit()) {
            RegistrationJdbc.update(c,
                    "DELETE FROM public.stripe_webhook_events WHERE event_id = ? AND processed_at IS NULL",
                    eventId.strip());
        } catch (SQLException e) {
            throw new IllegalStateException("Stripe webhook events are unavailable.");
        }
    }

    @Override
    public int purgeOlderThan(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        try (Connection c = autoCommit()) {
            return RegistrationJdbc.update(c, "DELETE FROM public.stripe_webhook_events WHERE received_at < ?",
                    Timestamp.from(cutoff));
        } catch (SQLException e) {
            throw new IllegalStateException("Stripe webhook events are unavailable.");
        }
    }

    @Override
    public void recordUnmatchedInvoice(String invoiceId, String subscriptionId, long amountPaidCents, String currency,
            String stripeEventId, Instant receivedAt) {
        if (invoiceId == null || invoiceId.isBlank()) {
            return;
        }
        try (Connection c = autoCommit()) {
            RegistrationJdbc.update(c,
                    "INSERT INTO public.stripe_unmatched_invoices (invoice_id, subscription_id, amount_paid_cents, currency, stripe_event_id, received_at) VALUES (?, ?, ?, ?, ?, ?)",
                    invoiceId.strip(), subscriptionId == null ? "" : subscriptionId, amountPaidCents,
                    currency == null ? "" : currency, stripeEventId == null ? "" : stripeEventId,
                    Timestamp.from(receivedAt == null ? Instant.now() : receivedAt));
        } catch (SQLException e) {
            if (!isDuplicateKey(e)) throw new IllegalStateException("Stripe webhook events are unavailable.");
        }
    }

    @Override
    public void recordUnmatchedInvoice(es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent invoice,
            Instant receivedAt) {
        if (invoice == null || invoice.invoiceId() == null || invoice.invoiceId().isBlank()) {
            return;
        }
        try {
            es.brasatech.fastbite.jpa.billing.BrasatechInvoiceJdbcAdapter.insertUnmatched(
                    new org.springframework.jdbc.core.JdbcTemplate(source), invoice, "NO_LOCATION",
                    receivedAt == null ? Instant.now() : receivedAt);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Stripe webhook events are unavailable.");
        }
    }

    private Connection autoCommit() throws SQLException {
        Connection c = source.getConnection();
        if (!c.getAutoCommit()) c.setAutoCommit(true);
        return c;
    }

    private static boolean isDuplicateKey(SQLException e) {
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }
}
