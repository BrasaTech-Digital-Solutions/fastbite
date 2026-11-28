package es.brasatech.fastbite.application.office;

import es.brasatech.fastbite.application.mail.AccountMailOutboxService;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.application.tenant.PendingSignupService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Optional;

@Service
public class OwnerEmailService {
    private final OwnerEmailPort owners;
    private final PendingSignupService signup;
    private final AccountMailOutboxService mail;
    private final Clock clock;
    private final PlatformLink link;
    private final SandboxLinkPort sandboxLink;

    @Autowired
    public OwnerEmailService(OwnerEmailPort owners, PendingSignupService signup, AccountMailOutboxService mail, Clock clock,
            @Autowired(required = false) PlatformLink link,
            @Autowired(required = false) SandboxLinkPort sandboxLink) {
        this.owners = owners;
        this.signup = signup;
        this.mail = mail;
        this.clock = clock;
        this.link = link;
        this.sandboxLink = sandboxLink;
    }

    public OwnerEmailService(OwnerEmailPort owners, PendingSignupService signup, AccountMailOutboxService mail, Clock clock) {
        this(owners, signup, mail, clock, null, null);
    }

    public Optional<OwnerEmailPort.Status> status(String username) { return owners.status(username); }
    public void request(String username, String address, String language) {
        noOuterTransaction();
        String email = signup.normalizeEmail(address);
        if (owners.request(username, email, language, clock.instant())) deliver(username);
    }
    public void resend(String username) { noOuterTransaction(); if (owners.resend(username, clock.instant())) deliver(username); }
    private void deliver(String username) {
        owners.status(username).ifPresent(owner -> { try { mail.runForSignup(owner.id()); } catch (RuntimeException ignored) { } });
    }
    private static void noOuterTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Owner email operations must not run inside an outer transaction");
    }
    public boolean verify(String token) {
        noOuterTransaction();
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) return false;
        try {
            var ownerId = owners.verify(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8))), clock.instant());
            ownerId.ifPresent(id -> {
                try { mail.runForSignup(id); } catch (RuntimeException ignored) { }
                syncVerifiedContactToSandbox(id);
            });
            return ownerId.isPresent();
        }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private void syncVerifiedContactToSandbox(String ownerId) {
        if (link == null || !link.linkedProduction() || sandboxLink == null) {
            return;
        }
        try {
            owners.findContactById(ownerId).ifPresent(contact ->
                    sandboxLink.syncOwnerProfile(
                            contact.username(), contact.fullName(), contact.email(),
                            contact.emailVerifiedAt(), contact.language()));
        } catch (RuntimeException ignored) {
            // Best-effort: SandboxEntryService also syncs contact on next sandbox open.
        }
    }
}
