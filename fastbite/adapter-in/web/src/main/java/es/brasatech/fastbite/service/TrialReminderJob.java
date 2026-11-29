package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.mail.AccountMailOutboxPort;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.BillingPort;
import es.brasatech.fastbite.application.tenant.NifTrialPort;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Queues the free-trial reminder emails of production locations, 7 days and 1 day before the trial
 * ends. The reminder is stamped on {@code tenant_billing} and its email queued in one transaction
 * ({@link AccountMailOutboxPort#enqueueTrialReminder}), so it is sent once per trial end even with
 * several instances, and delivered with retries by the account email outbox in the owner's language.
 * Runs from {@code /internal/jobs/run}.
 */
@Component
public class TrialReminderJob {

    private static final Logger log = LoggerFactory.getLogger(TrialReminderJob.class);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    public static final long FIRST_REMINDER_DAYS = 7L;
    public static final long FINAL_REMINDER_DAYS = 1L;

    private final BillingPort billing;
    private final AccountMailOutboxPort outbox;
    private final PlatformEnvironment environment;
    private final boolean inProcess;
    private final Clock clock;
    private final NifTrialPort nifTrials;
    private final ZoneId zone;

    @Autowired
    public TrialReminderJob(
            BillingPort billing,
            AccountMailOutboxPort outbox,
            PlatformEnvironment environment,
            @Value("${fastbite.jobs.in-process:true}") boolean inProcess,
            Clock clock,
            @Autowired(required = false) NifTrialPort nifTrials,
            @Value("${fastbite.orders.time-zone:Europe/Madrid}") String timeZone) {
        this.billing = Objects.requireNonNull(billing, "billing");
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.environment = Objects.requireNonNull(environment, "environment");
        this.inProcess = inProcess;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.nifTrials = nifTrials;
        this.zone = ZoneId.of(timeZone == null || timeZone.isBlank() ? "Europe/Madrid" : timeZone);
    }

    public TrialReminderJob(BillingPort billing, AccountMailOutboxPort outbox, PlatformEnvironment environment,
            boolean inProcess, Clock clock, NifTrialPort nifTrials) {
        this(billing, outbox, environment, inProcess, clock, nifTrials, "Europe/Madrid");
    }

    @Scheduled(initialDelayString = "${fastbite.trial.reminder-initial-delay:PT10M}",
            fixedDelayString = "${fastbite.trial.reminder-interval:PT1H}")
    public void checkTrialReminders() {
        if (!inProcess) {
            return;
        }
        run(clock.instant().plus(VerifactuSubmissionJob.TIME_BUDGET));
    }

    /** @return the number of reminder emails queued */
    public int run(Instant deadline) {
        if (!environment.production()) {
            return 0;
        }
        int queued = 0;
        for (BillingAccount candidate : billing.findAll()) {
            Instant now = clock.instant();
            if (!now.isBefore(deadline)) {
                break;
            }
            if (!due(candidate, now)) {
                continue;
            }
            try {
                if (remind(candidate, now)) queued++;
            } catch (RuntimeException e) {
                log.warn("Trial reminder check failed for {}", candidate.tenantId());
            }
        }
        return queued;
    }

    /**
     * A cheap filter on the billing row alone, so the NIF trial is only read for locations near their end.
     * The rows of locations sharing a NIF carry the NIF's trial start (it is copied on every change).
     */
    private static boolean due(BillingAccount account, Instant now) {
        if (!"LOCAL_TRIAL".equals(account.status()) || account.trialNotStarted()
                || account.isClosed() || account.isContractEnded()) {
            return false;
        }
        Instant end = account.trialEndsAt();
        if (end == null || !end.isAfter(now) || end.isAfter(now.plus(FIRST_REMINDER_DAYS + 1, ChronoUnit.DAYS))) {
            return false;
        }
        return SubscriptionService.remainingTrialDays(end, now) <= FINAL_REMINDER_DAYS
                ? !sentFor(account.trialReminder1dSentAt(), end, 2)
                : !sentFor(account.trialReminder7dSentAt(), end, 8);
    }

    private static boolean sentFor(Instant sentAt, Instant trialEndsAt, long days) {
        return sentAt != null && !sentAt.isBefore(trialEndsAt.minus(days, ChronoUnit.DAYS));
    }

    private boolean remind(BillingAccount account, Instant now) {
        Instant trialEndsAt = trialEndsAt(account);
        if (trialEndsAt == null || !trialEndsAt.isAfter(now)) {
            return false;
        }
        long daysLeft = SubscriptionService.remainingTrialDays(trialEndsAt, now);
        String purpose;
        if (daysLeft <= FINAL_REMINDER_DAYS) {
            purpose = "TRIAL_REMINDER_1D";
        } else if (daysLeft <= FIRST_REMINDER_DAYS && !sentFor(account.trialReminder7dSentAt(), trialEndsAt, 8)) {
            purpose = "TRIAL_REMINDER_7D";
        } else {
            return false;
        }
        String payload = "days=" + daysLeft + ";date=" + DATE.format(trialEndsAt.atZone(zone));
        boolean queued = outbox.enqueueTrialReminder(account.tenantId(), purpose, trialEndsAt, payload, now);
        if (queued) {
            log.info("Queued {} for {} (trial ends {})", purpose, account.tenantId(), trialEndsAt);
        }
        return queued;
    }

    /** The trial end shared by every location with the same NIF; read outside any row lock. */
    private Instant trialEndsAt(BillingAccount account) {
        if (nifTrials != null) {
            var shared = nifTrials.findNifForTenant(account.tenantId()).flatMap(nifTrials::findByNif);
            if (shared.isPresent()) {
                return shared.get().trialEndsAt();
            }
        }
        return account.trialEndsAt();
    }
}
