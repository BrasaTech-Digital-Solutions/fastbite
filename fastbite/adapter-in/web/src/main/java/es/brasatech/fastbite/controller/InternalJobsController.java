package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.tenant.MarketingUnsubscribeLink;
import es.brasatech.fastbite.application.tenant.PendingSignupService;
import es.brasatech.fastbite.application.mail.AccountMailOutboxService;
import es.brasatech.fastbite.application.platform.JobRunHistoryPort;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.PromotionService;
import es.brasatech.fastbite.application.tenant.StripeWebhookEventPort;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService;
import es.brasatech.fastbite.application.verifactu.VerifactuNotificationService;
import es.brasatech.fastbite.service.ContractLifecycleJob;
import es.brasatech.fastbite.service.FiscalIssuerBackfillJob;
import es.brasatech.fastbite.service.LocationEraseJob;
import es.brasatech.fastbite.service.OwnerDeletionJob;
import es.brasatech.fastbite.service.SandboxDeletionSyncJob;
import es.brasatech.fastbite.service.SandboxExceptionSyncJob;
import es.brasatech.fastbite.service.SandboxOwnerDeletionSyncJob;
import es.brasatech.fastbite.service.SandboxProvisioningJob;
import es.brasatech.fastbite.service.SandboxPruningJob;
import es.brasatech.fastbite.service.SandboxSessionInvalidationJob;
import es.brasatech.fastbite.service.TrialReminderJob;
import es.brasatech.fastbite.service.VerifactuSubmissionJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Runs the environment's background jobs inside an HTTP request, for Cloud Scheduler on Cloud Run
 * (where CPU is allocated only during requests). Answered only when {@code FASTBITE_JOBS_SECRET} is
 * configured and sent in {@code X-FastBite-Jobs-Secret}; sessions and roles grant no access.
 */
@RestController
@Slf4j
public class InternalJobsController {

    public static final String SECRET_HEADER = "X-FastBite-Jobs-Secret";
    static final int MIN_SECRET_LENGTH = 32;

    public record JobRunSummary(
            int sandboxProvisioned,
            int verifactuSubmitted,
            int verifactuLocationsChecked,
            int verifactuLocationsRemaining,
            int fiscalIssuersBackfilled,
            int contractLifecycleActions,
            int promotionsSwept,
            int accountTokensDeleted,
            int accountEmailLimitsDeleted,
            int accountEmailOutboxDeleted,
            // VERI*FACTU authorisation reconciliation & webhook event retention
            int verifactuAuthorizationsChecked,
            int verifactuAuthorizationsUpdated,
            int digitalSignWebhookEventsPurged) {
        public JobRunSummary(
                int sandboxProvisioned,
                int verifactuSubmitted,
                int verifactuLocationsChecked,
                int verifactuLocationsRemaining,
                int fiscalIssuersBackfilled,
                int contractLifecycleActions,
                int promotionsSwept,
                int accountTokensDeleted,
                int accountEmailLimitsDeleted,
                int accountEmailOutboxDeleted) {
            this(sandboxProvisioned, verifactuSubmitted, verifactuLocationsChecked, verifactuLocationsRemaining,
                    fiscalIssuersBackfilled, contractLifecycleActions, promotionsSwept,
                    accountTokensDeleted, accountEmailLimitsDeleted, accountEmailOutboxDeleted, 0, 0, 0);
        }
        public JobRunSummary(
                int sandboxProvisioned,
                int verifactuSubmitted,
                int verifactuLocationsChecked,
                int verifactuLocationsRemaining,
                int fiscalIssuersBackfilled,
                int contractLifecycleActions) {
            this(sandboxProvisioned, verifactuSubmitted, verifactuLocationsChecked, verifactuLocationsRemaining,
                    fiscalIssuersBackfilled, contractLifecycleActions, 0, 0, 0, 0, 0, 0, 0);
        }
        public JobRunSummary(
                int sandboxProvisioned,
                int verifactuSubmitted,
                int verifactuLocationsChecked,
                int verifactuLocationsRemaining,
                int fiscalIssuersBackfilled) {
            this(sandboxProvisioned, verifactuSubmitted, verifactuLocationsChecked, verifactuLocationsRemaining,
                    fiscalIssuersBackfilled, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    private final SandboxProvisioningJob sandboxProvisioning;
    private final VerifactuSubmissionJob verifactuSubmission;
    private final FiscalIssuerBackfillJob fiscalIssuerBackfill;
    private final ContractLifecycleJob contractLifecycle;
    private final PromotionService promotionService;
    private final AccountMailOutboxService accountMail;
    private final PendingSignupService pendingSignup;
    // VERI*FACTU authorisation reconciliation & webhook event retention
    private final VerifactuAuthorizationService verifactuAuthorizations;
    private final VerifactuNotificationService verifactuNotifications;
    private final SandboxDeletionSyncJob sandboxDeletionSync;
    private final SandboxExceptionSyncJob sandboxExceptionSync;
    private final SandboxSessionInvalidationJob sandboxSessionInvalidation;
    private final LocationEraseJob locationEraseJob;
    private final SandboxPruningJob sandboxPruningJob;
    private final String secret;
    private final Clock clock;
    private JobRunHistoryPort jobRunHistory;
    private OwnerDeletionJob ownerDeletionJob;
    private SandboxOwnerDeletionSyncJob sandboxOwnerDeletionSync;
    private PlatformLink platformLink;
    private PlatformEnvironment platformEnvironment;
    private TrialReminderJob trialReminderJob;
    private StripeWebhookEventPort stripeWebhookEvents;

    @Autowired(required = false)
    public void setTrialReminderJob(TrialReminderJob trialReminderJob) {
        this.trialReminderJob = trialReminderJob;
    }

    @Autowired(required = false)
    public void setStripeWebhookEvents(StripeWebhookEventPort stripeWebhookEvents) {
        this.stripeWebhookEvents = stripeWebhookEvents;
    }

    @Autowired(required = false)
    public void setPlatformLink(PlatformLink platformLink) {
        this.platformLink = platformLink;
    }

    @Autowired(required = false)
    public void setPlatformEnvironment(PlatformEnvironment platformEnvironment) {
        this.platformEnvironment = platformEnvironment;
    }

    @Autowired(required = false)
    public void setJobRunHistory(JobRunHistoryPort jobRunHistory) {
        this.jobRunHistory = jobRunHistory;
    }

    @Autowired(required = false)
    public void setOwnerDeletionJob(OwnerDeletionJob ownerDeletionJob) {
        this.ownerDeletionJob = ownerDeletionJob;
    }

    @Autowired(required = false)
    public void setSandboxOwnerDeletionSync(SandboxOwnerDeletionSyncJob sandboxOwnerDeletionSync) {
        this.sandboxOwnerDeletionSync = sandboxOwnerDeletionSync;
    }

    @Autowired
    public InternalJobsController(SandboxProvisioningJob sandboxProvisioning,
            VerifactuSubmissionJob verifactuSubmission,
            FiscalIssuerBackfillJob fiscalIssuerBackfill,
            ContractLifecycleJob contractLifecycle,
            @Autowired(required = false) PromotionService promotionService,
            @Autowired(required = false) AccountMailOutboxService accountMail,
            @Autowired(required = false) PendingSignupService pendingSignup,
            @Autowired(required = false) VerifactuAuthorizationService verifactuAuthorizations,
            @Autowired(required = false) VerifactuNotificationService verifactuNotifications,
            @Autowired(required = false) SandboxDeletionSyncJob sandboxDeletionSync,
            @Autowired(required = false) SandboxExceptionSyncJob sandboxExceptionSync,
            @Autowired(required = false) SandboxSessionInvalidationJob sandboxSessionInvalidation,
            @Autowired(required = false) LocationEraseJob locationEraseJob,
            @Autowired(required = false) SandboxPruningJob sandboxPruningJob,
            @Value("${fastbite.jobs.secret:}") String secret,
            Clock clock) {
        this.sandboxProvisioning = sandboxProvisioning;
        this.verifactuSubmission = verifactuSubmission;
        this.fiscalIssuerBackfill = fiscalIssuerBackfill;
        this.contractLifecycle = contractLifecycle;
        this.promotionService = promotionService;
        this.accountMail = accountMail;
        this.pendingSignup = pendingSignup;
        this.verifactuAuthorizations = verifactuAuthorizations;
        this.verifactuNotifications = verifactuNotifications;
        this.sandboxDeletionSync = sandboxDeletionSync;
        this.sandboxExceptionSync = sandboxExceptionSync;
        this.sandboxSessionInvalidation = sandboxSessionInvalidation;
        this.locationEraseJob = locationEraseJob;
        this.sandboxPruningJob = sandboxPruningJob;
        this.secret = secret == null || secret.isBlank() ? null : secret;
        this.clock = clock;
        if (this.secret != null && this.secret.length() < MIN_SECRET_LENGTH) {
            throw new IllegalStateException("FASTBITE_JOBS_SECRET must have at least " + MIN_SECRET_LENGTH
                    + " characters when set");
        }
    }

    public InternalJobsController(SandboxProvisioningJob sandboxProvisioning,
            VerifactuSubmissionJob verifactuSubmission,
            FiscalIssuerBackfillJob fiscalIssuerBackfill,
            ContractLifecycleJob contractLifecycle,
            PromotionService promotionService,
            AccountMailOutboxService accountMail,
            PendingSignupService pendingSignup,
            VerifactuAuthorizationService verifactuAuthorizations,
            VerifactuNotificationService verifactuNotifications,
            SandboxDeletionSyncJob sandboxDeletionSync,
            SandboxExceptionSyncJob sandboxExceptionSync,
            LocationEraseJob locationEraseJob,
            SandboxPruningJob sandboxPruningJob,
            String secret,
            Clock clock) {
        this(sandboxProvisioning, verifactuSubmission, fiscalIssuerBackfill, contractLifecycle, promotionService,
                accountMail, pendingSignup, verifactuAuthorizations, verifactuNotifications, sandboxDeletionSync,
                sandboxExceptionSync, null, locationEraseJob, sandboxPruningJob, secret, clock);
    }

    public InternalJobsController(SandboxProvisioningJob sandboxProvisioning,
            VerifactuSubmissionJob verifactuSubmission,
            FiscalIssuerBackfillJob fiscalIssuerBackfill,
            ContractLifecycleJob contractLifecycle,
            PromotionService promotionService,
            AccountMailOutboxService accountMail,
            PendingSignupService pendingSignup,
            VerifactuAuthorizationService verifactuAuthorizations,
            VerifactuNotificationService verifactuNotifications,
            SandboxDeletionSyncJob sandboxDeletionSync,
            SandboxExceptionSyncJob sandboxExceptionSync,
            LocationEraseJob locationEraseJob,
            String secret,
            Clock clock) {
        this(sandboxProvisioning, verifactuSubmission, fiscalIssuerBackfill, contractLifecycle,
                promotionService, accountMail, pendingSignup, verifactuAuthorizations, verifactuNotifications,
                sandboxDeletionSync, sandboxExceptionSync, locationEraseJob, null, secret, clock);
    }

    public InternalJobsController(SandboxProvisioningJob sandboxProvisioning,
            VerifactuSubmissionJob verifactuSubmission,
            FiscalIssuerBackfillJob fiscalIssuerBackfill,
            ContractLifecycleJob contractLifecycle,
            PromotionService promotionService,
            AccountMailOutboxService accountMail,
            PendingSignupService pendingSignup,
            VerifactuAuthorizationService verifactuAuthorizations,
            VerifactuNotificationService verifactuNotifications,
            SandboxDeletionSyncJob sandboxDeletionSync,
            LocationEraseJob locationEraseJob,
            String secret,
            Clock clock) {
        this(sandboxProvisioning, verifactuSubmission, fiscalIssuerBackfill, contractLifecycle,
                promotionService, accountMail, pendingSignup, verifactuAuthorizations, verifactuNotifications,
                sandboxDeletionSync, null, locationEraseJob, secret, clock);
    }

    public InternalJobsController(SandboxProvisioningJob sandboxProvisioning,
            VerifactuSubmissionJob verifactuSubmission,
            FiscalIssuerBackfillJob fiscalIssuerBackfill,
            ContractLifecycleJob contractLifecycle,
            PromotionService promotionService,
            AccountMailOutboxService accountMail,
            PendingSignupService pendingSignup,
            VerifactuAuthorizationService verifactuAuthorizations,
            VerifactuNotificationService verifactuNotifications,
            SandboxDeletionSyncJob sandboxDeletionSync,
            String secret,
            Clock clock) {
        this(sandboxProvisioning, verifactuSubmission, fiscalIssuerBackfill, contractLifecycle,
                promotionService, accountMail, pendingSignup, verifactuAuthorizations, verifactuNotifications,
                sandboxDeletionSync, null, secret, clock);
    }

    public InternalJobsController(SandboxProvisioningJob sandboxProvisioning,
            VerifactuSubmissionJob verifactuSubmission,
            FiscalIssuerBackfillJob fiscalIssuerBackfill,
            ContractLifecycleJob contractLifecycle,
            PromotionService promotionService,
            AccountMailOutboxService accountMail,
            PendingSignupService pendingSignup,
            VerifactuAuthorizationService verifactuAuthorizations,
            VerifactuNotificationService verifactuNotifications,
            String secret,
            Clock clock) {
        this(sandboxProvisioning, verifactuSubmission, fiscalIssuerBackfill, contractLifecycle,
                promotionService, accountMail, pendingSignup, verifactuAuthorizations, verifactuNotifications,
                null, null, secret, clock);
    }

    public InternalJobsController(SandboxProvisioningJob sandboxProvisioning,
            VerifactuSubmissionJob verifactuSubmission,
            FiscalIssuerBackfillJob fiscalIssuerBackfill,
            String secret) {
        this(sandboxProvisioning, verifactuSubmission, fiscalIssuerBackfill, null, null, null, null, null, null, null, null, secret, Clock.systemUTC());
    }

    InternalJobsController(SandboxProvisioningJob sandboxProvisioning,
            VerifactuSubmissionJob verifactuSubmission,
            FiscalIssuerBackfillJob fiscalIssuerBackfill,
            String secret, Clock clock) {
        this(sandboxProvisioning, verifactuSubmission, fiscalIssuerBackfill, null, null, null, null, null, null, null, null, secret, clock);
    }

    @PostMapping("/internal/jobs/run")
    public ResponseEntity<JobRunSummary> run(
            @RequestHeader(value = SECRET_HEADER, required = false) String header) {
        if (secret == null) {
            return ResponseEntity.notFound().build();
        }
        if (!authorized(header)) {
            log.warn("Refused a jobs call without a valid {}", SECRET_HEADER);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        Instant deadline = clock.instant().plus(VerifactuSubmissionJob.TIME_BUDGET);
        if (pendingSignup != null) {
            runTracked("pending_signup_expire", () -> {
                pendingSignup.expire();
                return "ok";
            });
        }
        if (accountMail != null) {
            runTracked("account_mail_outbox", () -> {
                accountMail.run(5);
                return "batch=5";
            });
        }
        var cleaned = accountMail == null ? null : runTrackedValue("account_mail_cleanup", accountMail::cleanup,
                c -> c == null ? "ok" : "tokens=" + c.tokens() + ", limits=" + c.limits() + ", outbox=" + c.outbox());
        if (locationEraseJob != null) {
            runTracked("location_erase", () -> {
                locationEraseJob.run();
                return "ok";
            });
        }
        if (ownerDeletionJob != null) {
            runTracked("owner_deletion_erase", () -> "erased=" + ownerDeletionJob.run());
        }
        boolean linked = platformLink != null && platformLink.linked();
        boolean isSandboxEnv = platformEnvironment != null && platformEnvironment.sandbox();
        if (sandboxDeletionSync != null) {
            if (linked) {
                runTracked("sandbox_deletion_sync", () -> {
                    sandboxDeletionSync.run(deadline);
                    return "ok";
                });
            } else {
                sandboxDeletionSync.run(deadline);
            }
        }
        if (sandboxOwnerDeletionSync != null) {
            if (linked) {
                runTracked("sandbox_owner_deletion_sync", () -> "synced=" + sandboxOwnerDeletionSync.run(deadline));
            } else {
                sandboxOwnerDeletionSync.run(deadline);
            }
        }
        int provisioned = linked
                ? runTrackedValue("sandbox_provisioning", () -> sandboxProvisioning.run(deadline),
                        n -> "provisioned=" + n)
                : sandboxProvisioning.run(deadline);
        if (sandboxExceptionSync != null) {
            if (linked) {
                runTracked("sandbox_exception_sync", () -> {
                    sandboxExceptionSync.run(deadline);
                    return "ok";
                });
            } else {
                sandboxExceptionSync.run(deadline);
            }
        }
        if (sandboxSessionInvalidation != null) {
            if (linked) {
                runTracked("sandbox_session_invalidation", () -> {
                    sandboxSessionInvalidation.run(deadline);
                    return "ok";
                });
            } else {
                sandboxSessionInvalidation.run(deadline);
            }
        }
        VerifactuSubmissionJob.Summary verifactu = runTrackedValue("verifactu_submission",
                () -> verifactuSubmission.run(deadline),
                v -> "submitted=" + v.submitted() + ", checked=" + v.locationsChecked() + ", remaining=" + v.locationsRemaining());
        int backfilled = runTrackedValue("fiscal_issuer_backfill", () -> fiscalIssuerBackfill.run(deadline),
                n -> "backfilled=" + n);
        int contractActions = contractLifecycle != null
                ? runTrackedValue("contract_lifecycle", () -> contractLifecycle.run(deadline), n -> "actions=" + n)
                : 0;
        int promotionsSwept = promotionService != null
                ? runTrackedValue("promotions_sweep", promotionService::sweep, n -> "swept=" + n)
                : 0;
        // VERI*FACTU authorisation reconciliation & webhook event retention
        VerifactuAuthorizationService.ReconcileSummary verifactuAuth = verifactuAuthorizations != null
                ? runTrackedValue("verifactu_authorizations", () -> verifactuAuthorizations.reconcile(deadline),
                        v -> "checked=" + v.checked() + ", updated=" + v.updated() + ", purged=" + v.webhookEventsPurged())
                : VerifactuAuthorizationService.ReconcileSummary.EMPTY;
        if (verifactuNotifications != null) {
            runTracked("verifactu_notifications", () -> {
                verifactuNotifications.sweep();
                return "ok";
            });
        }
        if (trialReminderJob != null && platformEnvironment != null && platformEnvironment.production()) {
            // Queued here, delivered by account_mail_post_run below.
            runTracked("trial_reminders", () -> "queued=" + trialReminderJob.run(deadline));
        }
        if (stripeWebhookEvents != null) {
            runTracked("stripe_webhook_events_purge",
                    () -> "purged=" + stripeWebhookEvents.purgeOlderThan(clock.instant().minus(StripeWebhookEventPort.RETENTION)));
        }
        if (sandboxPruningJob != null) {
            if (isSandboxEnv) {
                runTracked("sandbox_pruning", () -> {
                    sandboxPruningJob.run(deadline);
                    return "ok";
                });
            } else {
                sandboxPruningJob.run(deadline);
            }
        }
        if (accountMail != null) {
            runTracked("account_mail_post_run", () -> {
                accountMail.run(10);
                accountMail.runSandboxPruning(10);
                return "batch=10";
            });
        }
        return ResponseEntity.ok(new JobRunSummary(
                provisioned,
                verifactu.submitted(),
                verifactu.locationsChecked(),
                verifactu.locationsRemaining(),
                backfilled,
                contractActions,
                promotionsSwept,
                cleaned == null ? 0 : cleaned.tokens(),
                cleaned == null ? 0 : cleaned.limits(),
                cleaned == null ? 0 : cleaned.outbox(),
                verifactuAuth.checked(),
                verifactuAuth.updated(),
                verifactuAuth.webhookEventsPurged()));
    }

    @GetMapping(value = "/internal/jobs/unsubscribe-token", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> issueUnsubscribeToken(
            @RequestHeader(value = SECRET_HEADER, required = false) String header,
            @RequestParam(value = "username", required = false) String username) {
        if (secret == null) {
            return ResponseEntity.notFound().build();
        }
        if (!authorized(header)) {
            log.warn("Refused an unsubscribe-token call without a valid {}", SECRET_HEADER);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (username == null || username.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        return new MarketingUnsubscribeLink(secret, "http://localhost:8080")
                .issueToken(username.trim())
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    private void runTracked(String jobName, Supplier<String> action) {
        Instant started = clock.instant();
        try {
            String summary = action.get();
            recordJob(jobName, started, "OK", summary, null);
        } catch (RuntimeException e) {
            recordJob(jobName, started, "ERROR", null, e.getMessage());
            throw e;
        }
    }

    private <T> T runTrackedValue(String jobName, Supplier<T> action, Function<T, String> summarizer) {
        Instant started = clock.instant();
        try {
            T result = action.get();
            recordJob(jobName, started, "OK", summarizer.apply(result), null);
            return result;
        } catch (RuntimeException e) {
            recordJob(jobName, started, "ERROR", null, e.getMessage());
            throw e;
        }
    }

    private void recordJob(String jobName, Instant started, String status, String summary, String error) {
        if (jobRunHistory == null) {
            return;
        }
        try {
            long durationMs = Math.max(0L, Duration.between(started, clock.instant()).toMillis());
            jobRunHistory.record(jobName, clock.instant(), status, summary, error, durationMs);
        } catch (RuntimeException e) {
            log.debug("Could not persist job_last_runs for {}: {}", jobName, e.getMessage());
        }
    }

    private boolean authorized(String header) {
        if (header == null) {
            return false;
        }
        return MessageDigest.isEqual(
                secret.getBytes(StandardCharsets.UTF_8),
                header.getBytes(StandardCharsets.UTF_8));
    }
}
