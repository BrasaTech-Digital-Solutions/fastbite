package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.order.OrderService;
import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.JobRunHistoryPort;
import es.brasatech.fastbite.application.platform.OwnerDeletionPort;
import es.brasatech.fastbite.application.platform.OwnerDeletionService;
import es.brasatech.fastbite.application.platform.PlatformAdminQueryPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.BillingPort;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.NifTrialPort;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationGate;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.config.WebConfig;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.tenant.AdminAuditEntry;
import es.brasatech.fastbite.domain.tenant.JobRunRecord;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.security.TenantUser;
import es.brasatech.fastbite.service.AdminQueueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PlatformAdminControllerTest {

    static final String ADMIN = "brasatech";
    static final String NON_ADMIN = "cafeowner";
    static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");

    @WebMvcTest(controllers = {
            PlatformAdminController.class,
            PlatformExceptionsController.class,
            BillingController.class,
            PlatformVerifactuAdminController.class,
            PlatformSandboxPruningController.class
    }, properties = "spring.messages.basename=i18n/messages")
    @ContextConfiguration(classes = {
            TestConfig.class,
            PlatformAdminController.class,
            PlatformExceptionsController.class,
            BillingController.class,
            PlatformVerifactuAdminController.class,
            PlatformSandboxPruningController.class,
            EnvironmentAdvice.class, PlatformEnvironment.class, PlatformLink.class,
            PlatformAdmins.class, SecurityConfig.class, TenantRoutingResolver.class, WebConfig.class
    })
    abstract static class BaseAdminWebTest {

        @Autowired MockMvc mockMvc;

        @MockitoBean TenantLocationService locations;
        @MockitoBean PlatformAdminQueryPort adminQuery;
        @MockitoBean SubscriptionService subscriptions;
        @MockitoBean BillingPort billingPort;
        @MockitoBean FiscalProfileService fiscalProfiles;
        @MockitoBean OrderService orders;
        @MockitoBean VerifactuAuthorizationGate verifactuGate;
        @MockitoBean VerifactuAuthorizationService verifactuAuthorizations;
        @MockitoBean AdminExceptionService adminExceptions;
        @MockitoBean LocationLifecycleService locationLifecycle;
        @MockitoBean NifTrialPort nifTrials;
        @MockitoBean SandboxPruningService sandboxPruning;
        @MockitoBean SandboxPruningStore sandboxPruningStore;
        @MockitoBean JobRunHistoryPort jobRunHistory;
        @MockitoBean AdminQueueService adminQueues;
        @MockitoBean AdminAuditPort auditPort;
        @MockitoBean OwnerDeletionPort ownerDeletionPort;
        @MockitoBean OwnerDeletionService ownerDeletionService;
        @MockitoBean SandboxLinkPort sandboxLink;
        @MockitoBean Clock clock;

        TenantUser ownerPrincipal(String username) {
            return new TenantUser(username, "secret", true,
                    List.of(new SimpleGrantedAuthority("ROLE_OWNER")), null);
        }

        @BeforeEach
        void setUpBase() {
            when(clock.instant()).thenReturn(NOW);
            TenantLocation loc = new TenantLocation("1", "alice", "bistro", "RESTAURANT", "bistro.example");
            when(locations.getLocationsByOwner(ADMIN)).thenReturn(List.of());
            when(locations.getAllLocations()).thenReturn(List.of(loc));
            when(locations.getLocation("bistro")).thenReturn(Optional.of(loc));

            PlatformAdminQueryPort.OwnerSummary alice = new PlatformAdminQueryPort.OwnerSummary(
                    "alice", "Alice Owner", "alice@bistro.es", true, true, NOW.minus(1, ChronoUnit.HOURS));
            PlatformAdminQueryPort.DirectoryLocationItem locItem = new PlatformAdminQueryPort.DirectoryLocationItem(
                    "bistro", "alice", "alice@bistro.es", "bistro.example", "B12345674",
                    "LOCAL_TRIAL", NOW.minus(5, ChronoUnit.DAYS), null, null, null,
                    NOW.minus(10, ChronoUnit.DAYS), NOW.minus(1, ChronoUnit.HOURS));
            PlatformAdminQueryPort.DirectoryOwnerItem ownerItem = new PlatformAdminQueryPort.DirectoryOwnerItem(
                    "alice", "Alice Owner", "alice@bistro.es", true, true, 1, NOW.minus(1, ChronoUnit.HOURS), null);

            when(adminQuery.findOwner("alice")).thenReturn(Optional.of(alice));
            when(adminQuery.findLocationMetadata("bistro")).thenReturn(Optional.of(
                    new PlatformAdminQueryPort.LocationMetadata("bistro", NOW.minus(10, ChronoUnit.DAYS), NOW.minus(1, ChronoUnit.HOURS))));
            when(adminQuery.searchLocations(anyString(), anyInt(), anyInt())).thenAnswer(inv -> {
                String q = inv.getArgument(0);
                if (q == null || q.isBlank()
                        || "bistro".contains(q.toLowerCase(Locale.ROOT))
                        || "alice".contains(q.toLowerCase(Locale.ROOT))
                        || "alice@bistro.es".contains(q.toLowerCase(Locale.ROOT))
                        || "bistro.example".contains(q.toLowerCase(Locale.ROOT))
                        || "b12345674".contains(q.toLowerCase(Locale.ROOT))) {
                    return new PlatformAdminQueryPort.PagedResult<>(List.of(locItem), 1);
                }
                return new PlatformAdminQueryPort.PagedResult<>(List.of(), 0);
            });
            when(adminQuery.searchOwners(anyString(), anyInt(), anyInt())).thenAnswer(inv -> {
                String q = inv.getArgument(0);
                if (q == null || q.isBlank()
                        || "alice".contains(q.toLowerCase(Locale.ROOT))
                        || "alice@bistro.es".contains(q.toLowerCase(Locale.ROOT))
                        || "bistro".contains(q.toLowerCase(Locale.ROOT))
                        || "bistro.example".contains(q.toLowerCase(Locale.ROOT))
                        || "b12345674".contains(q.toLowerCase(Locale.ROOT))) {
                    return new PlatformAdminQueryPort.PagedResult<>(List.of(ownerItem), 1);
                }
                return new PlatformAdminQueryPort.PagedResult<>(List.of(), 0);
            });
            when(adminQuery.homeCounts(anyBoolean(), anyBoolean(), any()))
                    .thenReturn(new PlatformAdminQueryPort.HomeCounts(1, 1, 1, 0, 0, 0, 0, 0, 0, 0));

            when(fiscalProfiles.get()).thenReturn(new FiscalProfile(
                    "Bistro Sol SL", "Bistro Sol", "B12345674", "Calle Mayor 1",
                    "28001", "Madrid", "Madrid", null, "alice@bistro.es", "A", null));
            when(orders.findOrdersNeedingRefund()).thenReturn(List.of());
            when(subscriptions.listAllAccounts(anyString())).thenReturn(List.of());
            when(billingPort.find(anyString())).thenReturn(Optional.empty());
            when(verifactuGate.holdReason(anyString())).thenReturn(Optional.empty());
            when(verifactuAuthorizations.findCurrentForNif(anyString())).thenReturn(Optional.empty());
            when(adminExceptions.listAll(anyString())).thenReturn(List.of());
            when(adminExceptions.listActive(anyString())).thenReturn(List.of());
            when(adminExceptions.isUnderLegalHold(anyString(), anyString())).thenReturn(false);
            when(nifTrials.findNifForTenant(anyString())).thenReturn(Optional.of("B12345674"));
            when(nifTrials.findByNif(anyString())).thenReturn(Optional.empty());
            when(ownerDeletionPort.listPending()).thenReturn(List.of());
            when(jobRunHistory.listAll()).thenReturn(List.of(
                    new JobRunRecord("verifactu_submission", NOW, "OK", "submitted=2", null, 45L),
                    new JobRunRecord("sandbox_provisioning", NOW, "OK", "provisioned=0", null, 5L),
                    new JobRunRecord("sandbox_pruning", NOW, "OK", "ok", null, 2L)));
            when(jobRunHistory.countFailed()).thenReturn(0L);
            when(adminQueues.listQueues()).thenReturn(List.of(
                    new AdminQueueService.QueueStatus("deletion", "admin.jobs.queue.deletion", 2L, true)));
            when(adminQueues.totalBacklog()).thenReturn(2L);
            when(auditPort.listRecent(any(), any(), any(), anyInt())).thenReturn(List.of(
                    new AdminAuditEntry(UUID.randomUUID(), ADMIN, "TRIAL_EXTEND", "alice", "bistro", "trial", "+14 days", "pilot", NOW)));
        }
    }

    @Nested
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.link.url=https://sandbox.example",
            "fastbite.link.secret=0123456789abcdef0123456789abcdef",
            "fastbite.platform.admins=brasatech"
    })
    class LinkedProductionAdmin extends BaseAdminWebTest {

        @Test
        void nonAdminGets404OnEveryAdminRouteIncludingPostsWithoutParams() throws Exception {
            List<String> gets = List.of(
                    "/owner/platform",
                    "/owner/platform/directory",
                    "/owner/platform/search",
                    "/owner/platform/locations/bistro",
                    "/owner/platform/jobs",
                    "/owner/platform/audit");
            for (String path : gets) {
                mockMvc.perform(get(path).with(user(ownerPrincipal(NON_ADMIN))))
                        .andExpect(status().isNotFound());
            }
            // Non-admin POSTs WITHOUT required params must return 404, not 400!
            List<String> postsWithoutParams = List.of(
                    "/owner/platform/jobs/retry/deletion",
                    "/owner/platform/owners/alice/delete",
                    "/owner/platform/owners/alice/undo-delete",
                    "/owner/platform/locations/bistro/extend-trial",
                    "/owner/platform/locations/bistro/delete-on-behalf",
                    "/owner/platform/locations/bistro/undo-delete");
            for (String path : postsWithoutParams) {
                mockMvc.perform(post(path).with(csrf()).with(user(ownerPrincipal(NON_ADMIN))))
                        .andExpect(status().isNotFound());
            }
        }

        @Test
        void searchMatchesByOwnerUsernameEmailLocationIdDomainAndNif() throws Exception {
            for (String key : List.of("alice", "alice@bistro.es", "bistro", "bistro.example", "B12345674")) {
                mockMvc.perform(get("/owner/platform/directory")
                                .param("q", key)
                                .locale(Locale.forLanguageTag("es"))
                                .with(user(ownerPrincipal(ADMIN))))
                        .andExpect(status().isOk())
                        .andExpect(content().string(containsString("bistro")))
                        .andExpect(content().string(containsString("alice")));
            }
            mockMvc.perform(get("/owner/platform/directory")
                            .param("q", "nomatch-xyz")
                            .locale(Locale.forLanguageTag("es"))
                            .with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("No hay restaurantes que coincidan")));
        }

        @Test
        void ownerDeleteRefusedWithFiscalActivityOrLegalHold() throws Exception {
            when(ownerDeletionService.requestDeletion(eq(ADMIN), eq("alice"), eq("close"), anyString()))
                    .thenReturn(new OwnerDeletionService.RequestResult(OwnerDeletionService.RequestResult.Outcome.HAS_FISCAL_ACTIVITY));

            mockMvc.perform(post("/owner/platform/owners/alice/delete")
                            .param("confirmUsername", "alice")
                            .param("reason", "close")
                            .locale(Locale.forLanguageTag("es"))
                            .with(csrf())
                            .with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/directory"))
                    .andExpect(flash().attribute("error", "Cierra primero sus restaurantes"));

            when(ownerDeletionService.requestDeletion(eq(ADMIN), eq("alice"), eq("hold"), anyString()))
                    .thenReturn(new OwnerDeletionService.RequestResult(OwnerDeletionService.RequestResult.Outcome.LEGAL_HOLD));

            mockMvc.perform(post("/owner/platform/owners/alice/delete")
                            .param("confirmUsername", "alice")
                            .param("reason", "hold")
                            .locale(Locale.forLanguageTag("es"))
                            .with(csrf())
                            .with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/directory"))
                    .andExpect(flash().attribute("error", containsString("retención legal")));
        }

        @Test
        void perLocationUndoBlockedWhileOwnerDeletionPending() throws Exception {
            when(locationLifecycle.undoDelete("alice", "bistro"))
                    .thenReturn(new LocationLifecycleService.UndoResult(LocationLifecycleService.UndoResult.Outcome.OWNER_DELETION_PENDING, null));

            mockMvc.perform(post("/owner/platform/locations/bistro/undo-delete")
                            .locale(Locale.forLanguageTag("es"))
                            .with(csrf())
                            .with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/locations/bistro"))
                    .andExpect(flash().attribute("error", "Hay una eliminación de cuenta pendiente"));
        }

        @Test
        void ownerDeleteHappyPathSchedulesAndRedirectsWithNotice() throws Exception {
            Instant eraseAfter = NOW.plus(7, ChronoUnit.DAYS);
            when(ownerDeletionService.requestDeletion(eq(ADMIN), eq("alice"), eq("gdpr"), anyString()))
                    .thenReturn(new OwnerDeletionService.RequestResult(OwnerDeletionService.RequestResult.Outcome.SCHEDULED, eraseAfter, 1));

            mockMvc.perform(post("/owner/platform/owners/alice/delete")
                            .param("confirmUsername", "alice")
                            .param("reason", "gdpr")
                            .locale(Locale.forLanguageTag("es"))
                            .with(csrf())
                            .with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/directory"))
                    .andExpect(flash().attribute("notice", containsString("alice")));
        }

        @Test
        void retryNowInvokesAdminQueueServiceAndRedirectsWithNotice() throws Exception {
            when(adminQueues.retryNow("deletion", ADMIN))
                    .thenReturn(new AdminQueueService.RetryOutcome("deletion", 2L, 0L));

            mockMvc.perform(post("/owner/platform/jobs/retry/deletion")
                            .locale(Locale.forLanguageTag("es"))
                            .with(csrf())
                            .with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/jobs"))
                    .andExpect(flash().attribute("notice", containsString("deletion")));

            verify(adminQueues).retryNow("deletion", ADMIN);
        }

        @Test
        void locationDetailShowsSandboxLinkStateOrUnavailable() throws Exception {
            when(sandboxLink.fetchSandboxLocationStatus("bistro", "alice")).thenReturn(Optional.empty());
            mockMvc.perform(get("/owner/platform/locations/bistro")
                            .locale(Locale.forLanguageTag("es"))
                            .with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("no disponible")));
        }
    }

    @Nested
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.link.url=",
            "fastbite.link.standalone=true",
            "fastbite.platform.admins=brasatech"
    })
    class StandaloneProductionNoSandboxLeak extends BaseAdminWebTest {

        @Test
        void standaloneProductionAdminPagesHaveZeroSandboxWordingOrLinksInEsEnPt() throws Exception {
            when(adminQueues.listQueues()).thenReturn(List.of());
            when(adminQueues.totalBacklog()).thenReturn(0L);

            // Even with sandbox_* rows present in jobRunHistory, standalone must hide them across all pages and locales!
            List<String> routes = List.of(
                    "/owner/platform",
                    "/owner/platform/directory",
                    "/owner/platform/locations/bistro",
                    "/owner/platform/jobs",
                    "/owner/platform/audit",
                    "/owner/platform/exceptions",
                    "/owner/platform/trials",
                    "/owner/platform/verifactu-holds");
            List<Locale> locales = List.of(Locale.forLanguageTag("es"), Locale.ENGLISH, Locale.forLanguageTag("pt"));
            for (String route : routes) {
                for (Locale locale : locales) {
                    String html = mockMvc.perform(get(route)
                                    .locale(locale)
                                    .with(user(ownerPrincipal(ADMIN))))
                            .andExpect(status().isOk())
                            .andExpect(content().string(not(containsString("/owner/platform/sandbox-pruning"))))
                            .andExpect(content().string(not(containsString("sandbox_provisioning"))))
                            .andExpect(content().string(not(containsString("sandbox_pruning"))))
                            .andReturn().getResponse().getContentAsString();
                    String readable = StandaloneWorkspaceLeakTest.extractReadableText(html);
                    assertThat(readable).as("%s (%s) must not mention sandbox", route, locale)
                            .doesNotContain("sandbox");
                }
            }
            // Sandbox pruning route returns 404 in standalone production
            mockMvc.perform(get("/owner/platform/sandbox-pruning").with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().isNotFound());
        }
    }
}
