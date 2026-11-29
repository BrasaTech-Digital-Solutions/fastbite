package es.brasatech.fastbite.application.mail;

import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationGate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;

/** Delivers committed account-email intents; SMTP always runs outside database transactions. */
@Service
public class AccountMailOutboxService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AccountMailOutboxService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AccountMailOutboxPort outbox;
    private final OwnerSetupMailPort mail;
    private final PlatformEnvironment environment;
    private final Clock clock;
    private final String origin;
    private ObjectProvider<VerifactuAuthorizationGate> verifactuGateProvider;

    @Autowired(required = false)
    void setVerifactuGateProvider(ObjectProvider<VerifactuAuthorizationGate> verifactuGateProvider) {
        this.verifactuGateProvider = verifactuGateProvider;
    }
    private ObjectProvider<es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments> invoiceDocuments;

    @Autowired(required = false)
    public void setInvoiceDocuments(ObjectProvider<es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments> invoiceDocuments) {
        this.invoiceDocuments = invoiceDocuments;
    }

    public AccountMailOutboxService(AccountMailOutboxPort outbox, OwnerSetupMailPort mail, PlatformEnvironment environment,
            Clock clock, @Value("${fastbite.public-url:http://localhost:8080}") String origin) {
        this.outbox = outbox; this.mail = mail; this.environment = environment; this.clock = clock;
        this.origin = origin.replaceAll("/+$", "");
    }
    public AccountMailOutboxPort.Cleanup cleanup() { return outbox.cleanup(clock.instant()); }
    public int run(int limit) {
        if (!deliveryAllowed()) return 0;
        int sent = 0;
        for (int i = 0; i < limit; i++) {
            var claim = outbox.claim(clock.instant());
            if (claim.isEmpty()) break;
            if (deliver(claim.get())) sent++;
        }
        return sent;
    }
    public int runSandboxPruning(int limit) {
        if (!sandboxPruningDeliveryAllowed()) return 0;
        int sent = 0;
        for (int i = 0; i < limit; i++) {
            var claim = outbox.claimSandboxPruning(clock.instant());
            if (claim.isEmpty()) break;
            if (deliver(claim.get())) sent++;
        }
        return sent;
    }
    public void runForSetup(String checkoutId) {
        if (!deliveryAllowed()) return;
        outbox.claimForSubject(checkoutId, clock.instant()).ifPresent(this::deliver);
    }
    public void runForSignup(String signupId) {
        if (!deliveryAllowed()) return;
        outbox.claimForSubject(signupId, clock.instant()).ifPresent(this::deliver);
    }
    /** Sends the email of one outbox subject now, such as one of Brasatech's invoices (J52). */
    public void runForSubject(String subjectId) {
        if (!deliveryAllowed() || subjectId == null || subjectId.isBlank()) return;
        outbox.claimForSubject(subjectId.strip(), clock.instant()).ifPresent(this::deliver);
    }
    public void runForLocation(String tenantId) {
        if (!deliveryAllowed() || tenantId == null || tenantId.isBlank()) return;
        outbox.claimForSubject(tenantId.strip(), clock.instant()).ifPresent(this::deliver);
    }
    private boolean deliveryAllowed() {
        return !environment.sandbox() && !TransactionSynchronizationManager.isActualTransactionActive();
    }
    private boolean sandboxPruningDeliveryAllowed() {
        return environment.sandbox() && !TransactionSynchronizationManager.isActualTransactionActive();
    }
    private boolean deliver(AccountMailOutboxPort.Claim item) {
        try {
            byte[] random = new byte[32]; RANDOM.nextBytes(random);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
            var recipient = outbox.issue(item, hash, clock.instant());
            if (recipient.isEmpty()) return false;
            var target = recipient.get();
            switch (item.purpose()) {
                case "OWNER_SETUP" -> mail.sendSetupLink(target.email(), target.username(), origin + "/set-password?token=" + token, target.language());
                case "SIGNUP_VERIFY" -> mail.sendSignupVerification(target.email(), target.username(), origin + "/verify-email?token=" + token, target.language());
                case "STAFF_VERIFY" -> mail.sendOwnerVerification(target.email(), target.username(), origin + "/verify-email?token=" + token, target.language());
                case "PASSWORD_RESET" -> mail.sendPasswordReset(target.email(), target.username(), origin + "/reset-password?token=" + token, target.language());
                case "OWNER_VERIFY" -> mail.sendOwnerVerification(target.email(), target.username(), origin + "/verify-email?token=" + token, target.language());
                case "OWNER_EMAIL_NOTICE" -> mail.sendOwnerEmailNotice(target.email(), target.language());
                case "SIGNUP_NOTICE" -> mail.sendSignupNotice(target.email(), target.language());
                case "VERIFACTU_ON_HOLD" -> {
                    VerifactuAuthorizationGate gate = verifactuGateProvider == null ? null : verifactuGateProvider.getIfAvailable();
                    String holdReason = gate == null ? null : gate.holdReason(item.subjectId()).map(Enum::name).orElse(null);
                    String link = "FISCAL_INCOMPLETE".equals(holdReason)
                            ? origin + "/owner/console?view=location-settings&section=legal&location=" + item.subjectId()
                            : origin + "/owner/console?view=today&location=" + item.subjectId() + "#opening-step-verifactu";
                    mail.sendVerifactuOnHold(target.email(), item.subjectId(),
                            link, target.language(), holdReason);
                }
                case "VERIFACTU_OPENED", "VERIFACTU_OPENED_TRIAL" -> mail.sendVerifactuOpenedWithTrial(target.email(), item.subjectId(),
                        origin + "/owner/console?view=today&location=" + item.subjectId(), target.language());
                case "VERIFACTU_OPENED_FREE" -> mail.sendVerifactuOpenedWithoutTrial(target.email(), item.subjectId(),
                        origin + "/owner/console?view=today&location=" + item.subjectId(), target.language());
                case "VERIFACTU_REOPENED" -> mail.sendVerifactuReopened(target.email(), item.subjectId(),
                        origin + "/owner/console?view=today&location=" + item.subjectId(), target.language());
                case "SANDBOX_PRUNE_IDLE_WARN", "SANDBOX_PRUNE_PROMOTE_WARN1",
                     "SANDBOX_PRUNE_PROMOTE_WARN2", "SANDBOX_PRUNE_PROMOTE_DEADLINE",
                     "SANDBOX_PRUNE_HIDDEN" ->
                        mail.sendSandboxPruningNotice(target.email(), item.subjectId(), item.purpose(),
                                origin + "/owner/console?view=data&section=backup&location=" + item.subjectId(),
                                item.payload(), target.language());
                case "TRIAL_REMINDER_7D", "TRIAL_REMINDER_1D" ->
                        mail.sendTrialReminder(target.email(), item.subjectId(), item.purpose(),
                                origin + "/owner/billing/" + item.subjectId(), item.payload(), target.language());
                case "SANDBOX_PRUNE_LIVE_DROPPED" ->
                        mail.sendSandboxPruningNotice(target.email(), item.subjectId(), item.purpose(),
                                origin + "/owner/console?location=" + item.subjectId(),
                                item.payload(), target.language());
                case "SANDBOX_PRUNE_LIVE_ARCHIVED" ->
                        mail.sendSandboxPruningNotice(target.email(), item.subjectId(), item.purpose(),
                                origin + "/" + item.subjectId() + "/api/backoffice/maintenance/backup",
                                item.payload(), target.language());
                case "BRASATECH_INVOICE" -> {
                    var documents = invoiceDocuments == null ? null : invoiceDocuments.getIfAvailable();
                    var document = documents == null ? null : documents.document(item.subjectId(), target.language()).orElse(null);
                    // No PDF yet (renderer missing): fail, so the outbox retries rather than sending without it
                    if (document == null) throw new IllegalStateException("Invoice PDF unavailable");
                    mail.sendBrasatechInvoice(target.email(), document, origin + "/owner/billing/" + document.tenantId(),
                            target.language());
                }
                default -> throw new IllegalStateException("Unknown account email purpose");
            }
            outbox.sent(item, clock.instant());
            return true;
        } catch (Exception error) {
            // Do not log exception text: mail transports may include recipient or message contents.
            String state = "UNKNOWN";
            try {
                state = outbox.failed(item, clock.instant());
            } finally {
                log.warn("Account email delivery failed: outbox={} purpose={} attempt={} error={} state={}",
                        item.id(), item.purpose(), item.attempts(), error.getClass().getSimpleName(), state);
            }
            return false;
        }
    }
}
