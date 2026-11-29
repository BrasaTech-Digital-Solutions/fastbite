package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.tenant.BillingPort;
import es.brasatech.fastbite.application.tenant.StripeWebhookEventPort;
import es.brasatech.fastbite.application.tenant.StripeWebhookEventPort.Claim;
import es.brasatech.fastbite.application.tenant.TenantSignupService;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = es.brasatech.fastbite.jpa.TestConfig.class)
class StripeWebhookEventJdbcAdapterTest {

    @Autowired
    private StripeWebhookEventPort webhookEvents;

    @Autowired
    private BillingPort billing;

    @Autowired
    private TenantSignupService signup;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void tryClaimAcceptsFirstDeliveryRejectsDuplicateAndReleaseAllowsRetry() {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        assertThat(webhookEvents.tryClaim("evt_dup_1", "invoice.paid", now)).isEqualTo(Claim.CLAIMED);
        assertThat(webhookEvents.tryClaim("evt_dup_1", "invoice.paid", now.plusSeconds(5))).isEqualTo(Claim.IN_FLIGHT);

        webhookEvents.release("evt_dup_1");
        assertThat(webhookEvents.tryClaim("evt_dup_1", "invoice.paid", now.plusSeconds(10))).isEqualTo(Claim.CLAIMED);
    }

    @Test
    void processedEventsStayDuplicatesAndOnlyStaleUnfinishedClaimsAreTakenOver() {
        Instant now = Instant.parse("2026-11-29T11:00:00Z");
        assertThat(webhookEvents.tryClaim("evt_done_1", "customer.subscription.updated", now)).isEqualTo(Claim.CLAIMED);
        webhookEvents.markProcessed("evt_done_1", now.plusSeconds(1));
        // Processed: a duplicate even long after, and release no longer removes it.
        webhookEvents.release("evt_done_1");
        assertThat(webhookEvents.tryClaim("evt_done_1", "customer.subscription.updated", now.plus(1, ChronoUnit.HOURS))).isEqualTo(Claim.DONE);

        // Unfinished claim of a crashed instance: refused while fresh, taken over once stale.
        assertThat(webhookEvents.tryClaim("evt_crash_1", "invoice.paid", now)).isEqualTo(Claim.CLAIMED);
        assertThat(webhookEvents.tryClaim("evt_crash_1", "invoice.paid", now.plus(StripeWebhookEventPort.STALE_CLAIM).minusSeconds(1))).isEqualTo(Claim.IN_FLIGHT);
        assertThat(webhookEvents.tryClaim("evt_crash_1", "invoice.paid", now.plus(StripeWebhookEventPort.STALE_CLAIM).plusSeconds(1))).isEqualTo(Claim.CLAIMED);
        assertThat(webhookEvents.tryClaim("evt_crash_1", "invoice.paid", now.plus(StripeWebhookEventPort.STALE_CLAIM).plusSeconds(2))).isEqualTo(Claim.IN_FLIGHT);
    }

    @Test
    void aCopyWhileInFlightIsRefusedThenTheRetryAfterAFailureIsProcessed() {
        Instant now = Instant.parse("2026-11-29T12:00:00Z");
        // Delivery A claims the event and is still running when copy B arrives.
        assertThat(webhookEvents.tryClaim("evt_race_1", "invoice.paid", now)).isEqualTo(Claim.CLAIMED);
        assertThat(webhookEvents.tryClaim("evt_race_1", "invoice.paid", now.plusSeconds(1))).isEqualTo(Claim.IN_FLIGHT);
        // A fails and releases its claim; Stripe's later retry is processed and then done.
        webhookEvents.release("evt_race_1");
        assertThat(webhookEvents.tryClaim("evt_race_1", "invoice.paid", now.plusSeconds(60))).isEqualTo(Claim.CLAIMED);
        webhookEvents.markProcessed("evt_race_1", now.plusSeconds(61));
        assertThat(webhookEvents.tryClaim("evt_race_1", "invoice.paid", now.plusSeconds(120))).isEqualTo(Claim.DONE);
    }

    @Test
    void unmatchedPaidInvoicesAreKeptOnceForReconciliation() {
        Instant now = Instant.parse("2026-11-29T12:30:00Z");
        webhookEvents.recordUnmatchedInvoice("in_unmatched_1", "sub_orphan", 5929L, "eur", "evt_u1", now);
        webhookEvents.recordUnmatchedInvoice("in_unmatched_1", "sub_orphan", 5929L, "eur", "evt_u2", now.plusSeconds(5));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM public.stripe_unmatched_invoices WHERE invoice_id = 'in_unmatched_1'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT amount_paid_cents FROM public.stripe_unmatched_invoices WHERE invoice_id = 'in_unmatched_1'", Long.class)).isEqualTo(5929L);
    }

    @Test
    void purgeDeletesOnlyEventsOlderThanTheCutoff() {
        Instant old = Instant.parse("2026-09-01T10:00:00Z");
        Instant recent = Instant.parse("2026-11-28T10:00:00Z");
        assertThat(webhookEvents.tryClaim("evt_purge_old", "invoice.paid", old)).isEqualTo(Claim.CLAIMED);
        assertThat(webhookEvents.tryClaim("evt_purge_new", "invoice.paid", recent)).isEqualTo(Claim.CLAIMED);
        assertThat(webhookEvents.purgeOlderThan(recent.minus(StripeWebhookEventPort.RETENTION))).isGreaterThanOrEqualTo(1);
        assertThat(webhookEvents.tryClaim("evt_purge_new", "invoice.paid", recent.plusSeconds(1))).isEqualTo(Claim.IN_FLIGHT);
        assertThat(webhookEvents.tryClaim("evt_purge_old", "invoice.paid", recent.plusSeconds(1))).isEqualTo(Claim.CLAIMED);
    }

    @Test
    void billingJdbcAdapterPersistsTrialReminderTimestamps() {
        signup.registerTenant("f2premindertest", "f2preminderowner", "hash", "Owner");
        Instant sent7d = Instant.parse("2026-11-24T09:00:00Z").truncatedTo(ChronoUnit.SECONDS);
        Instant sent1d = Instant.parse("2026-11-30T09:00:00Z").truncatedTo(ChronoUnit.SECONDS);

        billing.updateLocked("f2premindertest", acc -> acc.withTrialReminders(sent7d, sent1d));
        BillingAccount loaded = billing.find("f2premindertest").orElseThrow();

        assertThat(loaded.trialReminder7dSentAt()).isEqualTo(sent7d);
        assertThat(loaded.trialReminder1dSentAt()).isEqualTo(sent1d);
    }
}
