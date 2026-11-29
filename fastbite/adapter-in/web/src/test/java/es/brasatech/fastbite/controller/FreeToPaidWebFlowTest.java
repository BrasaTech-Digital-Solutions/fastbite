package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.office.UserService;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.PendingSignupService;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.domain.user.Role;
import es.brasatech.fastbite.domain.user.UserDto;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.security.TenantUser;
import es.brasatech.fastbite.security.UserDetailsServiceImpl;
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

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {BillingController.class, SignupController.class})
@ContextConfiguration(classes = {
        TestConfig.class,
        FreeToPaidWebFlowTest.LocalBeans.class,
        BillingController.class,
        PlatformOfferAdvice.class,
        SignupController.class,
        SecurityConfig.class
})
class FreeToPaidWebFlowTest {

    @TestConfiguration
    static class LocalBeans {
        @Bean
        PlatformEnvironment platformEnvironment() {
            return new PlatformEnvironment("production");
        }

        @Bean
        PlatformAdmins platformAdmins() {
            return new PlatformAdmins("brasatech");
        }

        @Bean
        PlatformLink platformLink(PlatformEnvironment env) {
            return new PlatformLink(env, "", "", "", true);
        }

        @Bean
        MessageSource messageSource() {
            ResourceBundleMessageSource ms = new ResourceBundleMessageSource();
            ms.setBasename("i18n/messages");
            ms.setDefaultEncoding("UTF-8");
            return ms;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MessageSource messageSource;

    @MockitoBean
    private SubscriptionService subscriptions;

    @MockitoBean
    private TenantLocationService locations;

    @MockitoBean
    private PendingSignupService pendingSignupService;

    @MockitoBean
    private PasswordEncoder passwordEncoder;

    private static MockHttpSession ownerSession(String username) {
        var authorities = AuthorityUtils.createAuthorityList("ROLE_OWNER");
        var user = new TenantUser(username, "hash", true, authorities, null);
        var session = new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT",
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, null, authorities)));
        return session;
    }

    private static TenantLocation location(String tenant) {
        return new TenantLocation(tenant, "alice", tenant, "RESTAURANT", null, null, false, false);
    }

    @Test
    void billingPageShowsDistinctCanceledBannerAndAutoRefreshesOnReturn() throws Exception {
        BillingAccount acc = new BillingAccount("bistro", "alice", "bk1", Instant.now().minus(5, ChronoUnit.DAYS),
                "LOCAL_TRIAL", null, null, 0, 0, false, "cs_open_1", "https://checkout.stripe.com/1",
                Instant.now().plusSeconds(3600).getEpochSecond(), 1);
        when(subscriptions.account("bistro", "alice")).thenReturn(acc);
        when(subscriptions.configured()).thenReturn(true);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location("bistro")));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(location("bistro")));

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).param("checkout", "canceled").locale(Locale.ENGLISH))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Checkout was canceled")));

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).param("checkout", "returned").locale(Locale.ENGLISH))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Back from checkout")));
        verify(subscriptions).refreshCheckout("cs_open_1");
    }

    @Test
    void billingPageShowsPastDueBannerAndResumeButtonForScheduledCancellation() throws Exception {
        long periodEnd = Instant.now().plus(15, ChronoUnit.DAYS).getEpochSecond();
        BillingAccount pastDue = new BillingAccount("bistro", "alice", "bk1", Instant.now().minus(40, ChronoUnit.DAYS),
                "past_due", "cus_1", "sub_1", periodEnd, 0, false, null, null, 0, 1);
        when(subscriptions.account("bistro", "alice")).thenReturn(pastDue);
        when(subscriptions.configured()).thenReturn(true);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location("bistro")));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(location("bistro")));

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).locale(Locale.ENGLISH))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Payment failed")));

        BillingAccount canceling = new BillingAccount("bistro", "alice", "bk1", Instant.now().minus(40, ChronoUnit.DAYS),
                "active", "cus_1", "sub_1", periodEnd, 0, true, null, null, 0, 1);
        when(subscriptions.account("bistro", "alice")).thenReturn(canceling);

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).locale(Locale.ENGLISH))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Resume subscription")))
                .andExpect(content().string(containsString("Active (cancels at period end)")));

        mockMvc.perform(post("/owner/billing/bistro/resume").session(ownerSession("alice")).with(csrf()).locale(Locale.ENGLISH))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/billing/bistro"))
                .andExpect(flash().attributeExists("notice"));
        verify(subscriptions).resumeSubscription("bistro", "alice");
    }

    @Test
    void returnFromAPaidCheckoutConfirmsTheActivePlanAndHidesTrialRows() throws Exception {
        long periodEnd = Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond();
        BillingAccount pending = new BillingAccount("bistro", "alice", "bk1", Instant.now().minus(29, ChronoUnit.DAYS).minus(2, ChronoUnit.HOURS),
                "LOCAL_TRIAL", null, null, 0, 0, false, "cs_paid_1", null, Instant.now().plusSeconds(3600).getEpochSecond(), 1);
        BillingAccount active = new BillingAccount("bistro", "alice", "bk1", pending.trialStartedAt(),
                "active", "cus_1", "sub_1", periodEnd, 0, false, "cs_paid_1", null, 0, 1);
        when(subscriptions.account("bistro", "alice")).thenReturn(pending, active);
        when(subscriptions.configured()).thenReturn(true);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location("bistro")));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(location("bistro")));

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).param("checkout", "returned").locale(Locale.ENGLISH))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Payment confirmed. Your Restaurant plan is active.")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("Back from checkout"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("Trial days remaining"))));
        verify(subscriptions).refreshCheckout("cs_paid_1");
    }

    @Test
    void aPlanBoughtDuringTheTrialSaysSoAndWhenTheFirstChargeIs() throws Exception {
        long trialEnd = Instant.now().plus(20, ChronoUnit.DAYS).getEpochSecond();
        BillingAccount trialing = new BillingAccount("bistro", "alice", "bk1", Instant.now().minus(10, ChronoUnit.DAYS),
                "trialing", "cus_1", "sub_1", trialEnd, trialEnd, false, null, null, 0, 1);
        when(subscriptions.account("bistro", "alice")).thenReturn(trialing);
        when(subscriptions.configured()).thenReturn(true);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location("bistro")));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(location("bistro")));

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Plan Restaurante activado · gratis hasta el")))
                .andExpect(content().string(containsString("primer cobro el")));
    }

    @Test
    void pastDueInGraceSaysUntilWhenOrdersStayOpen() throws Exception {
        long periodEnd = Instant.now().plus(29, ChronoUnit.DAYS).getEpochSecond();
        BillingAccount pastDue = new BillingAccount("bistro", "alice", "bk1", Instant.now().minus(40, ChronoUnit.DAYS),
                "past_due", "cus_1", "sub_1", periodEnd, 0, false, null, null, 0, 1).withPastDueSince(Instant.now().minus(1, ChronoUnit.DAYS));
        when(subscriptions.account("bistro", "alice")).thenReturn(pastDue);
        when(subscriptions.configured()).thenReturn(true);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location("bistro")));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(location("bistro")));

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Pago fallido: los pedidos siguen abiertos hasta el")))
                .andExpect(content().string(containsString("Pago pendiente · pedidos abiertos hasta el")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("los pedidos nuevos están pausados"))));

        BillingAccount paused = pastDue.withPastDueSince(Instant.now().minus(3, ChronoUnit.DAYS).minusSeconds(60));
        when(subscriptions.account("bistro", "alice")).thenReturn(paused);
        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("los pedidos nuevos están pausados")));
    }

    @Test
    void checkoutBeforeOpeningSaysPaidBillingStartsToday() throws Exception {
        BillingAccount notOpened = new BillingAccount("bistro", "alice", "bk1", null,
                "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0);
        when(subscriptions.account("bistro", "alice")).thenReturn(notOpened);
        when(subscriptions.configured()).thenReturn(true);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location("bistro")));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(location("bistro")));

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Si activas Restaurante ahora, el cobro empieza hoy.")));
    }

    @Test
    void endedTrialShowsWhatIsBlockedAndHowToRecover() throws Exception {
        BillingAccount ended = new BillingAccount("bistro", "alice", "bk1", Instant.now().minus(31, ChronoUnit.DAYS),
                "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0);
        when(subscriptions.account("bistro", "alice")).thenReturn(ended);
        when(subscriptions.configured()).thenReturn(true);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location("bistro")));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(location("bistro")));

        mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).locale(Locale.forLanguageTag("pt")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("O seu período de teste terminou")))
                .andExpect(content().string(containsString("/owner/billing/bistro/checkout")));
    }

    @Test
    void overridePlanToFreeWhileSubscribedRedirectsWithClearError() throws Exception {
        long periodEnd = Instant.now().plus(15, ChronoUnit.DAYS).getEpochSecond();
        BillingAccount active = new BillingAccount("bistro", "alice", "bk1", Instant.now().minus(40, ChronoUnit.DAYS),
                "active", "cus_1", "sub_1", periodEnd, 0, false, null, null, 0, 1);
        when(subscriptions.account("bistro", "alice")).thenReturn(active);
        doThrow(new IllegalArgumentException("Cancel your active subscription before switching to the Free plan."))
                .when(subscriptions).updateTenantPlan("bistro", "alice", "FREE");

        mockMvc.perform(post("/owner/billing/bistro/override-plan")
                        .session(ownerSession("alice"))
                        .param("plan", "FREE")
                        .with(csrf())
                        .locale(Locale.ENGLISH))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/owner/billing/bistro"))
                .andExpect(flash().attribute("error", "Cancel your active subscription before switching to the Free plan."));
    }

    @Test
    void expiredSessionOnSignupResendOrChangeRedirectsToSignup() throws Exception {
        mockMvc.perform(post("/signup/check-email/resend").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/signup"));

        mockMvc.perform(post("/signup/check-email/change").param("email", "a@example.test").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/signup"));
    }

    @Test
    void loginTrimsWhitespaceAroundVerifiedEmailAndUsername() {
        UserService userService = mock(UserService.class);
        TenantLocationService locationService = mock(TenantLocationService.class);
        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink link = new PlatformLink(prod, "", "", "", true);
        UserDetailsServiceImpl uds = new UserDetailsServiceImpl(userService, locationService, link);

        UserDto owner = new UserDto("1", "alice", "hash", "Alice", Set.of(Role.OWNER), true, null);
        when(userService.findByUsername("alice@example.test")).thenReturn(Optional.empty());
        when(userService.findByVerifiedEmail("alice@example.test")).thenReturn(Optional.of(owner));

        var details = uds.loadUserByUsername("  alice@example.test  ");
        assertThat(details.getUsername()).isEqualTo("alice");
    }

    @Test
    void sandboxPlanLabelExistsInEsEnPt() {
        assertThat(messageSource.getMessage("workspace.billing.sandbox.plan", null, Locale.forLanguageTag("es")))
                .isEqualTo("Plan: prueba / sin cobro");
        assertThat(messageSource.getMessage("workspace.billing.sandbox.plan", null, Locale.ENGLISH))
                .isEqualTo("Plan: trial / no charge");
        assertThat(messageSource.getMessage("workspace.billing.sandbox.plan", null, Locale.forLanguageTag("pt")))
                .isEqualTo("Plano: teste / sem cobrança");
    }
}
