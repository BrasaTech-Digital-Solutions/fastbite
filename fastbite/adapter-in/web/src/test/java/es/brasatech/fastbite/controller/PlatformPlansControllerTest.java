package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.SubscriptionPlanService;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.config.WebConfig;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanFeature;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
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
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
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

class PlatformPlansControllerTest {

    static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    static final PlanDefinition RESTAURANT = new PlanDefinition("RESTAURANT", "Restaurante", "Restaurant", "Restaurante",
            "BASE", "LOCATION", true, false, 10, 30, EnumSet.of(PlanFeature.ANALYTICS, PlanFeature.KDS_TIMERS), NOW, "V57");
    static final PlanDefinition PLUS = new PlanDefinition("PLUS", "Plus", "Plus", "Plus", "BASE", "LOCATION", true, false,
            20, 30, EnumSet.of(PlanFeature.AI_IMPORTER), NOW, "brasatech");
    static final PlanPrice RESTAURANT_V1 = new PlanPrice("v1", "RESTAURANT", 1, "eur", 4900, "month", "exclusive",
            "fastbite_plan_restaurant", "price_r1", null, null, "fastbite_restaurant_v1", true, NOW, "V57");
    static final PlanPrice RESTAURANT_V2 = new PlanPrice("v2", "RESTAURANT", 2, "eur", 5900, "month", "exclusive",
            "fastbite_plan_restaurant", "price_r2_test", "fastbite_plan_restaurant", "price_r2_live",
            "fastbite_restaurant_v2", false, NOW, "brasatech");
    static final PlanPrice PLUS_V1 = new PlanPrice("p1", "PLUS", 1, "eur", 7990, "month", "inclusive",
            null, null, null, null, "fastbite_plus_v1", true, NOW, "brasatech");

    static MockHttpSession ownerSession(String username) {
        var authorities = AuthorityUtils.createAuthorityList("ROLE_OWNER");
        var user = new TenantUser(username, "hash", true, authorities, null);
        var session = new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT",
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, null, authorities)));
        return session;
    }

    @Nested
    @WebMvcTest(controllers = {PlatformPlansController.class, BillingController.class})
    @ContextConfiguration(classes = {TestConfig.class, PlatformPlansController.class, BillingController.class,
            PlatformOfferAdvice.class, BadRequestAdvice.class, SecurityConfig.class, TenantRoutingResolver.class,
            WebConfig.class, PlatformEnvironment.class, PlatformAdmins.class})
    @TestPropertySource(properties = {
            "fastbite.environment=production",
            "fastbite.platform.admins=brasatech",
            "spring.messages.basename=i18n/messages"
    })
    class InProduction {
        @Autowired private MockMvc mockMvc;
        @MockitoBean private SubscriptionPlanService plans;
        @MockitoBean private SubscriptionService subscriptions;
        @MockitoBean private TenantLocationService locations;

        @BeforeEach
        void setUp() {
            es.brasatech.fastbite.config.RegisteredTenants.all(locations);
            when(locations.getLocationByCustomDomain(anyString())).thenReturn(Optional.empty());
            when(locations.getLocationsByOwner(anyString())).thenReturn(List.of());
            when(plans.plans()).thenReturn(List.of(RESTAURANT, PLUS));
            when(plans.currentPrice("RESTAURANT")).thenReturn(Optional.of(RESTAURANT_V1));
            when(plans.currentPrice("PLUS")).thenReturn(Optional.of(PLUS_V1));
            when(plans.stripeMode()).thenReturn(Optional.of(StripeMode.TEST));
            var restaurantEntry = new SubscriptionPlanService.AdminPlan(RESTAURANT,
                    List.of(new SubscriptionPlanService.PriceRow(RESTAURANT_V2, false, 0),
                            new SubscriptionPlanService.PriceRow(RESTAURANT_V1, true, 3)));
            var plusEntry = new SubscriptionPlanService.AdminPlan(PLUS,
                    List.of(new SubscriptionPlanService.PriceRow(PLUS_V1, true, 0)));
            when(plans.adminPlans("brasatech")).thenReturn(List.of(restaurantEntry, plusEntry));
            when(plans.adminPlan("brasatech", "RESTAURANT")).thenReturn(Optional.of(restaurantEntry));
            when(plans.adminPlan("brasatech", "PLUS")).thenReturn(Optional.of(plusEntry));
        }

        @Test
        void adminListsPlansWithPriceFromDataAndSubscriberCounts() throws Exception {
            mockMvc.perform(get("/owner/platform/plans").session(ownerSession("brasatech")).locale(Locale.forLanguageTag("es")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Planes")))
                    .andExpect(content().string(containsString("49 € + IVA / mes")))
                    .andExpect(content().string(containsString("Pruebas ✓ · Real —")))
                    .andExpect(content().string(containsString("Pruebas — · Real —")))
                    .andExpect(content().string(containsString("79,90 € IVA incluido / mes")))
                    .andExpect(content().string(containsString("RESTAURANT · BASE · LOCATION")))
                    .andExpect(content().string(containsString("href=\"/owner/platform/plans/PLUS\"")));
            mockMvc.perform(get("/owner/platform/plans/RESTAURANT").session(ownerSession("brasatech")).locale(Locale.ENGLISH))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Test ✓ · Live —")))
                    .andExpect(content().string(containsString("Test ✓ · Live ✓")))
                    .andExpect(content().string(containsString("Test: price_r1")))
                    .andExpect(content().string(containsString("Live: price_r2_live")));
            mockMvc.perform(get("/owner/platform/plans/RESTAURANT").session(ownerSession("brasatech")).locale(Locale.forLanguageTag("pt")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Teste ✓ · Real —")))
                    .andExpect(content().string(containsString("Teste ✓ · Real ✓")));
            mockMvc.perform(get("/owner/platform/plans/PLUS").session(ownerSession("brasatech")).locale(Locale.ENGLISH))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("fastbite_plus_v1")))
                    .andExpect(content().string(containsString("Test — · Live —")))
                    .andExpect(content().string(containsString("Not in Stripe yet")))
                    .andExpect(content().string(containsString("Create in Stripe")))
                    .andExpect(content().string(containsString("79.90 € VAT included / month")));
            // In LIVE mode, a version that only has a TEST price offers "Create in Stripe"
            when(plans.stripeMode()).thenReturn(Optional.of(StripeMode.LIVE));
            mockMvc.perform(get("/owner/platform/plans/RESTAURANT").session(ownerSession("brasatech")).locale(Locale.ENGLISH))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("/owner/platform/plans/RESTAURANT/prices/v1/stripe")))
                    .andExpect(content().string(not(containsString("/owner/platform/plans/RESTAURANT/prices/v2/stripe"))));
            mockMvc.perform(get("/owner/platform/plans/NOPE").session(ownerSession("brasatech")))
                    .andExpect(status().isNotFound());
        }

        @Test
        void adminCreatesAPlanAddsAVersionAndDeactivatesIt() throws Exception {
            when(plans.createPlan(eq("brasatech"), any())).thenReturn(PLUS);
            mockMvc.perform(post("/owner/platform/plans").session(ownerSession("brasatech")).with(csrf())
                            .param("code", "plus").param("nameEs", "Plus").param("trialDays", "30").param("sortOrder", "20")
                            .param("feature", "AI_IMPORTER", "ANALYTICS"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/plans/PLUS"));
            verify(plans).createPlan("brasatech", new SubscriptionPlanService.NewPlan("plus", "Plus", null, null, 30, 20,
                    EnumSet.of(PlanFeature.AI_IMPORTER, PlanFeature.ANALYTICS)));

            when(plans.addPrice("brasatech", "PLUS", 7990, "month", "inclusive"))
                    .thenReturn(new SubscriptionPlanService.PriceResult(PLUS_V1.withStripe(StripeMode.TEST, "fastbite_plan_plus", "price_p1"), null));
            mockMvc.perform(post("/owner/platform/plans/PLUS/prices").session(ownerSession("brasatech")).with(csrf())
                            .param("amount", "79,90").param("interval", "month").param("taxBehavior", "inclusive"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/owner/platform/plans/PLUS"))
                    .andExpect(flash().attributeExists("notice"));
            verify(plans).addPrice("brasatech", "PLUS", 7990, "month", "inclusive");

            mockMvc.perform(post("/owner/platform/plans/PLUS/prices").session(ownerSession("brasatech")).with(csrf())
                            .param("amount", "79.999").param("interval", "month").param("taxBehavior", "inclusive"))
                    .andExpect(flash().attributeExists("error"));

            mockMvc.perform(post("/owner/platform/plans/PLUS/prices/p1/active").session(ownerSession("brasatech")).with(csrf())
                            .param("active", "false"))
                    .andExpect(status().is3xxRedirection());
            verify(plans).setPriceActive("brasatech", "p1", false);

            mockMvc.perform(post("/owner/platform/plans/PLUS/flags").session(ownerSession("brasatech")).with(csrf())
                            .param("active", "true").param("hidden", "true"))
                    .andExpect(status().is3xxRedirection());
            verify(plans).setPlanFlags("brasatech", "PLUS", true, true);

            mockMvc.perform(post("/owner/platform/plans/PLUS/features").session(ownerSession("brasatech")).with(csrf())
                            .param("feature", "KDS_TIMERS"))
                    .andExpect(status().is3xxRedirection());
            verify(plans).setFeatures("brasatech", "PLUS", Set.of(PlanFeature.KDS_TIMERS));
        }

        @Test
        void otherOwnersAndAnonymousUsersCannotSeeOrChangePlans() throws Exception {
            mockMvc.perform(get("/owner/platform/plans").session(ownerSession("cafeowner")))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/owner/platform/plans").session(ownerSession("cafeowner")).with(csrf())
                            .param("code", "PLUS").param("nameEs", "Plus"))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/owner/platform/plans/RESTAURANT/prices").session(ownerSession("cafeowner")).with(csrf())
                            .param("amount", "1").param("interval", "month").param("taxBehavior", "exclusive"))
                    .andExpect(status().isNotFound());
            mockMvc.perform(get("/owner/platform/plans"))
                    .andExpect(status().isNotFound());
            verify(plans, never()).createPlan(anyString(), any());
            verify(plans, never()).addPrice(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong(), anyString(), anyString());
        }

        @Test
        void ownerBillingPageListsThePlansOnOfferFromData() throws Exception {
            var location = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null, null, false, false);
            var account = new BillingAccount("bistro", "alice", "bk1", Instant.now(), "LOCAL_TRIAL", null, null, 0, 0,
                    false, null, null, 0, 0);
            when(subscriptions.account("bistro", "alice")).thenReturn(account);
            when(subscriptions.configured()).thenReturn(true);
            when(locations.getLocationsByOwner("alice")).thenReturn(List.of(location));
            when(locations.getLocation("bistro")).thenReturn(Optional.of(location));
            when(plans.offers()).thenReturn(List.of(new SubscriptionPlanService.Offer(RESTAURANT, RESTAURANT_V1),
                    new SubscriptionPlanService.Offer(PLUS, PLUS_V1)));
            when(plans.plan("RESTAURANT")).thenReturn(Optional.of(RESTAURANT));
            mockMvc.perform(get("/owner/billing/bistro").session(ownerSession("alice")).locale(Locale.forLanguageTag("es")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("Restaurante · 49 € + IVA / mes, por local")))
                    .andExpect(content().string(containsString("79,90 € IVA incluido / mes")))
                    .andExpect(content().string(containsString("Activar Plus ↗")))
                    .andExpect(content().string(containsString("name=\"plan\" value=\"PLUS\"")))
                    .andExpect(content().string(containsString("<option value=\"PLUS\">Plus (79,90 € IVA incluido / mes)</option>")))
                    .andExpect(content().string(not(containsString("Activar Restaurante — "))));
            when(subscriptions.checkout("bistro", "alice", "PLUS")).thenReturn("https://checkout.stripe.com/plus");
            mockMvc.perform(post("/owner/billing/bistro/checkout").session(ownerSession("alice")).with(csrf()).param("plan", "PLUS"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("https://checkout.stripe.com/plus"));
        }
    }

    @Nested
    @WebMvcTest(controllers = PlatformPlansController.class)
    @ContextConfiguration(classes = {TestConfig.class, PlatformPlansController.class, BadRequestAdvice.class,
            SecurityConfig.class, TenantRoutingResolver.class, WebConfig.class, PlatformEnvironment.class, PlatformAdmins.class})
    @TestPropertySource(properties = {
            "fastbite.environment=sandbox",
            "fastbite.platform.admins=brasatech",
            "spring.messages.basename=i18n/messages"
    })
    class InSandbox {
        @Autowired private MockMvc mockMvc;
        @MockitoBean private SubscriptionPlanService plans;
        @MockitoBean private TenantLocationService locations;

        @BeforeEach
        void setUp() {
            es.brasatech.fastbite.config.RegisteredTenants.all(locations);
            when(locations.getLocationByCustomDomain(anyString())).thenReturn(Optional.empty());
        }

        @Test
        void theSandboxHasNoPlansPage() throws Exception {
            mockMvc.perform(get("/owner/platform/plans").session(ownerSession("brasatech")))
                    .andExpect(status().isNotFound());
            verify(plans, never()).adminPlans(anyString());
        }
    }

    @Test
    void amountsAreReadAsEurosWithAtMostTwoDecimals() {
        org.assertj.core.api.Assertions.assertThat(PlatformPlansController.cents("49")).isEqualTo(4900);
        org.assertj.core.api.Assertions.assertThat(PlatformPlansController.cents("49,9")).isEqualTo(4990);
        org.assertj.core.api.Assertions.assertThat(PlatformPlansController.cents(" 49.95 ")).isEqualTo(4995);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> PlatformPlansController.cents("4.999"))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> PlatformPlansController.cents("-1"))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThat(PlanPriceText.amount(4900, Locale.ENGLISH)).isEqualTo("49");
        org.assertj.core.api.Assertions.assertThat(PlanPriceText.amount(7990, Locale.forLanguageTag("pt"))).isEqualTo("79,90");
        org.assertj.core.api.Assertions.assertThat(PlanPriceText.amount(7990, Locale.ENGLISH)).isEqualTo("79.90");
    }
}
