package es.brasatech.fastbite.security;

import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class TenantAuthenticationSuccessHandlerTest {

    private final SandboxPruningService sandboxPruning = mock(SandboxPruningService.class);
    private final PlatformAdmins platformAdmins = new PlatformAdmins("admin@fastbite.es");
    private final SecurityConfig.TenantAuthenticationSuccessHandler handler =
            new SecurityConfig.TenantAuthenticationSuccessHandler(sandboxPruning, platformAdmins);

    private static Authentication auth(String username, String homeTenantId, String... roles) {
        var authorities = AuthorityUtils.createAuthorityList(roles);
        TenantUser user = new TenantUser(username, "hash", true, authorities, homeTenantId);
        return UsernamePasswordAuthenticationToken.authenticated(user, null, authorities);
    }

    @Test
    void platformAdminLoginUnderTenantPrefixDoesNotRecordActivity() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/pizza/login");
        request.setAttribute(TenantRoutingResolver.TENANT_URL_PREFIX, "/pizza");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request, response, auth("admin@fastbite.es", null, "ROLE_ADMIN"));

        verifyNoInteractions(sandboxPruning);
    }

    @Test
    void platformAdminOwnerLoginDoesNotRecordActivity() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request, response, auth("admin@fastbite.es", null, "ROLE_OWNER"));

        verifyNoInteractions(sandboxPruning);
    }

    @Test
    void regularOwnerLoginRecordsOwnerActivity() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request, response, auth("alice@demo.test", null, "ROLE_OWNER"));

        verify(sandboxPruning).recordOwnerLogin("alice@demo.test");
    }

    @Test
    void regularStaffLoginRecordsHomeTenantActivity() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/pizza/login");
        request.setAttribute(TenantRoutingResolver.TENANT_URL_PREFIX, "/pizza");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request, response, auth("cashier", "pizza", "ROLE_CASHIER"));

        verify(sandboxPruning).recordTenantLogin("pizza");
    }
}
