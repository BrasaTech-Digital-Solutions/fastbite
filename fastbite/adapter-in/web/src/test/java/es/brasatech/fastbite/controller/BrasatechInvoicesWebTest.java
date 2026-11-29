package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments;
import es.brasatech.fastbite.application.billing.BrasatechInvoiceService;
import es.brasatech.fastbite.application.billing.BrasatechInvoiceSettings;
import es.brasatech.fastbite.application.billing.BrasatechInvoiceStore;
import es.brasatech.fastbite.application.office.UserService;
import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.PendingSignupService;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.verifactu.VerifactuService;
import es.brasatech.fastbite.domain.billing.BrasatechInvoice;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.domain.verifactu.VerifactuStatus;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.security.TenantUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** J52: the owner sees and downloads only their location's invoices; admins list, download and assign. */
@WebMvcTest(controllers = {BillingController.class, PlatformBrasatechInvoicesController.class})
@ContextConfiguration(classes = {
        TestConfig.class,
        BrasatechInvoicesWebTest.LocalBeans.class,
        BillingController.class,
        PlatformBrasatechInvoicesController.class,
        PlatformOfferAdvice.class,
        SecurityConfig.class
})
class BrasatechInvoicesWebTest {

    @TestConfiguration
    static class LocalBeans {
        @Bean PlatformEnvironment platformEnvironment() { return new PlatformEnvironment("production"); }
        @Bean PlatformAdmins platformAdmins() { return new PlatformAdmins("brasatech"); }
        @Bean PlatformLink platformLink(PlatformEnvironment env) { return new PlatformLink(env, "", "", "", true); }
        @Bean MessageSource messageSource() {
            ResourceBundleMessageSource ms = new ResourceBundleMessageSource();
            ms.setBasename("i18n/messages");
            ms.setDefaultEncoding("UTF-8");
            return ms;
        }
    }

    @Autowired private MockMvc mockMvc;
    @MockitoBean private SubscriptionService subscriptions;
    @MockitoBean private TenantLocationService locations;
    @MockitoBean private BrasatechInvoiceService invoices;
    @MockitoBean private AdminAuditPort audit;
    @MockitoBean private PendingSignupService pendingSignupService;
    @MockitoBean private PasswordEncoder passwordEncoder;
    @MockitoBean private UserService userService;

    private static final BrasatechInvoice INVOICE = new BrasatechInvoice("inv-1", "in_1", "in_1", "F1", "FB-2026", 1,
            "FB-2026-000001", OffsetDateTime.parse("2026-11-29T11:00:00+01:00"), "bistro", "alice",
            new BrasatechInvoice.Party("B09767898", "BRASATECH DIGITAL SOLUTIONS S.L.", "Santa Pola"),
            new BrasatechInvoice.Party("12345678Z", "Bistro SL", "Calle Mayor 1, 28013 Madrid"), null,
            "Suscripción FastBite - plan Restaurante", null, null, 4050, 850, 4900, new BigDecimal("21.00"), true, "EUR",
            null, true);

    private static MockHttpSession session(String username) {
        var authorities = AuthorityUtils.createAuthorityList("ROLE_OWNER");
        var user = new TenantUser(username, "hash", true, authorities, null);
        var session = new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT",
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, null, authorities)));
        return session;
    }

    private static TenantLocation location(String tenant, String owner) {
        return new TenantLocation(tenant, owner, tenant, "RESTAURANT", null, null, false, false);
    }

    @BeforeEach
    void setUp() {
        when(locations.getLocation("bistro")).thenReturn(Optional.of(location("bistro", "alice")));
        when(locations.getLocationsByOwner(anyString())).thenReturn(List.of());
        when(invoices.ownerDocument(anyString(), anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        when(invoices.ownerDocument(eq("bistro"), eq("alice"), eq("inv-1"), anyString())).thenReturn(Optional.of(
                new BrasatechInvoiceDocuments.Document("inv-1", "FB-2026-000001", "bistro", false, "FB-2026-000001.pdf",
                        "49,00 €", "%PDF-1.4 test".getBytes())));
        when(invoices.settings()).thenReturn(new BrasatechInvoiceSettings("B09767898", "BRASATECH", "Santa Pola", "FB",
                "FBR", "x", "y", new BigDecimal("21"), 40000, java.time.ZoneId.of("Europe/Madrid"), false));
        when(invoices.summary()).thenReturn(new VerifactuService.Summary(true, "AEAT", true,
                new EnumMap<>(VerifactuStatus.class), null, List.of(), true));
    }

    @Test
    void theOwnerSeesTheLocationsInvoicesAndDownloadsTheirPdf() throws Exception {
        when(subscriptions.account("bistro", "alice")).thenReturn(new BillingAccount("bistro", "alice", "bk",
                Instant.now(), "active", "cus_1", "sub_1", 0, 0, false, null, null, 0, 1));
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location("bistro", "alice")));
        when(invoices.forOwner("bistro", "alice")).thenReturn(List.of(
                new BrasatechInvoiceStore.Listed(INVOICE, VerifactuStatus.ACCEPTED, null)));

        mockMvc.perform(get("/owner/billing/bistro").session(session("alice")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Tus facturas")))
                .andExpect(content().string(containsString("FB-2026-000001")))
                .andExpect(content().string(containsString("/owner/billing/bistro/invoices/inv-1.pdf")));

        mockMvc.perform(get("/owner/billing/bistro/invoices/inv-1.pdf").session(session("alice")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"))
                .andExpect(header().string("Content-Disposition", containsString("FB-2026-000001.pdf")))
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void nobodyButTheOwnerCanDownloadAnInvoice() throws Exception {
        mockMvc.perform(get("/owner/billing/bistro/invoices/inv-1.pdf").session(session("mallory")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/owner/billing/other/invoices/inv-1.pdf").session(session("alice")))
                .andExpect(status().isNotFound());
        // Not signed in: sent to the login page, never the PDF
        mockMvc.perform(get("/owner/billing/bistro/invoices/inv-1.pdf"))
                .andExpect(status().is3xxRedirection());
        // Even an admin uses the admin console's own link
        mockMvc.perform(get("/owner/billing/bistro/invoices/inv-1.pdf").session(session("brasatech")))
                .andExpect(status().isNotFound());
    }

    @Test
    void adminsListInvoicesAndUnmatchedOnesWithTheirAeatState() throws Exception {
        when(invoices.count()).thenReturn(1);
        when(invoices.list(anyInt(), anyInt())).thenReturn(List.of(
                new BrasatechInvoiceStore.Listed(INVOICE, VerifactuStatus.ACCEPTED, null)));
        SubscriptionInvoicePaidEvent event = new SubscriptionInvoicePaidEvent("evt_o", "in_orphan", "sub_o", "cus_o", "",
                null, 4900, 4900, 0, "eur", Instant.now(), null, null, "orphan@example.test", null, null);
        when(invoices.unmatched()).thenReturn(List.of(new BrasatechInvoiceStore.Unmatched("in_orphan", "sub_o", 4900,
                "eur", Instant.now(), "NO_LOCATION", event, null, null, null, null)));

        mockMvc.perform(get("/owner/platform/invoices").session(session("brasatech")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Facturas Brasatech")))
                .andExpect(content().string(containsString("FB-2026-000001")))
                .andExpect(content().string(containsString("Aceptado")))
                .andExpect(content().string(containsString("49,00 €")))
                .andExpect(content().string(containsString("in_orphan")))
                .andExpect(content().string(containsString("Asignar a restaurante")))
                .andExpect(content().string(containsString("/owner/platform/invoices/inv-1.pdf")))
                .andExpect(content().string(not(containsString("Sandbox"))))
                .andExpect(content().string(not(containsString("sandbox.fastbite"))));

        mockMvc.perform(get("/owner/platform/invoices").session(session("alice"))).andExpect(status().isNotFound());

        when(invoices.adminDocument(eq("inv-1"), anyString())).thenReturn(Optional.of(new BrasatechInvoiceDocuments.Document(
                "inv-1", "FB-2026-000001", "bistro", false, "FB-2026-000001.pdf", "49,00 €", "%PDF".getBytes())));
        mockMvc.perform(get("/owner/platform/invoices/inv-1.pdf").session(session("brasatech")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"));
        mockMvc.perform(get("/owner/platform/invoices/inv-1.pdf").session(session("alice")))
                .andExpect(status().isNotFound());
    }

    @Test
    void assigningAnUnmatchedInvoiceIssuesItAndIsAudited() throws Exception {
        when(invoices.assign("in_orphan", "bistro", "brasatech")).thenReturn(INVOICE);

        mockMvc.perform(post("/owner/platform/invoices/unmatched/in_orphan/assign").param("tenant", " Bistro ")
                        .session(session("brasatech")).with(csrf()).locale(Locale.ENGLISH))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/platform/invoices"))
                .andExpect(flash().attribute("notice", containsString("FB-2026-000001")));
        verify(audit).record(eq("brasatech"), eq("BRASATECH_INVOICE_ASSIGN"), eq("alice"), eq("bistro"),
                eq("unmatched in_orphan"), eq("FB-2026-000001"), anyString(), any());

        when(invoices.assign("in_twice", "bistro", "brasatech")).thenThrow(new IllegalStateException("assigned"));
        mockMvc.perform(post("/owner/platform/invoices/unmatched/in_twice/assign").param("tenant", "bistro")
                        .session(session("brasatech")).with(csrf()).locale(Locale.ENGLISH))
                .andExpect(flash().attributeExists("error"));
        verify(audit, never()).record(anyString(), anyString(), anyString(), anyString(), eq("unmatched in_twice"),
                anyString(), anyString(), any());

        // Not an admin: nothing happens
        mockMvc.perform(post("/owner/platform/invoices/unmatched/in_orphan/assign").param("tenant", "bistro")
                        .session(session("alice")).with(csrf()))
                .andExpect(status().isNotFound());
        verify(invoices, never()).assign(anyString(), anyString(), eq("alice"));
    }
}
