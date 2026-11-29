package es.brasatech.fastbite.security;

import es.brasatech.fastbite.application.office.UserService;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import es.brasatech.fastbite.domain.user.UserDto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Signs users in against the right schema:
 * outside a restaurant, or as the owner of the current restaurant, against the platform schema;
 * otherwise against the current restaurant's staff accounts.
 *
 * <p>A linked sandbox takes no owner's password: owners enter it through production's sign-in link.
 */
@Service
@Slf4j
public class UserDetailsServiceImpl implements UserDetailsService {

    private final UserService userService;
    private final TenantLocationService tenantLocationService;
    private final boolean ownersEnterThroughProduction;
    private final SandboxPruningService sandboxPruning;

    @Autowired
    public UserDetailsServiceImpl(UserService userService, TenantLocationService tenantLocationService,
            PlatformLink link, @Autowired(required = false) SandboxPruningService sandboxPruning) {
        this.userService = userService;
        this.tenantLocationService = tenantLocationService;
        this.ownersEnterThroughProduction = link.linkedSandbox();
        this.sandboxPruning = sandboxPruning;
    }

    public UserDetailsServiceImpl(UserService userService, TenantLocationService tenantLocationService,
            PlatformLink link) {
        this(userService, tenantLocationService, link, null);
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        String lookup = username == null ? "" : username.trim();
        String tenantId = TenantContext.getCurrentTenant();
        if (tenantId != null && sandboxPruning != null && sandboxPruning.isSleeping(tenantId)) {
            SandboxPruningService.WakeResult wake = inPlatformSchema(() -> sandboxPruning.ensureAwake(tenantId, null));
            if (wake == SandboxPruningService.WakeResult.IN_PROGRESS
                    || wake == SandboxPruningService.WakeResult.FAILED) {
                throw new UsernameNotFoundException("Sandbox is waking up: " + tenantId);
            }
        }
        Optional<UserDto> platformUser = inPlatformSchema(() -> userService.findByUsername(lookup));
        // Preserve existing restaurant usernames, including legacy names containing @.
        if (platformUser.isEmpty() && tenantId != null) {
            Optional<UserDto> staff = userService.findByUsername(lookup);
            if (staff.isPresent()) return toUserDetails(staff.get(), tenantId);
        }
        if (platformUser.isEmpty()) {
            platformUser = inPlatformSchema(() -> userService.findByVerifiedEmail(lookup));
        }

        if (tenantId == null || platformUser.filter(u -> tenantLocationService.isOwnerOf(u.username(), tenantId)).isPresent()) {
            log.debug("Signing in platform account {}", lookup);
            if (ownersEnterThroughProduction && platformUser.filter(UserDto::isOwner).isPresent()) {
                log.info("Refused password sign-in of owner {}: this sandbox is entered through production", lookup);
                throw new UsernameNotFoundException("Owners enter the sandbox through production");
            }
            return platformUser.map(u -> toUserDetails(u, null))
                    .orElseThrow(() -> new UsernameNotFoundException("User not found: " + lookup));
        }

        log.debug("Signing in staff account {} of tenant {}", lookup, tenantId);
        return userService.findByUsername(lookup)
                .map(u -> toUserDetails(u, tenantId))
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + lookup));
    }

    private <T> T inPlatformSchema(Supplier<T> query) {
        String tenantId = TenantContext.getCurrentTenant();
        TenantContext.clear();
        try {
            return query.get();
        } finally {
            if (tenantId != null) {
                TenantContext.setCurrentTenant(tenantId);
            }
        }
    }

    private static TenantUser toUserDetails(UserDto user, String homeTenantId) {
        return new TenantUser(
                user.username(),
                user.password(),
                user.active(),
                user.roles().stream().map(role -> new SimpleGrantedAuthority("ROLE_" + role.name())).toList(),
                homeTenantId);
    }
}
