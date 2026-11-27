package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.PromotionService;
import es.brasatech.fastbite.application.settings.GuestPrivacyNoticeService;
import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.AppearancePort;
import es.brasatech.fastbite.application.tenant.FreePlanLock;
import es.brasatech.fastbite.application.tenant.LegalAcceptancePort;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.NifTrialPort;
import es.brasatech.fastbite.application.tenant.OwnerStaffService;
import es.brasatech.fastbite.application.tenant.OwnerWorkspaceService;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.config.ThemeCatalog;
import es.brasatech.fastbite.config.WebConfig;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.settings.RestaurantSettings;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.SetupProgress;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.security.TenantUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PlatformExceptionsControllerTest {

    private static MockHttpSession ownerSession(String username) {
        var authorities = AuthorityUtils.createAuthorityList("ROLE_OWNER");
        var user = new TenantUser(username, "hash", true, authorities, null);
        var session = new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT",
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, null, authorities)));
        return session;
    }

    @Nested
    @WebMvcTest(controllers = PlatformExceptionsController.class)
    @ContextConfiguration(classes = {TestConfig.class, PlatformExceptionsController.class,
            PlatformOfferAdvice.class, BadRequestAdvice.class, SecurityConfig.class,
            TenantRoutingResolver.class, WebConfig.class, PlatformEnvironment.class, PlatformAdmins.class})
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.platform.admins=brasatech",
            "spring.messages.basename=i18n/messages"
    })
    class InProduction {

        @Autowired
        private MockMvc mockMvc;

        @MockitoBean
        private AdminExceptionService adminExceptions;

        @MockitoBean
        private LocationLifecycleService locationLifecycle;

        @MockitoBean
        private TenantLocationService tenantLocationService;

        @MockitoBean
        private NifTrialPort nifTrials;

        @MockitoBean
        private SubscriptionService subscriptions;

        @BeforeEach
        void setUp() {
            es.brasatech.fastbite.config.RegisteredTenants.all(tenantLocationService);
            when(tenantLocationService.getLocationByCustomDomain(anyString())).thenReturn(Optional.empty());
            when(tenantLocationService.getLocationsByOwner("brasatech")).thenReturn(List.of());
            when(tenantLocationService.getAllLocations()).thenReturn(List.of(
                    new TenantLocation("1", "cafeowner", "bistro", "RESTAURANT", null)));
            when(nifTrials.findNifForTenant("bistro")).thenReturn(Optional.of("B12345674"));
            when(nifTrials.findByNif("B12345674")).thenReturn(Optional.empty());
            when(adminExceptions.listAll("brasatech")).thenReturn(List.of());
            when(locationLifecycle.undoDays()).thenReturn(7);
            when(locationLifecycle.nameHoldDays()).thenReturn(90);
            when(locationLifecycle.effectiveUndoDays("bistro")).thenReturn(7);
            when(locationLifecycle.effectiveNameHoldDays("bistro")).thenReturn(90);
        }

        @Test
        void anonymousAndNonAdminOwnerGet404() throws Exception {
            mockMvc.perform(get("/owner/platform/exceptions"))
                    .andExpect(status().isNotFound());
            mockMvc.perform(get("/owner/platform/exceptions").session(ownerSession("cafeowner")))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/owner/platform/exceptions/create")
                            .param("type", "LEGAL_HOLD").param("targetType", "LOCATION")
                            .param("targetId", "bistro").param("reason", "test")
                            .session(ownerSession("cafeowner")).with(csrf()))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/owner/platform/exceptions/delete-on-behalf")
                            .param("tenantId", "bistro").param("reason", "test")
                            .session(ownerSession("cafeowner")).with(csrf()))
                    .andExpect(status().isNotFound());
            verify(adminExceptions, never()).createException(any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        void platformAdminSearchesCreatesRemovesAndDeletesOnBehalf() throws Exception {
            UUID exId = UUID.randomUUID();
            AdminException created = new AdminException(
                    exId, AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.LOCATION,
                    "bistro", null, "Confidential legal reason", "brasatech", Instant.now(), null, null, null);
            when(adminExceptions.createException(eq(AdminExceptionType.LEGAL_HOLD), eq(AdminExceptionTargetType.LOCATION),
                    eq("bistro"), eq(null), eq("Confidential legal reason"), eq(null), eq("brasatech")))
                    .thenReturn(created);
            when(adminExceptions.removeException(exId, "brasatech")).thenReturn(created);
            when(adminExceptions.resetNifTrial("B12345674", "New franchise", "brasatech"))
                    .thenReturn(new NifTrialPort.NifTrial("B12345674", Instant.now(), Instant.now().plus(30, ChronoUnit.DAYS)));
            when(locationLifecycle.deleteOnBehalf(eq("brasatech"), eq("bistro"), eq("Owner asked"), anyString()))
                    .thenReturn(new LocationLifecycleService.OnBehalfResult(
                            LocationLifecycleService.OnBehalfResult.Outcome.DELETED, null, Instant.now().plus(7, ChronoUnit.DAYS)));

            mockMvc.perform(get("/owner/platform/exceptions").param("q", "B12345674").session(ownerSession("brasatech")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("bistro")))
                    .andExpect(content().string(containsString("cafeowner")))
                    .andExpect(content().string(containsString("B12345674")));

            mockMvc.perform(post("/owner/platform/exceptions/create")
                            .param("type", "LEGAL_HOLD")
                            .param("targetType", "LOCATION")
                            .param("targetId", "bistro")
                            .param("reason", "Confidential legal reason")
                            .session(ownerSession("brasatech")).with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/exceptions"));

            mockMvc.perform(post("/owner/platform/exceptions/" + exId + "/remove")
                            .session(ownerSession("brasatech")).with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/exceptions"));

            mockMvc.perform(post("/owner/platform/exceptions/nif-trial")
                            .param("action", "RESET")
                            .param("nif", "B12345674")
                            .param("reason", "New franchise")
                            .session(ownerSession("brasatech")).with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/exceptions"));

            mockMvc.perform(post("/owner/platform/exceptions/delete-on-behalf")
                            .param("tenantId", "bistro")
                            .param("reason", "Owner asked")
                            .session(ownerSession("brasatech")).with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/exceptions"));

            verify(adminExceptions).removeException(exId, "brasatech");
            verify(locationLifecycle).deleteOnBehalf(eq("brasatech"), eq("bistro"), eq("Owner asked"), anyString());
        }
    }

    @Nested
    @WebMvcTest(controllers = PlatformExceptionsController.class)
    @ContextConfiguration(classes = {TestConfig.class, PlatformExceptionsController.class,
            PlatformOfferAdvice.class, BadRequestAdvice.class, SecurityConfig.class,
            TenantRoutingResolver.class, WebConfig.class, PlatformEnvironment.class, PlatformLink.class, PlatformAdmins.class})
    @TestPropertySource(properties = {
            "fastbite.environment=sandbox",
            "fastbite.platform.admins=brasatech",
            "spring.messages.basename=i18n/messages"
    })
    class InSandbox {

        @Autowired
        private MockMvc mockMvc;

        @MockitoBean
        private AdminExceptionService adminExceptions;

        @MockitoBean
        private LocationLifecycleService locationLifecycle;

        @MockitoBean
        private TenantLocationService tenantLocationService;

        @MockitoBean
        private NifTrialPort nifTrials;

        @MockitoBean
        private SubscriptionService subscriptions;

        @BeforeEach
        void setUp() {
            es.brasatech.fastbite.config.RegisteredTenants.all(tenantLocationService);
            when(tenantLocationService.getLocationByCustomDomain(anyString())).thenReturn(Optional.empty());
            when(tenantLocationService.getLocationsByOwner("brasatech")).thenReturn(List.of());
            when(tenantLocationService.getAllLocations()).thenReturn(List.of(
                    new TenantLocation("1", "sandboxowner", "sandshop", "RESTAURANT", null)));
            when(adminExceptions.listAll("brasatech")).thenReturn(List.of());
            when(locationLifecycle.undoDays()).thenReturn(7);
            when(locationLifecycle.nameHoldDays()).thenReturn(90);
            when(locationLifecycle.effectiveUndoDays("sandshop")).thenReturn(7);
            when(locationLifecycle.effectiveNameHoldDays("sandshop")).thenReturn(90);
        }

        @Test
        void sandboxAdminPageWorksHidesNifTrialAndRefusesNifTrialPost() throws Exception {
            // Non-admin still gets 404 in sandbox
            mockMvc.perform(get("/owner/platform/exceptions").session(ownerSession("sandboxowner")))
                    .andExpect(status().isNotFound());

            // Platform admin gets 200, sees sandbox location, and NIF trial section is hidden
            mockMvc.perform(get("/owner/platform/exceptions").locale(Locale.forLanguageTag("es"))
                            .session(ownerSession("brasatech")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("sandshop")))
                    .andExpect(content().string(not(containsString("/owner/platform/exceptions/nif-trial"))));

            // NIF trial POST is refused in sandbox with 404
            mockMvc.perform(post("/owner/platform/exceptions/nif-trial")
                            .param("action", "GRANT_DAYS").param("nif", "B12345674")
                            .param("days", "10").param("reason", "test")
                            .session(ownerSession("brasatech")).with(csrf()))
                    .andExpect(status().isNotFound());
            verify(adminExceptions, never()).grantNifTrialDays(anyString(), anyInt(), anyString(), anyString());

            // Creating a LOCATION/OWNER exception works in sandbox
            UUID exId = UUID.randomUUID();
            AdminException created = new AdminException(
                    exId, AdminExceptionType.PRUNING_EXEMPT, AdminExceptionTargetType.LOCATION,
                    "sandshop", 180, "Keep sandbox demo", "brasatech", Instant.now(), null, null, null);
            when(adminExceptions.createException(eq(AdminExceptionType.PRUNING_EXEMPT), eq(AdminExceptionTargetType.LOCATION),
                    eq("sandshop"), eq(180), eq("Keep sandbox demo"), eq(null), eq("brasatech")))
                    .thenReturn(created);
            mockMvc.perform(post("/owner/platform/exceptions/create")
                            .param("type", "PRUNING_EXEMPT")
                            .param("targetType", "LOCATION")
                            .param("targetId", "sandshop")
                            .param("days", "180")
                            .param("reason", "Keep sandbox demo")
                            .session(ownerSession("brasatech")).with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/exceptions"));
            verify(adminExceptions).createException(eq(AdminExceptionType.PRUNING_EXEMPT), eq(AdminExceptionTargetType.LOCATION),
                    eq("sandshop"), eq(180), eq("Keep sandbox demo"), eq(null), eq("brasatech"));
        }
    }

    @Nested
    @WebMvcTest(controllers = PlatformExceptionsController.class)
    @ContextConfiguration(classes = {TestConfig.class, PlatformExceptionsController.class,
            PlatformOfferAdvice.class, BadRequestAdvice.class, SecurityConfig.class,
            TenantRoutingResolver.class, WebConfig.class, PlatformEnvironment.class, PlatformLink.class, PlatformAdmins.class})
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.link.url=https://sandbox.example",
            "fastbite.link.secret=0123456789abcdef0123456789abcdef",
            "fastbite.platform.admins=brasatech",
            "spring.messages.basename=i18n/messages"
    })
    class LinkedProductionSandboxHint {

        @Autowired
        private MockMvc mockMvc;

        @MockitoBean private AdminExceptionService adminExceptions;
        @MockitoBean private LocationLifecycleService locationLifecycle;
        @MockitoBean private TenantLocationService tenantLocationService;
        @MockitoBean private NifTrialPort nifTrials;
        @MockitoBean private SubscriptionService subscriptions;

        @Test
        void emptySearchInLinkedProductionShowsSandboxLink() throws Exception {
            when(tenantLocationService.getLocationsByOwner("brasatech")).thenReturn(List.of());
            when(tenantLocationService.getAllLocations()).thenReturn(List.of());
            when(adminExceptions.listAll("brasatech")).thenReturn(List.of());

            mockMvc.perform(get("/owner/platform/exceptions").param("q", "sandboxonly")
                            .locale(Locale.forLanguageTag("es"))
                            .session(ownerSession("brasatech")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Solo existe en el entorno de pruebas.")))
                    .andExpect(content().string(containsString("https://sandbox.example/owner/platform/exceptions?q=sandboxonly")));
        }
    }

    @Nested
    @WebMvcTest(controllers = OwnerWorkspaceController.class, properties = "spring.messages.basename=i18n/messages")
    @ContextConfiguration(classes = {
            TestConfig.class, OwnerWorkspaceController.class,
            EnvironmentAdvice.class, PlatformEnvironment.class, PlatformLink.class,
            PlatformAdmins.class, ThemeCatalog.class, SecurityConfig.class,
            TenantRoutingResolver.class, WebConfig.class
    })
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.link.url=",
            "fastbite.link.standalone=true"
    })
    class OwnerDangerZoneNotices {

        @Autowired
        private MockMvc mockMvc;

        @MockitoBean TenantLocationService tenantLocationService;
        @MockitoBean OwnerWorkspaceService workspace;
        @MockitoBean OwnerStaffService staff;
        @MockitoBean SubscriptionService subscriptions;
        @MockitoBean TenantBackupRestorePort backups;
        @MockitoBean AppearancePort appearance;
        @MockitoBean PromotionService promotionService;
        @MockitoBean FreePlanLock freePlanLock;
        @MockitoBean LegalAcceptancePort acceptances;
        @MockitoBean GuestPrivacyNoticeService privacyNotices;
        @MockitoBean LocationLifecycleService locationLifecycle;

        @BeforeEach
        void setUp() {
            TenantLocation loc = new TenantLocation("1", "ana", "bistro", "RESTAURANT", null, null, false, false, null);
            when(tenantLocationService.getLocation("bistro")).thenReturn(Optional.of(loc));
            when(tenantLocationService.isClosed("bistro")).thenReturn(false);
            when(tenantLocationService.getLocationsByOwner("ana")).thenReturn(List.of(loc));
            when(tenantLocationService.isOwnerOf("ana", "bistro")).thenReturn(true);
            when(tenantLocationService.getLocationByCustomDomain(anyString())).thenReturn(Optional.empty());
            when(workspace.summary("ana", "bistro")).thenReturn(
                    new OwnerWorkspaceService.Summary(SetupProgress.EMPTY, 0, RestaurantSettings.DEFAULTS, FiscalProfile.EMPTY, null, false, false, false));
            when(subscriptions.isClosed("bistro")).thenReturn(false);
            when(subscriptions.account(anyString(), anyString())).thenReturn(null);
            when(freePlanLock.locked(anyString())).thenReturn(false);
            when(locationLifecycle.removalAction("ana", "bistro")).thenReturn(LocationLifecycleService.RemovalAction.PRODUCTION_DELETE);
            when(locationLifecycle.undoDays()).thenReturn(7);
            when(locationLifecycle.effectiveUndoDays("bistro")).thenReturn(7);
            when(locationLifecycle.isUnderLegalHold("bistro", "ana")).thenReturn(false);
        }

        @Test
        void legalHoldShowsNeutralNoticeHidesDeleteButtonAndBlocksPost() throws Exception {
            when(locationLifecycle.isUnderLegalHold("bistro", "ana")).thenReturn(true);
            when(locationLifecycle.deleteLocation("ana", "bistro", "bistro"))
                    .thenReturn(new LocationLifecycleService.DeleteResult(LocationLifecycleService.DeleteResult.Outcome.LEGAL_HOLD, null));

            mockMvc.perform(get("/owner/console?view=location-settings&section=general&location=bistro")
                            .locale(Locale.forLanguageTag("es"))
                            .session(ownerSession("ana")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Este restaurante está bloqueado por FastBite. Contacta con soporte.")))
                    .andExpect(content().string(not(containsString("data-location-removal"))));

            mockMvc.perform(post("/owner/workspace/bistro/delete")
                            .param("confirmName", "bistro")
                            .locale(Locale.forLanguageTag("es"))
                            .session(ownerSession("ana")).with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attribute("error", "Este restaurante está bloqueado por FastBite. Contacta con soporte."));
        }

        @Test
        void extendedUndoWindowShowsNeutralNoticeWithoutLeakingAdminReason() throws Exception {
            when(locationLifecycle.effectiveUndoDays("bistro")).thenReturn(30);

            mockMvc.perform(get("/owner/console?view=location-settings&section=general&location=bistro")
                            .locale(Locale.forLanguageTag("es"))
                            .session(ownerSession("ana")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Plazo para deshacer ampliado a 30 días para este restaurante.")));
        }
    }
}
