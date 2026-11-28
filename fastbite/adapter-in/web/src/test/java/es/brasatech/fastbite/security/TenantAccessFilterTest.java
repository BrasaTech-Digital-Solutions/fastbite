package es.brasatech.fastbite.security;

import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;

import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TenantAccessFilterTest {

    private final TenantLocationService tenantLocationService = mock(TenantLocationService.class);
    private final TenantAccessFilter filter = new TenantAccessFilter(tenantLocationService);

    private static Authentication login(String username, String homeTenantId, String... roles) {
        List<GrantedAuthority> authorities = AuthorityUtils.createAuthorityList(roles);
        TenantUser user = new TenantUser(username, "hash", true, authorities, homeTenantId);
        return UsernamePasswordAuthenticationToken.authenticated(user, null, authorities);
    }

    private static List<String> roles(Authentication authentication) {
        return authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
    }

    @Test
    void staffKeepTheirRolesInTheirOwnRestaurant() {
        Authentication cashier = login("ana", "pizza", "ROLE_CASHIER");

        assertThat(filter.scope(cashier, "pizza")).isSameAs(cashier);
        assertThat(filter.scope(cashier, "PIZZA")).isSameAs(cashier);
    }

    @Test
    void staffAreAnonymousInOtherRestaurantsAndOnPlatformPages() {
        Authentication admin = login("ana", "pizza", "ROLE_ADMIN");

        assertThat(filter.scope(admin, "burger")).isNull();
        assertThat(filter.scope(admin, null)).isNull();
    }

    @Test
    void staffAccountsNeverActAsOwners() {
        Authentication fakeOwner = login("bob", "pizza", "ROLE_OWNER", "ROLE_ADMIN");

        assertThat(roles(filter.scope(fakeOwner, "pizza"))).containsExactly("ROLE_ADMIN");
    }

    @Test
    void ownersBecomeAdminInRestaurantsTheyOwn() {
        when(tenantLocationService.isOwnerOf("alice", "pizza")).thenReturn(true);
        Authentication owner = login("alice", null, "ROLE_OWNER");

        assertThat(roles(filter.scope(owner, "pizza"))).containsExactlyInAnyOrder("ROLE_OWNER", "ROLE_ADMIN");
    }

    @Test
    void ownersAreAnonymousInRestaurantsTheyDoNotOwn() {
        Authentication owner = login("alice", null, "ROLE_OWNER", "ROLE_ADMIN");

        assertThat(filter.scope(owner, "burger")).isNull();
    }

    @Test
    void platformAccountsKeepOnlyTheOwnerRoleOutsideRestaurants() {
        Authentication owner = login("alice", null, "ROLE_OWNER", "ROLE_ADMIN");

        assertThat(roles(filter.scope(owner, null))).containsExactly("ROLE_OWNER");
    }

    @Test
    void sessionsFromBeforeTenantScopedLoginsAreAnonymous() {
        Authentication legacy = UsernamePasswordAuthenticationToken.authenticated(
                "kebabowner", null, AuthorityUtils.createAuthorityList("ROLE_OWNER"));

        assertThat(filter.scope(legacy, "kebab")).isNull();
    }

    @Test
    void missingTenantSchemaDuringSleepingCacheWindowReturnsRestoring503InsteadOf500() throws Exception {
        SandboxPruningService pruning = mock(SandboxPruningService.class);
        when(pruning.isSleeping("bistro")).thenReturn(false);
        when(pruning.isSleepingFresh("bistro")).thenReturn(true);
        TenantAccessFilter pruningFilter = new TenantAccessFilter(tenantLocationService, null, pruning);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/bistro/menu");
        req.addPreferredLocale(Locale.forLanguageTag("es"));
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain missingSchemaChain = (request, response) -> {
            throw new RuntimeException("query failed", new SQLException("ERROR: schema \"bistro\" does not exist", "3F000"));
        };

        TenantContext.setCurrentTenant("bistro");
        try {
            pruningFilter.doFilterInternal(req, res, missingSchemaChain);
        } finally {
            TenantContext.clear();
        }

        assertThat(res.getStatus()).isEqualTo(503);
        assertThat(res.getHeader("Retry-After")).isEqualTo("5");
        assertThat(res.getContentAsString()).contains("Restaurando");
    }
}
