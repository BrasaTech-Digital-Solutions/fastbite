package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.PromotionService;
import es.brasatech.fastbite.application.settings.GuestPrivacyNoticeService;
import es.brasatech.fastbite.application.tenant.AppearancePort;
import es.brasatech.fastbite.application.tenant.FreePlanLock;
import es.brasatech.fastbite.application.tenant.LegalAcceptancePort;
import es.brasatech.fastbite.application.tenant.OwnerStaffService;
import es.brasatech.fastbite.application.tenant.OwnerWorkspacePort;
import es.brasatech.fastbite.application.tenant.OwnerWorkspaceService;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService.RevokeResult;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService.StartSigningResult;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.config.ThemeCatalog;
import es.brasatech.fastbite.config.WebConfig;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.settings.RestaurantSettings;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.SetupProgress;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.domain.verifactu.VerifactuAuthorization;
import es.brasatech.fastbite.domain.verifactu.VerifactuAuthorizationStatus;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.security.TenantUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = OwnerWorkspaceController.class, properties = "spring.messages.basename=i18n/messages")
@ContextConfiguration(classes = {
        TestConfig.class, OwnerWorkspaceController.class,
        EnvironmentAdvice.class, PlatformEnvironment.class, PlatformLink.class,
        PlatformAdmins.class, ThemeCatalog.class, SecurityConfig.class,
        TenantRoutingResolver.class, WebConfig.class
})
@TestPropertySource(properties = {
        "fastbite.environment=production",
        "fastbite.public-url=https://fastbite.brasatech.es",
        "fastbite.link.url=",
        "fastbite.link.standalone=true"
})
class OwnerVerifactuOpeningControllerTest {

    private static final String OWNER = "ana";
    private static final String TENANT = "bistro";
    private static final FiscalProfile COMPLETE = new FiscalProfile(
            "Bistro Ana SL", "Bistro Ana", "B09767898",
            "Calle Mayor 1", "28013", "Madrid", "Madrid",
            "600123456", "ana@bistro.es", "BA", new BigDecimal("10"));

    @Autowired MockMvc mockMvc;
    @Autowired TenantRoutingResolver routingResolver;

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

    private TenantUser ownerPrincipal() {
        return new TenantUser(OWNER, "secret", true, List.of(new SimpleGrantedAuthority("ROLE_OWNER")), null);
    }

    @BeforeEach
    void setUp() {
        routingResolver.evictTenant(TENANT);
        TenantLocation loc = new TenantLocation("1", OWNER, TENANT, "RESTAURANT", null, null, false, false, null);
        when(tenantLocationService.getLocation(TENANT)).thenReturn(Optional.of(loc));
        when(tenantLocationService.isClosed(TENANT)).thenReturn(false);
        when(tenantLocationService.getLocationsByOwner(OWNER)).thenReturn(List.of(loc));
        when(tenantLocationService.isOwnerOf(OWNER, TENANT)).thenReturn(true);
        when(tenantLocationService.getLocationByCustomDomain(anyString())).thenReturn(Optional.empty());

        when(subscriptions.isClosed(TENANT)).thenReturn(false);
        when(subscriptions.account(TENANT, OWNER)).thenReturn(
                new BillingAccount(TENANT, OWNER, "key-1", null, "LOCAL_TRIAL",
                        null, null, 0, 0, false, null, null, 0, 0));
        when(subscriptions.resolveOwnerEmail(TENANT, OWNER)).thenReturn(Optional.of("ana@bistro.es"));
        when(staff.listStaff(anyString(), anyString())).thenReturn(List.of());
        when(backups.getAvailableTemplates(any())).thenReturn(List.of());
        when(freePlanLock.locked(anyString())).thenReturn(false);
        when(acceptances.mayReceiveOffers(anyString())).thenReturn(false);
        when(promotionService.getUndoablePromotion(anyString(), anyString())).thenReturn(Optional.empty());
        when(workspace.fiscalProfile(OWNER, TENANT)).thenReturn(COMPLETE);
        when(workspace.isOpened(OWNER, TENANT)).thenReturn(false);
        when(workspace.ownerSigner(OWNER)).thenReturn(Optional.of(new OwnerWorkspacePort.OwnerSigner("Ana García", "ana.verified@bistro.es")));
        when(workspace.summary(OWNER, TENANT)).thenReturn(new OwnerWorkspaceService.Summary(
                new SetupProgress(true, true, true, false), 5, RestaurantSettings.DEFAULTS,
                COMPLETE, null, true, true, false, false, false));
    }

    @Test
    void lockedNifShowsOwnerHowToMoveToAnotherCompany() throws Exception {
        when(workspace.fiscalLocked(OWNER, TENANT)).thenReturn(true);
        String html = mockMvc.perform(get("/owner/console?view=tickets&location=" + TENANT)
                        .locale(Locale.ENGLISH).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("This location issued tickets under NIF B09767898")
                .contains("another company, open a new location")
                .contains("Open a new location")
                .contains("download this location’s backup and restore it in the new location")
                .contains("Open backup and restore")
                .contains("same taxpayer, contact support")
                .contains("mailto:info@brasatech.es")
                .contains("href=\"/owner/console?view=locations#add-location\"")
                .contains("href=\"/owner/console?view=data&amp;section=backup&amp;location=bistro\"")
                .contains("aria-describedby=\"taxId-status taxId-transition\"")
                .doesNotContain("id=\"taxId-hint\"");
        when(workspace.fiscalLocked(OWNER, TENANT)).thenReturn(false);
        String unlockedHtml = mockMvc.perform(get("/owner/console?view=tickets&location=" + TENANT)
                        .locale(Locale.ENGLISH).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(unlockedHtml)
                .contains("id=\"taxId-hint\"")
                .contains("aria-describedby=\"taxId-hint taxId-status\"")
                .doesNotContain("id=\"taxId-transition\"");
        String locations = mockMvc.perform(get("/owner/console?view=locations").with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(locations).contains("id=\"add-location\"");
        String backup = mockMvc.perform(get("/owner/console?view=data&section=backup&location=" + TENANT).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(backup).contains("backup");
        var staff = new TenantUser("cashier", "secret", true, List.of(new SimpleGrantedAuthority("ROLE_CASHIER")), TENANT);
        mockMvc.perform(get("/owner/console?view=tickets&location=" + TENANT).with(user(staff)))
                .andExpect(status().is3xxRedirection());
    }

    private static es.brasatech.fastbite.domain.verifactu.VerifactuRecord refused(String id, String number, String error) {
        var at = java.time.OffsetDateTime.parse("2026-10-09T13:00:05+02:00");
        return new es.brasatech.fastbite.domain.verifactu.VerifactuRecord(id, "ticket-" + id,
                es.brasatech.fastbite.domain.verifactu.VerifactuRecord.REAL_CHAIN, 1, "F1", "B09767898", "Bistro Ana SL",
                number, at.toLocalDate(), at, new BigDecimal("1.00"), new BigDecimal("11.00"), null, "ABCDEF0123456789",
                "https://qr", null, null, false, new es.brasatech.fastbite.domain.verifactu.VerifactuRecord.Submission(
                es.brasatech.fastbite.domain.verifactu.VerifactuStatus.REJECTED, 1, error, null, at));
    }

    @Test
    void theLegalListSendsToTheCustomerCorrectionAndStopsAskingOnceAnInvoiceIsCorrected() throws Exception {
        var toCorrect = refused("r1", "BA-F26-000001", "1239: Error en el bloque Destinatario.");
        var corrected = refused("r2", "BA-F26-000002", "1239: Error en el bloque Destinatario.");
        var other = refused("r3", "BA-F26-000003", "4102: El XML no cumple el esquema.");
        var invoice = new es.brasatech.fastbite.domain.fiscal.FiscalTicket("ticket-r1",
                es.brasatech.fastbite.domain.fiscal.TicketKind.FULL, "BA-F26", 1, "BA-F26-000001", false,
                toCorrect.generatedAt(), "carla", es.brasatech.fastbite.domain.fiscal.FiscalTicket.Issuer.of(COMPLETE),
                new es.brasatech.fastbite.domain.fiscal.TicketRecipient("FR04409414364", "FR", "Café SARL", null),
                List.of(), BigDecimal.ZERO, new BigDecimal("11.00"),
                es.brasatech.fastbite.domain.fiscal.VatBreakdown.of(List.of(new es.brasatech.fastbite.domain.fiscal.VatBreakdown.Amount(
                        new BigDecimal("11.00"), BigDecimal.TEN))),
                BigDecimal.ZERO, es.brasatech.fastbite.domain.fiscal.PaymentMethod.CARD, null, null, null, List.of("o1"),
                "1", null, null);
        when(workspace.verifactuSummary(OWNER, TENANT, false)).thenReturn(
                new es.brasatech.fastbite.application.verifactu.VerifactuService.Summary(true, "AEAT", false,
                        java.util.Map.of(es.brasatech.fastbite.domain.verifactu.VerifactuStatus.REJECTED, 3L), other,
                        List.of(other, corrected, toCorrect), true, java.util.Map.of("r2", "BA-R26-000001"),
                        java.util.Map.of("r1", invoice)));

        String html = mockMvc.perform(get("/owner/console?view=location-settings&section=legal&location=" + TENANT)
                        .locale(Locale.forLanguageTag("es")).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("Corregida por la factura BA-R26-000001: no hay que reenviar nada.",
                "/bistro/counter/tickets?date=2026-10-09&amp;correct=ticket-r1", "Corregir cliente",
                "/verifactu/records/r3/amend");
        assertThat(html).doesNotContain("/verifactu/records/r1/amend", "/verifactu/records/r2/amend");
    }

    @Test
    void theLegalTicketListLabelsAnInvoiceReplacedByACustomerCorrectionWithItsReasonWhoAndWhen() throws Exception {
        var at = java.time.OffsetDateTime.parse("2026-10-09T13:00:05+02:00");
        var invoice = new es.brasatech.fastbite.domain.fiscal.FiscalTicket("f1",
                es.brasatech.fastbite.domain.fiscal.TicketKind.FULL, "BA-F26", 1, "BA-F26-000001", false, at, "carla",
                null, null, List.of(), BigDecimal.ZERO, new BigDecimal("11.00"), null, BigDecimal.ZERO,
                es.brasatech.fastbite.domain.fiscal.PaymentMethod.CARD, null, null, null, List.of("o1"), "1", null, null);
        var correction = new es.brasatech.fastbite.domain.fiscal.FiscalTicket("c1",
                es.brasatech.fastbite.domain.fiscal.TicketKind.CUSTOMER_CORRECTION, "BA-R26", 1, "BA-R26-000001", false,
                at.plusDays(3), "ana", null, null, List.of(), BigDecimal.ZERO, new BigDecimal("11.00"), null, BigDecimal.ZERO,
                es.brasatech.fastbite.domain.fiscal.PaymentMethod.CARD, null, null,
                new es.brasatech.fastbite.domain.fiscal.FiscalTicket.Correction("f1", "BA-F26-000001", at.toLocalDate(),
                        "Nombre o dirección erróneos: portal 2"), List.of("o1"), "1", null, null);
        when(workspace.fiscalTickets(OWNER, TENANT)).thenReturn(List.of(invoice, correction));

        String html = mockMvc.perform(get("/owner/console?view=location-settings&section=legal&location=" + TENANT)
                        .locale(Locale.ENGLISH).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("Replaced by BA-R26-000001", "Replaces BA-F26-000001 · 0 € net",
                "Reason: Wrong name or address — portal 2 · ", "Issued by ana on 12/10/2026 13:00");
        assertThat(html.split("Reason: Wrong name or address", -1)).as("on both invoices").hasSize(3);
    }

    @Test
    void changedNifBeforeFirstTicketExplainsMissingAuthorization() throws Exception {
        when(workspace.fiscalLocked(OWNER, TENANT)).thenReturn(false);
        when(workspace.saveFiscalProfile(eq(OWNER), eq(TENANT), any())).thenReturn(java.util.Map.of());
        var result = mockMvc.perform(post("/owner/workspace/" + TENANT + "/legal")
                        .with(user(ownerPrincipal())).with(csrf()).locale(Locale.ENGLISH)
                        .param("legalName", "Bistro Ana SL").param("tradeName", "Bistro Ana")
                        .param("taxId", "12345678Z").param("addressLine", "Calle Mayor 1")
                        .param("postalCode", "28013").param("city", "Madrid").param("province", "Madrid")
                        .param("phone", "600123456").param("email", "ana@bistro.es")
                        .param("seriesPrefix", "BA").param("defaultVatRate", "10"))
                .andExpect(status().is3xxRedirection()).andExpect(flash().attributeExists("error")).andReturn();
        assertThat(result.getFlashMap().get("error")).asString().contains("authorisation for this NIF is not valid yet");
        String html = mockMvc.perform(get("/owner/console?view=location-settings&section=legal&location=" + TENANT)
                        .locale(Locale.ENGLISH).with(user(ownerPrincipal())).flashAttrs(result.getFlashMap()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("authorisation for this NIF is not valid yet");
    }

    @Test
    void changedNifWithExistingAuthorizationDistinguishesCollaborationState() throws Exception {
        when(workspace.saveFiscalProfile(eq(OWNER), eq(TENANT), any())).thenReturn(java.util.Map.of());
        when(verifactuAuthorizations.hasValidAuthorization("12345678Z")).thenReturn(true);
        var request = post("/owner/workspace/" + TENANT + "/legal").with(user(ownerPrincipal())).with(csrf())
                .locale(Locale.ENGLISH).param("taxId", "12345678Z").param("legalName", "Bistro Ana SL")
                .param("addressLine", "Calle Mayor 1").param("postalCode", "28013")
                .param("city", "Madrid").param("province", "Madrid").param("seriesPrefix", "BA");
        when(verifactuAuthorizations.isCollaborationActive()).thenReturn(false);
        var inactive = mockMvc.perform(request).andExpect(status().is3xxRedirection()).andReturn();
        assertThat(inactive.getFlashMap().get("error")).asString().contains("until AEAT collaboration is activated");
        when(verifactuAuthorizations.isCollaborationActive()).thenReturn(true);
        var active = mockMvc.perform(request).andExpect(status().is3xxRedirection()).andReturn();
        assertThat(active.getFlashMap().containsKey("error")).isFalse();
    }

    @Test
    void sameNifAfterTicketsCanSaveOtherDetailsWithoutNewAuthorizationWarning() throws Exception {
        when(workspace.fiscalLocked(OWNER, TENANT)).thenReturn(true);
        when(workspace.saveFiscalProfile(eq(OWNER), eq(TENANT), any())).thenReturn(java.util.Map.of());
        var result = mockMvc.perform(post("/owner/workspace/" + TENANT + "/legal")
                        .with(user(ownerPrincipal())).with(csrf()).locale(Locale.ENGLISH)
                        .param("taxId", "B09767898").param("legalName", "Updated Bistro")
                        .param("addressLine", "Calle Mayor 1").param("postalCode", "28013")
                        .param("city", "Madrid").param("province", "Madrid").param("seriesPrefix", "BA"))
                .andExpect(status().is3xxRedirection()).andExpect(flash().attributeExists("notice")).andReturn();
        assertThat(result.getFlashMap().containsKey("error")).isFalse();
        verify(workspace).saveFiscalProfile(eq(OWNER), eq(TENANT), org.mockito.ArgumentMatchers.argThat(p -> "Updated Bistro".equals(p.legalName())));
        verify(verifactuAuthorizations, never()).hasValidAuthorization(anyString());
    }

    @Test
    void lockedNifPostRendersTheReasonAfterRedirect() throws Exception {
        when(workspace.fiscalLocked(OWNER, TENANT)).thenReturn(true);
        when(workspace.saveFiscalProfile(eq(OWNER), eq(TENANT), any())).thenReturn(java.util.Map.of("taxId", "fiscal.error.taxId.locked"));
        var result = mockMvc.perform(post("/owner/workspace/" + TENANT + "/legal")
                        .with(user(ownerPrincipal())).with(csrf())
                        .param("legalName", "Bistro Ana SL").param("tradeName", "Bistro Ana")
                        .param("taxId", "12345678Z").param("addressLine", "Calle Mayor 1")
                        .param("postalCode", "28013").param("city", "Madrid").param("province", "Madrid")
                        .param("phone", "600123456").param("email", "ana@bistro.es")
                        .param("seriesPrefix", "BA").param("defaultVatRate", "10"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?view=location-settings&section=legal&location=" + TENANT + "&fiscalError=1"))
                .andExpect(flash().attributeExists("fiscalDraft", "fiscalErrors"))
                .andReturn();
        String html = mockMvc.perform(get("/owner/console?view=location-settings&section=legal&location=" + TENANT + "&fiscalError=1")
                        .locale(Locale.ENGLISH).with(user(ownerPrincipal())).flashAttrs(result.getFlashMap()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Tickets were issued with this NIF, so it can’t change.");
        assertThat(html).contains("This location issued tickets under NIF B09767898")
                .contains("value=\"B09767898\"");
    }

    @Test
    void openingStepShowsFiscalDetailsPendingTrialAndRefreshesActiveRequestOnLoad() throws Exception {
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.empty());

        String html = mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        verify(verifactuAuthorizations).refreshForNifOnPageLoad("B09767898");
        assertThat(html).contains("Bistro Ana SL")
                .contains("B09767898")
                .contains("Firmar con certificado digital")
                .contains("La prueba empieza al abrir el local");
    }

    @Test
    void openedLocationDoesNotRefreshOnPageLoad() throws Exception {
        when(workspace.isOpened(OWNER, TENANT)).thenReturn(true);
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.empty());

        mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk());

        verify(verifactuAuthorizations, never()).refreshForNifOnPageLoad(anyString());
        verify(verifactuAuthorizations, never()).refreshForNif(anyString());
    }

    @Test
    void authorizePostUsesOwnerAccountIdentityAndRefreshPostTriggersFullRefresh() throws Exception {
        VerifactuAuthorization auth = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.IN_PROGRESS, "req-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", null, null, null, null, null, null, OWNER,
                Instant.now(), Instant.now(), null, null, Instant.now(), 0, 0, null);
        when(verifactuAuthorizations.startSigning(
                eq(COMPLETE), eq(OWNER), eq("Ana García"), eq("ana.verified@bistro.es"), eq("es"),
                eq("https://fastbite.brasatech.es/owner/workspace/" + TENANT + "/verifactu/return")))
                .thenReturn(StartSigningResult.signingUrl("https://digital-sign.example/sign/secret-token", auth));

        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/authorize")
                        .header("Host", "evil.example")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "https://digital-sign.example/sign/secret-token"));

        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/refresh")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?location=" + TENANT));

        verify(verifactuAuthorizations).refreshForNif("B09767898");
    }

    @Test
    void authorizeAndRefreshRefuseMissingCsrfAndForeignLocation() throws Exception {
        // Missing CSRF -> 403
        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/authorize")
                        .with(user(ownerPrincipal())))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/refresh")
                        .with(user(ownerPrincipal())))
                .andExpect(status().isForbidden());

        // Foreign location -> 404, service never called
        doThrow(new IllegalArgumentException("You do not own this location."))
                .when(workspace).requireOwner(OWNER, "other");
        mockMvc.perform(post("/owner/workspace/other/verifactu/authorize")
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/owner/workspace/other/verifactu/refresh")
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().isNotFound());

        verify(verifactuAuthorizations, never()).startSigning(any(), anyString(), anyString(), anyString(), anyString(), any());
        verify(verifactuAuthorizations, never()).refreshForNif(anyString());
    }

    @Test
    void authorizePostDoesNotFallbackToUnverifiedOrFiscalEmailWhenVerifiedEmailIsMissing() throws Exception {
        // Owner has no verified email, even though subscriptions.resolveOwnerEmail and fiscal.email() both have emails
        when(workspace.ownerSigner(OWNER)).thenReturn(Optional.of(new OwnerWorkspacePort.OwnerSigner("Ana García", null)));
        when(verifactuAuthorizations.startSigning(
                eq(COMPLETE), eq(OWNER), eq("Ana García"), isNull(), eq("es"),
                eq("https://fastbite.brasatech.es/owner/workspace/" + TENANT + "/verifactu/return")))
                .thenReturn(StartSigningResult.unavailable("SIGNING_UNAVAILABLE"));

        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/authorize")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?location=" + TENANT))
                .andExpect(flash().attributeExists("error"));

        verify(verifactuAuthorizations).startSigning(
                eq(COMPLETE), eq(OWNER), eq("Ana García"), isNull(), eq("es"),
                eq("https://fastbite.brasatech.es/owner/workspace/" + TENANT + "/verifactu/return"));
    }

    @Test
    void testEnvironmentStatusShowsPlainReasonAndAllowsRetry() throws Exception {
        VerifactuAuthorization testEnv = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.TEST_ENVIRONMENT, "req-test-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", null, null, null, null, null, "TEST_ENVIRONMENT", OWNER,
                Instant.now(), Instant.now(), null, null, Instant.now(), 1, 0, null);
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.refreshForNifOnPageLoad("B09767898")).thenReturn(Optional.of(testEnv));
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(testEnv));

        mockMvc.perform(get("/owner/console").param("location", TENANT)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(
                        "Firmada en el entorno de pruebas de Digital Sign; no vale para producción.")))
                .andExpect(content().string(containsString("Firmar de nuevo")));
    }

    @Test
    void productionValidAuthorizationShowsRevokeDialogWithAllSharedLocationsAndNifInput() throws Exception {
        Instant now = Instant.now();
        VerifactuAuthorization valid = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.VALID, "req-valid-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", "B09767898", "B09767898/signed.pdf", "sha1",
                "B09767898/evidence.pdf", "sha2", null, OWNER,
                now, now, now, null, now, 1, 0, null);
        TenantLocation loc1 = new TenantLocation("1", OWNER, TENANT, "RESTAURANT", null, null, false, false, null);
        TenantLocation loc2 = new TenantLocation("2", OWNER, "bistronorte", "RESTAURANT", null, null, false, false, null);
        TenantLocation locOtherNif = new TenantLocation("3", OWNER, "otrolocal", "RESTAURANT", null, null, false, false, null);
        when(tenantLocationService.getLocationsByOwner(OWNER)).thenReturn(List.of(loc1, loc2, locOtherNif));
        when(workspace.fiscalProfile(OWNER, "bistronorte")).thenReturn(COMPLETE);
        when(workspace.fiscalProfile(OWNER, "otrolocal")).thenReturn(new FiscalProfile(
                "Otro SL", "Otro", "12345678Z", "Calle Sol 2", "28013", "Madrid", "Madrid",
                "600000000", "otro@bistro.es", "OT", new BigDecimal("10")));
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.isCollaborationActive()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(valid));

        String html = mockMvc.perform(get("/owner/console").param("location", TENANT)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html)
                .contains("Revocar autorización")
                .contains("id=\"verifactu-revoke-dialog\"")
                .contains("id=\"verifactu-revoke-nif-input\"")
                .contains("data-expected-nif=\"B09767898\"")
                .contains("Todos estos locales quedarán en pausa de inmediato")
                .contains("<li>bistro</li>")
                .contains("<li>bistronorte</li>")
                .doesNotContain("<li>otrolocal</li>")
                .doesNotContain("firma de prueba");
        assertThat(StandaloneWorkspaceLeakTest.extractReadableText(html)).doesNotContain("sandbox");
    }

    @Test
    void productionRevokeRequiresCsrfOwnerAndMatchingNifAndThenShowsRetryButton() throws Exception {
        // Missing CSRF -> 403
        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/revoke")
                        .param("confirmNif", "B09767898")
                        .with(user(ownerPrincipal())))
                .andExpect(status().isForbidden());

        // Foreign location -> 404
        doThrow(new IllegalArgumentException("You do not own this location."))
                .when(workspace).requireOwner(OWNER, "other");
        mockMvc.perform(post("/owner/workspace/other/verifactu/revoke")
                        .param("confirmNif", "B09767898")
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().isNotFound());

        // Missing or wrong confirmNif in production -> rejected without calling revoke
        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/revoke")
                        .param("confirmNif", "12345678Z")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?location=" + TENANT))
                .andExpect(flash().attribute("error", containsString("El NIF escrito no coincide")));
        verify(verifactuAuthorizations, never()).revoke(anyString(), anyString());

        // Matching NIF (case/hyphen normalized) -> revokes and redirects with notice
        Instant now = Instant.now();
        VerifactuAuthorization revoked = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.REVOKED, "req-valid-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", "B09767898", "B09767898/signed.pdf", "sha1",
                "B09767898/evidence.pdf", "sha2", null, OWNER,
                now.minusSeconds(60), now, now.minusSeconds(60), now, OWNER, now, 2, 0, null);
        when(verifactuAuthorizations.revoke("B09767898", OWNER)).thenReturn(RevokeResult.revoked(revoked));

        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/revoke")
                        .param("confirmNif", "b-09767898")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?location=" + TENANT))
                .andExpect(flash().attribute("notice", containsString("Autorización VERI*FACTU revocada")));
        verify(verifactuAuthorizations).revoke("B09767898", OWNER);

        // After revoking, overview offers "Firmar de nuevo" and hides revoke button
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(revoked));
        String afterHtml = mockMvc.perform(get("/owner/console").param("location", TENANT)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(afterHtml)
                .contains("Firmar de nuevo")
                .doesNotContain("data-verifactu-revoke");
    }

    @Test
    void verifactuStatusEndpointUsesBudgetedRefreshThrottlesRepeatCallsAndRejectsForeignOwner() throws Exception {
        Instant now = Instant.now();
        VerifactuAuthorization inProgress = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.IN_PROGRESS, "req-status-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", null, null, null, null, null, null, OWNER,
                now, now, null, null, now, 0, 0, null);
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(inProgress));

        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/status")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.message").value("Esperando la firma"))
                .andExpect(jsonPath("$.finalState").value(false));

        // Immediate repeat call within cooldown must NOT hammer Digital Sign again
        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/status")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"));

        verify(verifactuAuthorizations, times(1)).refreshForNifOnPageLoad("B09767898");
        verify(verifactuAuthorizations, never()).refreshForNif(anyString());

        // Transition to VALID reports finalState=true
        VerifactuAuthorization valid = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.VALID, "req-status-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", "B09767898", "B09767898/signed.pdf", "sha1",
                "B09767898/evidence.pdf", "sha2", null, OWNER,
                now, now, now, null, now, 1, 0, null);
        when(verifactuAuthorizations.isCollaborationActive()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(valid));

        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/status")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VALID"))
                .andExpect(jsonPath("$.message").value("Firmada y verificada"))
                .andExpect(jsonPath("$.finalState").value(true));

        // Foreign location -> 404
        doThrow(new IllegalArgumentException("You do not own this location."))
                .when(workspace).requireOwner(OWNER, "other");
        mockMvc.perform(get("/owner/workspace/other/verifactu/status")
                        .with(user(ownerPrincipal())))
                .andExpect(status().isNotFound());
    }

    @Test
    void openingStepRendersSameTabFormAutoReturnHintAndStatusAttributesInAllLocales() throws Exception {
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.empty());

        String esHtml = mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(esHtml)
                .contains("data-verifactu-tenant=\"bistro\"")
                .contains("data-verifactu-status-url=\"/owner/workspace/bistro/verifactu/status\"")
                .contains("data-verifactu-state=\"NOT_SIGNED\"")
                .contains("data-verifactu-sign-form")
                .contains("name=\"returnTo\" value=\"/owner/console?view=today&amp;location=bistro\"")
                .contains("Cuando termines de firmar, volverás aquí automáticamente.")
                .doesNotContain("verifactu/authorize\" method=\"post\" target=\"_blank\"");

        String enHtml = mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.ENGLISH)
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(enHtml).contains("When you finish signing, you will return here automatically.");

        String ptHtml = mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.forLanguageTag("pt"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(ptHtml).contains("Quando terminares de assinar, voltarás aqui automaticamente.");
    }

    @Test
    void verifactuReturnSyncsOnMatchingRequestIdShowsOurStateAndRemembersOriginatingConsolePage() throws Exception {
        Instant now = Instant.now();
        VerifactuAuthorization inProgress = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.IN_PROGRESS, "req-ret-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", null, null, null, null, null, null, OWNER,
                now, now, null, null, now, 0, 0, null);
        VerifactuAuthorization valid = new VerifactuAuthorization(
                inProgress.id(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.VALID, "req-ret-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", "B09767898", "B09767898/signed.pdf", "sha1",
                "B09767898/evidence.pdf", "sha2", null, OWNER,
                now, now, now, null, now, 1, 0, null);
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.isCollaborationActive()).thenReturn(true);
        when(verifactuAuthorizations.startSigning(
                eq(COMPLETE), eq(OWNER), eq("Ana García"), eq("ana.verified@bistro.es"), eq("es"),
                eq("https://fastbite.brasatech.es/owner/workspace/" + TENANT + "/verifactu/return")))
                .thenReturn(StartSigningResult.signingUrl("https://digital-sign.example/sign/ret-1", inProgress));

        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/authorize")
                        .param("returnTo", "/owner/console?view=tickets&location=" + TENANT)
                        .session(session)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "https://digital-sign.example/sign/ret-1"));

        when(verifactuAuthorizations.findCurrentForNif("B09767898"))
                .thenReturn(Optional.of(inProgress))
                .thenReturn(Optional.of(valid));

        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/return")
                        .param("requestId", "req-ret-1")
                        .param("status", "signed")
                        .session(session)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?view=tickets&location=" + TENANT))
                .andExpect(flash().attribute("notice", "Firmada y verificada"));

        verify(verifactuAuthorizations).refreshForNifOnPageLoad("B09767898");
        // Session attribute is cleared after consuming
        assertThat(session.getAttribute("verifactu.returnPath." + TENANT)).isNull();
    }

    @Test
    void verifactuReturnIgnoresForgedStatusParamShowsDeclinedAndIgnoresWrongRequestId() throws Exception {
        Instant now = Instant.now();
        VerifactuAuthorization inProgress = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.IN_PROGRESS, "req-forged-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", null, null, null, null, null, null, OWNER,
                now, now, null, null, now, 0, 0, null);
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(inProgress));

        // Forged ?status=signed while our synced state is still IN_PROGRESS must NOT show "Firmada y verificada"
        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/return")
                        .param("requestId", "req-forged-1")
                        .param("status", "signed")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?location=" + TENANT))
                .andExpect(flash().attribute("notice", "Esperando la firma"));

        // Forged ?status=signed while our synced state is DECLINED must show "Has rechazado la firma"
        VerifactuAuthorization declined = new VerifactuAuthorization(
                inProgress.id(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.DECLINED, "req-forged-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", null, null, null, null, null, "DECLINED", OWNER,
                now, now, null, null, now, 1, 0, null);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(declined));

        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/return")
                        .param("requestId", "req-forged-1")
                        .param("status", "signed")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?location=" + TENANT))
                .andExpect(flash().attribute("error", "Has rechazado la firma"));

        verify(verifactuAuthorizations, times(2)).refreshForNifOnPageLoad("B09767898");

        // Wrong requestId must be ignored (no additional refresh call and no flash notice)
        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/return")
                        .param("requestId", "req-other-999")
                        .param("status", "signed")
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/console?location=" + TENANT))
                .andExpect(flash().attributeCount(0));

        verify(verifactuAuthorizations, times(2)).refreshForNifOnPageLoad("B09767898");
    }

    @Test
    void verifactuReturnRejectsForeignOwnerRedirectsAnonymousToLoginAndBlocksOpenRedirects() throws Exception {
        // Anonymous (expired session) -> redirect to /login
        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/return")
                        .param("requestId", "req-1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", containsString("/login")));

        // Foreign owner -> 404
        doThrow(new IllegalArgumentException("You do not own this location."))
                .when(workspace).requireOwner(OWNER, "other");
        mockMvc.perform(get("/owner/workspace/other/verifactu/return")
                        .param("requestId", "req-1")
                        .with(user(ownerPrincipal())))
                .andExpect(status().isNotFound());

        // Open-redirect attempts via returnTo or tampered session must all fall back to /owner/console?location=bistro
        VerifactuAuthorization auth = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.IN_PROGRESS, "req-open-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", null, null, null, null, null, null, OWNER,
                Instant.now(), Instant.now(), null, null, Instant.now(), 0, 0, null);
        when(verifactuAuthorizations.startSigning(
                eq(COMPLETE), eq(OWNER), eq("Ana García"), eq("ana.verified@bistro.es"), eq("es"),
                eq("https://fastbite.brasatech.es/owner/workspace/" + TENANT + "/verifactu/return")))
                .thenReturn(StartSigningResult.signingUrl("https://digital-sign.example/sign/open-1", auth));

        for (String badTarget : List.of(
                "https://evil.test/owner/console",
                "//evil.test/owner/console",
                "/counter",
                "/owner/console\\evil",
                "/owner/console/../admin")) {
            MockHttpSession session = new MockHttpSession();
            mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/authorize")
                            .param("returnTo", badTarget)
                            .session(session)
                            .locale(Locale.forLanguageTag("es"))
                            .with(user(ownerPrincipal()))
                            .with(csrf()))
                    .andExpect(status().is3xxRedirection());

            mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/return")
                            .session(session)
                            .locale(Locale.forLanguageTag("es"))
                            .with(user(ownerPrincipal())))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/console?location=" + TENANT));
        }
    }

    @Test
    void ticketsPageRendersVerifactuAuthorizationBoxInAllLocalesAndRejectsForeignOwner() throws Exception {
        Instant now = Instant.now();
        VerifactuAuthorization revoked = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.REVOKED, "req-rev-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", "B09767898", "B09767898/signed.pdf", "sha1",
                "B09767898/evidence.pdf", "sha2", null, OWNER,
                now, now, now, now, now, 1, 0, null);
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.isCollaborationActive()).thenReturn(true);
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(revoked));

        String ticketsPath = "/owner/console?view=tickets&location=" + TENANT;
        String esHtml = mockMvc.perform(get(ticketsPath)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(esHtml)
                .contains("id=\"tickets-verifactu-auth\"")
                .contains("Obligatorio")
                .contains("data-verifactu-auth-box")
                .contains("data-verifactu-status-url=\"/owner/workspace/" + TENANT + "/verifactu/status\"")
                .contains("En espera")
                .contains("Esta autorización fue revocada.")
                .contains("Firmar de nuevo")
                .contains("name=\"returnTo\" value=\"/owner/console?view=tickets&amp;location=" + TENANT + "\"")
                .doesNotContain("target=\"_blank\" action=\"/owner/workspace/" + TENANT + "/verifactu/authorize\"")
                .doesNotContain("Firma de prueba");

        String enHtml = mockMvc.perform(get(ticketsPath)
                        .locale(Locale.ENGLISH)
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(enHtml).contains("Sign again").contains("This authorisation was revoked.");

        String ptHtml = mockMvc.perform(get(ticketsPath)
                        .locale(Locale.forLanguageTag("pt"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(ptHtml).contains("id=\"tickets-verifactu-auth\"").contains("data-verifactu-sign-form");

        // Another owner's location -> 404
        mockMvc.perform(get("/owner/console?view=tickets&location=other")
                        .with(user(ownerPrincipal())))
                .andExpect(status().isNotFound());
    }

    @Test
    void ticketsPageAuthorizeReturnRevokeAndRefreshRoundTripAndBlockOpenRedirects() throws Exception {
        Instant now = Instant.now();
        String ticketsPath = "/owner/console?view=tickets&location=" + TENANT;
        VerifactuAuthorization inProgress = new VerifactuAuthorization(
                UUID.randomUUID(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.IN_PROGRESS, "req-tkt-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", null, null, null, null, null, null, OWNER,
                now, now, null, null, now, 0, 0, null);
        VerifactuAuthorization valid = new VerifactuAuthorization(
                inProgress.id(), "B09767898", "Bistro Ana SL",
                VerifactuAuthorizationStatus.VALID, "req-tkt-1", "verifactu-B09767898-1", 1,
                "tpl-1", "Ana García", "B09767898", "B09767898/signed.pdf", "sha1",
                "B09767898/evidence.pdf", "sha2", null, OWNER,
                now, now, now, null, now, 1, 0, null);
        when(verifactuAuthorizations.isSigningConfigured()).thenReturn(true);
        when(verifactuAuthorizations.isCollaborationActive()).thenReturn(true);
        when(verifactuAuthorizations.startSigning(
                eq(COMPLETE), eq(OWNER), eq("Ana García"), eq("ana.verified@bistro.es"), eq("es"),
                eq("https://fastbite.brasatech.es/owner/workspace/" + TENANT + "/verifactu/return")))
                .thenReturn(StartSigningResult.signingUrl("https://digital-sign.example/sign/tkt-1", inProgress));

        // 1. Start signing from Tickets page -> return lands back on Tickets page
        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/authorize")
                        .param("returnTo", ticketsPath)
                        .session(session)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("https://digital-sign.example/sign/tkt-1"));

        when(verifactuAuthorizations.findCurrentForNif("B09767898"))
                .thenReturn(Optional.of(inProgress))
                .thenReturn(Optional.of(valid));

        mockMvc.perform(get("/owner/workspace/" + TENANT + "/verifactu/return")
                        .param("requestId", "req-tkt-1")
                        .session(session)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(ticketsPath))
                .andExpect(flash().attribute("notice", "Firmada y verificada"));

        // 2. VALID state on Tickets page renders revoke button and revoke dialog with returnTo
        when(verifactuAuthorizations.findCurrentForNif("B09767898")).thenReturn(Optional.of(valid));
        String validHtml = mockMvc.perform(get(ticketsPath)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(validHtml)
                .contains("id=\"tickets-verifactu-auth\"")
                .contains("Firmada y verificada")
                .doesNotContain("Obligatorio")
                .contains("data-verifactu-revoke")
                .contains("id=\"verifactu-revoke-dialog\"")
                .contains("id=\"verifactu-revoke-nif-input\"")
                .contains("name=\"returnTo\" value=\"/owner/console?view=tickets&amp;location=" + TENANT + "\"");

        // 3. Revoke from Tickets page redirects back to Tickets page
        when(verifactuAuthorizations.revoke("B09767898", OWNER)).thenReturn(RevokeResult.revoked(valid));
        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/revoke")
                        .param("confirmNif", "B09767898")
                        .param("returnTo", ticketsPath)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(ticketsPath))
                .andExpect(flash().attributeExists("notice"));

        // 4. Refresh from Tickets page redirects back to Tickets page
        mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/refresh")
                        .param("returnTo", ticketsPath)
                        .locale(Locale.forLanguageTag("es"))
                        .with(user(ownerPrincipal()))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(ticketsPath))
                .andExpect(flash().attributeExists("notice"));

        // 5. Open-redirect attempts on revoke and refresh fall back to /owner/console?location=bistro
        for (String badTarget : List.of("https://evil.test", "//evil.test/owner/console", "/counter")) {
            mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/revoke")
                            .param("confirmNif", "B09767898")
                            .param("returnTo", badTarget)
                            .with(user(ownerPrincipal()))
                            .with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/console?location=" + TENANT));
            mockMvc.perform(post("/owner/workspace/" + TENANT + "/verifactu/refresh")
                            .param("returnTo", badTarget)
                            .with(user(ownerPrincipal()))
                            .with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/console?location=" + TENANT));
        }
    }

    @Test
    void openingChecklistShowsCounterPaymentMethodStepInEsEnPtAndMarksDoneWhenActive() throws Exception {
        var progress = new SetupProgress(true, true, true, false).withOpening(true, false);
        var dineOnly = new RestaurantSettings(true, false, 0, 0, false);

        // Incomplete counter payment step -> pending & next-step link points to /{tenant}/backoffice?section=payment
        when(workspace.summary(OWNER, TENANT)).thenReturn(new OwnerWorkspaceService.Summary(
                progress, 5, dineOnly, COMPLETE, null, true, false, false, true, true, false));

        String esHtml = mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.forLanguageTag("es")).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(esHtml)
                .contains("id=\"opening-step-counter-payments\"")
                .contains("Activa al menos un método de pago (Gestión → Pagos)")
                .contains("href=\"/" + TENANT + "/backoffice?section=payment\"")
                .contains("id=\"opening-next-action\" href=\"/" + TENANT + "/backoffice?section=payment\"");

        String enHtml = mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.ENGLISH).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(enHtml)
                .contains("id=\"opening-step-counter-payments\"")
                .contains("Enable at least one payment method (Management → Payments)")
                .contains("href=\"/" + TENANT + "/backoffice?section=payment\"");

        String ptHtml = mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.forLanguageTag("pt")).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(ptHtml)
                .contains("id=\"opening-step-counter-payments\"")
                .contains("Ativa pelo menos um método de pagamento (Gestão → Pagamentos)")
                .contains("href=\"/" + TENANT + "/backoffice?section=payment\"");

        // Complete counter payment step -> checkmark done
        when(workspace.summary(OWNER, TENANT)).thenReturn(new OwnerWorkspaceService.Summary(
                progress, 5, dineOnly, COMPLETE, null, true, false, false, true, true, true));
        String doneHtml = mockMvc.perform(get("/owner/console?view=today&location=" + TENANT)
                        .locale(Locale.forLanguageTag("es")).with(user(ownerPrincipal())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(doneHtml)
                .contains("id=\"opening-step-counter-payments\"><span class=\"step-number done\">✓</span>");
    }
}
