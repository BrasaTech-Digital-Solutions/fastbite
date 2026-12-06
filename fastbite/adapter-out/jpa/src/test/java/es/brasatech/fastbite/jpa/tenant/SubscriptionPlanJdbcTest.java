package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.tenant.PlanEntitlementService;
import es.brasatech.fastbite.application.tenant.PlanPriceGateway;
import es.brasatech.fastbite.application.tenant.SubscriptionPlanPort;
import es.brasatech.fastbite.application.tenant.SubscriptionPlanService;
import es.brasatech.fastbite.application.tenant.TenantSignupService;
import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanFeature;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** V57 and the plans adapter on the platform schema (H2, as the module's other JDBC tests). */
@SpringBootTest(classes = es.brasatech.fastbite.jpa.TestConfig.class)
class SubscriptionPlanJdbcTest {
    @Autowired SubscriptionPlanPort port;
    @Autowired PlanEntitlementService entitlements;
    @Autowired AdminAuditPort audit;
    @Autowired TenantSignupService signup;
    @Autowired JdbcTemplate jdbc;

    private SubscriptionPlanService service(PlanPriceGateway stripe) {
        return new SubscriptionPlanService(port, stripe, new PlatformAdmins("planadmin"), audit, null);
    }

    private static PlanPriceGateway stripe() {
        return new PlanPriceGateway() {
            @Override public boolean configured() { return true; }
            @Override public Optional<StripeMode> mode() { return Optional.of(StripeMode.TEST); }
            @Override public StripeIds ensure(PlanDefinition plan, PlanPrice version) {
                return new StripeIds("fastbite_plan_" + plan.code().toLowerCase(), "price_" + version.lookupKey());
            }
        };
    }

    @Test void v57SeedsTodaysPlansFeaturesAndRestaurantPrice() {
        var catalog = port.load();
        assertThat(catalog.plans()).extracting(PlanDefinition::code).contains("FREE", "RESTAURANT");
        var restaurant = catalog.plans().stream().filter(p -> p.code().equals("RESTAURANT")).findFirst().orElseThrow();
        assertThat(restaurant.features()).isEqualTo(EnumSet.of(PlanFeature.ANALYTICS, PlanFeature.BULK_OPERATIONS,
                PlanFeature.REVIEW_COLLECTOR, PlanFeature.KDS_TIMERS));
        assertThat(restaurant.offerable()).isTrue();
        var v1 = catalog.prices().stream().filter(p -> p.planCode().equals("RESTAURANT") && p.version() == 1).findFirst().orElseThrow();
        assertThat(v1.id()).isEqualTo("6f1c2a57-0000-4000-8000-000000000001");
        assertThat(v1.unitAmountCents()).isEqualTo(4900);
        assertThat(v1.currency()).isEqualTo("eur");
        assertThat(v1.interval()).isEqualTo("month");
        assertThat(v1.taxBehavior()).isEqualTo("exclusive");
        assertThat(v1.lookupKey()).isEqualTo("fastbite_restaurant_v1");
        // Entitlements read from the data are today's
        assertThat(entitlements.getEnabledFeatures("RESTAURANT")).isEqualTo(Set.of(PlanFeature.REVIEW_COLLECTOR,
                PlanFeature.KDS_TIMERS, PlanFeature.BULK_OPERATIONS, PlanFeature.ANALYTICS));
        assertThat(entitlements.isFeatureEnabled("RESTAURANT", PlanFeature.AI_IMPORTER)).isFalse();
        assertThat(entitlements.getEnabledFeatures("FREE")).isEmpty();
        assertThat(entitlements.getEnabledFeatures("Free Demo")).isEmpty();
    }

    @Test void adminPlanChangesArePersistedAndAudited() {
        var service = service(stripe());
        service.createPlan("planadmin", new SubscriptionPlanService.NewPlan("JDBCPLUS", "Plus JDBC", "Plus JDBC", "Plus JDBC",
                14, 50, EnumSet.of(PlanFeature.AI_IMPORTER)));
        var v1 = service.addPrice("planadmin", "JDBCPLUS", 7900, "month", "inclusive").price();
        var v2 = service.addPrice("planadmin", "JDBCPLUS", 99000, "year", "exclusive").price();
        assertThat(v1.version()).isEqualTo(1);
        assertThat(v2.version()).isEqualTo(2);
        assertThat(v2.stripePriceId(StripeMode.TEST)).isEqualTo("price_fastbite_jdbcplus_v2");
        assertThat(v2.stripePriceId(StripeMode.LIVE)).isNull();
        service.setPriceActive("planadmin", v2.id(), false);
        service.setPlanFlags("planadmin", "JDBCPLUS", true, true);
        service.setFeatures("planadmin", "JDBCPLUS", EnumSet.of(PlanFeature.KDS_TIMERS, PlanFeature.ANALYTICS));
        var stored = service.adminPlan("planadmin", "JDBCPLUS").orElseThrow();
        assertThat(stored.plan().hidden()).isTrue();
        assertThat(stored.plan().trialDays()).isEqualTo(14);
        assertThat(stored.plan().features()).containsExactlyInAnyOrder(PlanFeature.KDS_TIMERS, PlanFeature.ANALYTICS);
        assertThat(stored.prices()).extracting(r -> r.price().version()).containsExactly(2, 1);
        assertThat(stored.prices().getFirst().price().active()).isFalse();
        assertThat(stored.prices().get(1).current()).isTrue();
        assertThat(jdbc.queryForList("SELECT action_type FROM public.admin_audit_log WHERE admin_username='planadmin'", String.class))
                .contains("PLAN_CREATE", "PLAN_PRICE_ADD", "PLAN_PRICE_DEACTIVATE", "PLAN_FLAGS", "PLAN_FEATURES");
    }

    @Test void storesStripeIdsPerModeIndependentlyAndFindsByEitherModesPriceId() {
        var service = service(stripe());
        service.createPlan("planadmin", new SubscriptionPlanService.NewPlan("JDBCWIN", "Win", null, null, 0, 60, Set.of()));
        var noStripe = service(null);
        var price = noStripe.addPrice("planadmin", "JDBCWIN", 1000, "month", "exclusive").price();

        // Store TEST ids: first wins for TEST; LIVE stays empty
        var withTest = port.storeStripe(price.id(), StripeMode.TEST, "prod_test_a", "price_test_first");
        assertThat(withTest.stripeTestProductId()).isEqualTo("prod_test_a");
        assertThat(withTest.stripeTestPriceId()).isEqualTo("price_test_first");
        assertThat(withTest.stripeLivePriceId()).isNull();
        assertThat(port.storeStripe(price.id(), StripeMode.TEST, "prod_test_b", "price_test_second").stripeTestPriceId())
                .isEqualTo("price_test_first");

        // Store LIVE ids: TEST ids are untouched; first wins for LIVE
        var withBoth = port.storeStripe(price.id(), StripeMode.LIVE, "prod_live_a", "price_live_first");
        assertThat(withBoth.stripeTestProductId()).isEqualTo("prod_test_a");
        assertThat(withBoth.stripeTestPriceId()).isEqualTo("price_test_first");
        assertThat(withBoth.stripeLiveProductId()).isEqualTo("prod_live_a");
        assertThat(withBoth.stripeLivePriceId()).isEqualTo("price_live_first");
        assertThat(port.storeStripe(price.id(), StripeMode.LIVE, "prod_live_b", "price_live_second").stripeLivePriceId())
                .isEqualTo("price_live_first");

        // findByStripePriceId matches BOTH test and live price ids
        assertThat(port.findByStripePriceId("price_test_first")).map(PlanPrice::id).contains(price.id());
        assertThat(port.findByStripePriceId("price_live_first")).map(PlanPrice::id).contains(price.id());
        assertThat(port.findByStripePriceId("price_unknown")).isEmpty();
        assertThat(port.findByStripePriceId("  ")).isEmpty();
    }

    @Test void twoInstancesAddingAVersionAtOnceGetTwoNumbers() throws Exception {
        service(stripe()).createPlan("planadmin", new SubscriptionPlanService.NewPlan("JDBCRACE", "Race", null, null, 0, 70, Set.of()));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> port.insertPrice("JDBCRACE", "eur", 1000, "month", "exclusive", "planadmin", Instant.now()));
            var b = pool.submit(() -> port.insertPrice("JDBCRACE", "eur", 2000, "month", "exclusive", "planadmin", Instant.now()));
            assertThat(Set.of(a.get(10, TimeUnit.SECONDS).version(), b.get(10, TimeUnit.SECONDS).version())).isEqualTo(Set.of(1, 2));
        }
    }

    @Test void aSubscriptionLinksItsVersionAndTheLocationsPlanAndIsCounted() {
        signup.registerTenant("planlink", "planlinkowner", "hash", "Owner");
        jdbc.update("UPDATE public.tenant_billing SET subscription_id='sub_planlink', status='active' WHERE tenant_id='planlink'");
        port.linkSubscription("planlink", "RESTAURANT", "6f1c2a57-0000-4000-8000-000000000001");
        assertThat(port.subscribedPriceId("planlink")).contains("6f1c2a57-0000-4000-8000-000000000001");
        assertThat(port.subscriberCounts().get("6f1c2a57-0000-4000-8000-000000000001")).isGreaterThanOrEqualTo(1);
        jdbc.update("UPDATE public.tenant_locations SET plan='FREE' WHERE tenant_id='planlink'");
        port.linkSubscription("planlink", "RESTAURANT", "6f1c2a57-0000-4000-8000-000000000001");
        assertThat(jdbc.queryForObject("SELECT plan FROM public.tenant_locations WHERE tenant_id='planlink'", String.class))
                .isEqualTo("RESTAURANT");
        jdbc.update("UPDATE public.tenant_billing SET status='canceled' WHERE tenant_id='planlink'");
        assertThat(port.subscriberCounts().getOrDefault("6f1c2a57-0000-4000-8000-000000000001", 0))
                .isEqualTo(jdbc.queryForObject("SELECT COUNT(*) FROM public.tenant_billing WHERE plan_price_id='6f1c2a57-0000-4000-8000-000000000001' "
                        + "AND subscription_id IS NOT NULL AND status NOT IN ('canceled','incomplete_expired')", Integer.class));
    }
}
