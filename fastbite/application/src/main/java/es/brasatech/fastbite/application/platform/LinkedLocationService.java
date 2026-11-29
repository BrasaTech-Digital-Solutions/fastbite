package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.tenant.TenantRegistrationPort;
import es.brasatech.fastbite.application.tenant.TenantRegistrationRules;
import es.brasatech.fastbite.application.tenant.TenantSignupService;
import es.brasatech.fastbite.domain.tenant.TenantProvisioningInProgressException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The sandbox's side of setting up a location production created: the same owner and location, so
 * the owner finds it ready when they enter. Doing it again changes nothing.
 *
 * <p>The owner gets no password here: a linked sandbox is entered through production. Sandbox
 * locations have no trial or billing of their own (plan FREE); access follows production.
 */
@Service
public class LinkedLocationService {

    private static final Logger log = LoggerFactory.getLogger(LinkedLocationService.class);

    /** Sandbox locations are never billed: production holds the subscription. */
    static final String SANDBOX_PLAN = "FREE";

    private final TenantLocationService locations;
    private final TenantRegistrationPort registration;
    private final TenantSignupService signup;

    public LinkedLocationService(TenantLocationService locations, TenantRegistrationPort registration,
            TenantSignupService signup) {
        this.locations = locations;
        this.registration = registration;
        this.signup = signup;
    }

    /**
     * @param unusablePassword an encoded password nobody knows, for an owner new to the sandbox
     * @throws IllegalArgumentException if the location belongs to another owner here
     */
    public void receive(SandboxLinkPort.LinkedLocation location, String unusablePassword) {
        String tenant = TenantRegistrationRules.tenantId(location.tenantId());
        String owner = location.ownerUsername();
        TenantRegistrationRules.owner(owner);
        var existing = locations.getLocation(tenant);
        if (existing.isPresent()) {
            if (!owner.equals(existing.get().ownerUsername())) {
                throw new IllegalArgumentException("Location " + tenant + " belongs to another owner in the sandbox");
            }
            syncOwnerContactBestEffort(owner, location);
            return;
        }
        try {
            if (ownerExists(owner)) {
                signup.registerAdditionalLocation(tenant, owner, SANDBOX_PLAN, "link:" + tenant);
            } else {
                String name = location.ownerName() == null || location.ownerName().isBlank() ? owner : location.ownerName();
                signup.registerTenant(tenant, owner, unusablePassword, name, SANDBOX_PLAN);
            }
            syncOwnerContactBestEffort(owner, location);
        } catch (TenantProvisioningInProgressException e) {
            var recheck = locations.getLocation(tenant);
            if (recheck.isPresent() && owner.equals(recheck.get().ownerUsername())) {
                syncOwnerContactBestEffort(owner, location);
                return;
            }
            throw e;
        }
    }

    private void syncOwnerContactBestEffort(String owner, SandboxLinkPort.LinkedLocation location) {
        try {
            registration.syncOwnerContact(owner, location.ownerName(), location.ownerEmail(),
                    location.ownerEmailVerifiedAt(), location.ownerLanguage());
        } catch (RuntimeException e) {
            log.warn("Could not sync owner contact for '{}' during sandbox provisioning: {}", owner, e.getMessage());
        }
    }

    private boolean ownerExists(String owner) {
        try {
            registration.requireActiveOwner(owner);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
