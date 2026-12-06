package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.fiscal.FiscalTicketService;
import es.brasatech.fastbite.application.fiscal.GuestActionRateLimit;
import es.brasatech.fastbite.application.fiscal.GuestInvoiceRateLimit;
import es.brasatech.fastbite.application.mail.GuestTicketMailPort;
import es.brasatech.fastbite.application.order.OrderService;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.PromotionService;
import es.brasatech.fastbite.application.settings.GuestPrivacyNoticeService;
import es.brasatech.fastbite.application.tenant.AppearancePort;
import es.brasatech.fastbite.application.tenant.FreePlanLock;
import es.brasatech.fastbite.application.tenant.LegalAcceptancePort;
import es.brasatech.fastbite.application.tenant.OwnerStaffService;
import es.brasatech.fastbite.application.tenant.OwnerWorkspaceService;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationGate;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService;
import es.brasatech.fastbite.application.verifactu.VerifactuService;
import es.brasatech.fastbite.config.PriceDialect;
import es.brasatech.fastbite.config.PublicOrigin;
import es.brasatech.fastbite.config.RegisteredTenants;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.config.ThemeCatalog;
import es.brasatech.fastbite.config.WebConfig;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.fiscal.FiscalTicket;
import es.brasatech.fastbite.domain.fiscal.PaymentMethod;
import es.brasatech.fastbite.domain.fiscal.TicketKind;
import es.brasatech.fastbite.domain.fiscal.TicketLine;
import es.brasatech.fastbite.domain.fiscal.VatBreakdown;
import es.brasatech.fastbite.domain.settings.RestaurantSettings;
import es.brasatech.fastbite.domain.tenant.SetupProgress;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.security.TenantUser;
import es.brasatech.fastbite.service.GuestTicketSignature;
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

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RehearsalModeWebTest {

    static final String ADMIN = "ricardo";
    static final String OWNER = "ana";
    static final String TENANT = "kebab";

    static final FiscalTicket SALE = new FiscalTicket("t1", TicketKind.SIMPLIFIED, "KH-T26", 1, "KH-T26-000001",
            false, OffsetDateTime.parse("2026-12-06T13:45:00+01:00"), "carla",
            new FiscalTicket.Issuer("Ana Garcia Lopez", "Kebab House", "12345678Z", "Calle Mayor 12", "28013", "Madrid",
                    "Madrid", null),
            null,
            List.of(new TicketLine("Kebab", 1, new BigDecimal("7.50"), new BigDecimal("7.50"), new BigDecimal("10.00"),
                    List.of())),
            BigDecimal.ZERO, new BigDecimal("7.50"),
            VatBreakdown.of(List.of(new VatBreakdown.Amount(new BigDecimal("7.50"), new BigDecimal("10.00")))),
            BigDecimal.ZERO, PaymentMethod.CASH, new BigDecimal("10.00"), new BigDecimal("2.50"), null,
            List.of("o1"), "12", "Table 1", null);

    @WebMvcTest(controllers = {
            OwnerWorkspaceController.class,
            PlatformVerifactuAdminController.class,
            TicketController.class,
            GuestTicketController.class
    }, properties = "spring.messages.basename=i18n/messages")
    @ContextConfiguration(classes = {
            TestConfig.class,
            OwnerWorkspaceController.class,
            PlatformVerifactuAdminController.class,
            TicketController.class,
            GuestTicketController.class,
            GuestTicketSignature.class,
            EnvironmentAdvice.class,
            PlatformEnvironment.class,
            PlatformLink.class,
            PlatformAdmins.class,
            PriceDialect.class,
            ThemeCatalog.class,
            SecurityConfig.class,
            TenantRoutingResolver.class,
            WebConfig.class
    })
    abstract static class BaseRehearsalWebTest {
        @Autowired MockMvc mockMvc;
        @Autowired GuestTicketSignature guestTicketSignature;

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
        @MockitoBean VerifactuAuthorizationService verifactuAuthorizations;
        @MockitoBean VerifactuAuthorizationGate verifactuGate;
        @MockitoBean FiscalProfileService fiscalProfiles;
        @MockitoBean OrderService orderService;
        @MockitoBean FiscalTicketService tickets;
        @MockitoBean VerifactuService verifactu;
        @MockitoBean GuestTicketMailPort guestTicketMail;
        @MockitoBean GuestInvoiceRateLimit invoiceLimit;
        @MockitoBean GuestActionRateLimit actionLimit;
        @MockitoBean PublicOrigin publicOrigin;

        @BeforeEach
        void setUp() {
            RegisteredTenants.all(tenantLocationService);
            TenantLocation loc = new TenantLocation("1", OWNER, TENANT, "RESTAURANT", null, null, false, false, null);
            when(tenantLocationService.getLocationByCustomDomain(anyString())).thenReturn(Optional.empty());
            when(tenantLocationService.getLocation(TENANT)).thenReturn(Optional.of(loc));
            when(tenantLocationService.isClosed(TENANT)).thenReturn(false);
            when(tenantLocationService.getLocationsByOwner(OWNER)).thenReturn(List.of(loc));
            when(tenantLocationService.getLocationsByOwner(ADMIN)).thenReturn(List.of());
            when(tenantLocationService.getAllLocations()).thenReturn(List.of(loc));
            when(tenantLocationService.isOwnerOf(OWNER, TENANT)).thenReturn(true);
            when(verifactuGate.holdReason(anyString())).thenReturn(Optional.empty());
            when(verifactuGate.mayIssueTickets(anyString())).thenReturn(true);
            when(verifactuAuthorizations.isCollaborationActive()).thenReturn(true);
            when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
            when(verifactuAuthorizations.findCurrentForNif(anyString())).thenReturn(Optional.empty());
            FiscalProfile profile = new FiscalProfile("Ana Garcia Lopez", "Kebab House", "12345678Z",
                    "Calle Mayor 12", "28013", "Madrid", "Madrid", "600123456", "ana@example.es", "KH", new BigDecimal("10"));
            when(fiscalProfiles.get()).thenReturn(profile);
            when(tickets.findById("t1")).thenReturn(Optional.of(SALE));
            when(tickets.cancellation("t1")).thenReturn(Optional.empty());
            when(tickets.corrections("t1")).thenReturn(List.of());
            when(verifactu.findForTicket("t1")).thenReturn(Optional.empty());
            when(publicOrigin.configuredPublicUrl()).thenReturn("https://example.test");
            when(workspace.summary(OWNER, TENANT)).thenReturn(new OwnerWorkspaceService.Summary(
                    SetupProgress.EMPTY, 3, RestaurantSettings.DEFAULTS, profile, null, false, true, false, true, true));
            when(workspace.ordersNeedingRefund(anyString(), anyString())).thenReturn(List.of());
            when(orderService.findOrdersNeedingRefund()).thenReturn(List.of());
            when(staff.listStaff(anyString(), anyString())).thenReturn(List.of());
            when(subscriptions.isClosed(TENANT)).thenReturn(false);
            when(subscriptions.account(anyString(), anyString())).thenReturn(null);
            when(backups.getAvailableTemplates(any())).thenReturn(List.of());
            when(freePlanLock.locked(anyString())).thenReturn(false);
            when(acceptances.mayReceiveOffers(anyString())).thenReturn(false);
            when(promotionService.getUndoablePromotion(anyString(), anyString())).thenReturn(Optional.empty());
        }

        TenantUser ownerPrincipal(String username) {
            return new TenantUser(username, "secret", true,
                    List.of(new SimpleGrantedAuthority("ROLE_OWNER")), null);
        }

        String ownerConsole(Locale locale) throws Exception {
            return mockMvc.perform(get("/owner/console")
                            .param("view", "today")
                            .param("location", TENANT)
                            .locale(locale)
                            .with(user(ownerPrincipal(OWNER))))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
        }

        String adminHolds(Locale locale) throws Exception {
            return mockMvc.perform(get("/owner/platform/verifactu-holds")
                            .locale(locale)
                            .with(user(ownerPrincipal(ADMIN))))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
        }

        String printedTicket(Locale locale) throws Exception {
            TenantUser staffUser = new TenantUser("carla", "hash", true,
                    List.of(new SimpleGrantedAuthority("ROLE_CASHIER")), TENANT);
            return mockMvc.perform(get("/" + TENANT + "/counter/tickets/t1")
                            .locale(locale)
                            .with(user(staffUser)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
        }

        String guestTicket(Locale locale) throws Exception {
            String sig = guestTicketSignature.sign(TENANT, "t1");
            return mockMvc.perform(get("/" + TENANT + "/ticket/t1")
                            .param("s", sig)
                            .locale(locale))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
        }
    }

    @Nested
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.link.standalone=true",
            "fastbite.verifactu.aeat.production-enabled=false",
            "fastbite.platform.admins=" + ADMIN
    })
    class RehearsalProduction extends BaseRehearsalWebTest {

        @Test
        void ownerWorkspaceAndAdminShowPermanentBannerAndModePillInEsEnPt() throws Exception {
            String ownerEs = ownerConsole(Locale.forLanguageTag("es"));
            assertThat(ownerEs)
                    .contains("fb-rehearsal-banner")
                    .contains("MODO PRUEBAS – los tickets no tienen validez fiscal")
                    .contains("workspace-environment--rehearsal")
                    .doesNotContain("fb-sandbox-banner");

            String ownerEn = ownerConsole(Locale.ENGLISH);
            assertThat(ownerEn)
                    .contains("fb-rehearsal-banner")
                    .contains("TEST MODE – tickets have no fiscal validity")
                    .contains("workspace-environment--rehearsal");

            String ownerPt = ownerConsole(Locale.forLanguageTag("pt"));
            assertThat(ownerPt)
                    .contains("fb-rehearsal-banner")
                    .contains("MODO DE TESTES – os talões não têm validade fiscal")
                    .contains("workspace-environment--rehearsal");

            String adminEs = adminHolds(Locale.forLanguageTag("es"));
            assertThat(adminEs)
                    .contains("fb-rehearsal-banner")
                    .contains("MODO PRUEBAS – los tickets no tienen validez fiscal")
                    .contains("workspace-environment--rehearsal");
        }

        @Test
        void printedAndGuestTicketsCarryNoFiscalValidityMarkingInEsEnPt() throws Exception {
            assertThat(printedTicket(Locale.forLanguageTag("es")))
                    .contains("rehearsal-mark")
                    .contains("SIN VALIDEZ FISCAL – PRUEBAS");
            assertThat(printedTicket(Locale.ENGLISH))
                    .contains("rehearsal-mark")
                    .contains("NO FISCAL VALIDITY – TEST");
            assertThat(printedTicket(Locale.forLanguageTag("pt")))
                    .contains("rehearsal-mark")
                    .contains("SEM VALIDADE FISCAL – TESTES");

            assertThat(guestTicket(Locale.forLanguageTag("es")))
                    .contains("rehearsal-mark")
                    .contains("SIN VALIDEZ FISCAL – PRUEBAS");
            assertThat(guestTicket(Locale.ENGLISH))
                    .contains("rehearsal-mark")
                    .contains("NO FISCAL VALIDITY – TEST");
            assertThat(guestTicket(Locale.forLanguageTag("pt")))
                    .contains("rehearsal-mark")
                    .contains("SEM VALIDADE FISCAL – TESTES");
        }
    }

    @Nested
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.link.standalone=true",
            "fastbite.verifactu.aeat.production-enabled=true",
            "fastbite.platform.admins=" + ADMIN
    })
    class LiveProduction extends BaseRehearsalWebTest {

        @Test
        void noRehearsalMarkingsAppearWhenAeatProductionIsEnabled() throws Exception {
            assertThat(ownerConsole(Locale.forLanguageTag("es")))
                    .doesNotContain("fb-rehearsal-banner")
                    .doesNotContain("workspace-environment--rehearsal")
                    .doesNotContain("MODO PRUEBAS");
            assertThat(adminHolds(Locale.forLanguageTag("es")))
                    .doesNotContain("fb-rehearsal-banner")
                    .doesNotContain("workspace-environment--rehearsal");
            assertThat(printedTicket(Locale.forLanguageTag("es")))
                    .doesNotContain("rehearsal-mark")
                    .doesNotContain("SIN VALIDEZ FISCAL");
            assertThat(guestTicket(Locale.forLanguageTag("es")))
                    .doesNotContain("rehearsal-mark")
                    .doesNotContain("SIN VALIDEZ FISCAL");
        }
    }

    @Nested
    @TestPropertySource(properties = {
            "fastbite.environment=sandbox",
            "fastbite.verifactu.aeat.production-enabled=false",
            "fastbite.platform.admins=" + ADMIN
    })
    class Sandbox extends BaseRehearsalWebTest {

        @Test
        void noRehearsalMarkingsEverAppearOnSandbox() throws Exception {
            assertThat(ownerConsole(Locale.forLanguageTag("es")))
                    .contains("fb-sandbox-banner")
                    .doesNotContain("fb-rehearsal-banner")
                    .doesNotContain("workspace-environment--rehearsal");
            assertThat(printedTicket(Locale.forLanguageTag("es")))
                    .doesNotContain("rehearsal-mark")
                    .doesNotContain("SIN VALIDEZ FISCAL");
            assertThat(guestTicket(Locale.forLanguageTag("es")))
                    .doesNotContain("rehearsal-mark")
                    .doesNotContain("SIN VALIDEZ FISCAL");
        }
    }
}
