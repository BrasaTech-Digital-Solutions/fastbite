package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanFeature;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class SubscriptionPlanServiceTest {

    /** Stripe in memory: creates a price per (mode, lookup key) once, as the real gateway finds it again. */
    static class FakeStripe implements PlanPriceGateway {
        final List<String> created = new ArrayList<>();
        StripeMode mode = StripeMode.TEST;
        String legacy;
        boolean down;

        @Override public boolean configured() { return mode != null; }
        @Override public Optional<StripeMode> mode() { return Optional.ofNullable(mode); }
        @Override public String legacyRestaurantPriceId() { return legacy; }
        @Override public StripeIds ensure(PlanDefinition plan, PlanPrice version) {
            if (down) throw new IllegalStateException("Stripe could not create the price now (timeout)");
            if (legacy != null && plan.code().equals("RESTAURANT") && version.version() == 1) {
                return new StripeIds("prod_legacy_" + mode.keyPart(), legacy);
            }
            String entry = mode.keyPart() + ":" + version.lookupKey();
            if (!created.contains(entry)) created.add(entry);
            return new StripeIds("fastbite_plan_" + mode.keyPart() + "_" + plan.code().toLowerCase(),
                    "price_" + mode.keyPart() + "_" + version.lookupKey());
        }
    }

    InMemorySubscriptionPlanPort port = new InMemorySubscriptionPlanPort();
    FakeStripe stripe = new FakeStripe();
    AdminAuditPort audit = mock(AdminAuditPort.class);
    Instant now = Instant.parse("2026-12-06T10:00:00Z");
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    SubscriptionPlanService service = new SubscriptionPlanService(port, stripe, new PlatformAdmins("brasatech"), audit, clock);

    /** Today's entitlements, before plans were data: Restaurant has every feature but the AI importer. */
    private static Set<PlanFeature> before(String plan) {
        return "RESTAURANT".equals(plan) ? Set.of(PlanFeature.REVIEW_COLLECTOR, PlanFeature.KDS_TIMERS,
                PlanFeature.BULK_OPERATIONS, PlanFeature.ANALYTICS) : Set.of();
    }

    @Test void seededPlansGiveTodaysEntitlementsAndPrice() {
        var entitlements = new PlanEntitlementService(service);
        for (String plan : new String[]{"RESTAURANT", "FREE", "Free Demo", "Basic Plan", "UNKNOWN", "", null}) {
            assertThat(entitlements.getEnabledFeatures(plan)).as(String.valueOf(plan)).isEqualTo(before(plan));
            for (PlanFeature feature : PlanFeature.values()) {
                assertThat(entitlements.isFeatureEnabled(plan, feature)).isEqualTo(before(plan).contains(feature));
            }
        }
        var current = service.currentPrice("RESTAURANT").orElseThrow();
        assertThat(current.unitAmountCents()).isEqualTo(4900);
        assertThat(current.interval()).isEqualTo("month");
        assertThat(current.taxBehavior()).isEqualTo("exclusive");
        assertThat(current.lookupKey()).isEqualTo("fastbite_restaurant_v1");
        assertThat(service.offers()).extracting(o -> o.plan().code()).containsExactly("RESTAURANT");
        assertThat(service.selectable("FREE")).isTrue();
        assertThat(service.selectable("RESTAURANT")).isTrue();
        assertThat(service.selectable("Enterprise")).isFalse();
    }

    @Test void checkoutEnsuresTheStripePriceOnceAndThenReusesIt() {
        var first = service.checkoutPrice(null);
        assertThat(first.stripePriceId(StripeMode.TEST)).isEqualTo("price_test_fastbite_restaurant_v1");
        assertThat(first.stripePriceId(StripeMode.LIVE)).isNull();
        var second = service.checkoutPrice("RESTAURANT");
        assertThat(second.stripePriceId(StripeMode.TEST)).isEqualTo(first.stripePriceId(StripeMode.TEST));
        assertThat(stripe.created).containsExactly("test:fastbite_restaurant_v1");
        assertThat(port.prices.getFirst().stripePriceId(StripeMode.TEST)).isEqualTo("price_test_fastbite_restaurant_v1");
    }

    @Test void switchingFromTestToLiveCreatesLivePriceLeavesTestIdsUntouchedAndRecognisesBoth() {
        var inTest = service.checkoutPrice("RESTAURANT");
        assertThat(inTest.stripeTestProductId()).isEqualTo("fastbite_plan_test_restaurant");
        assertThat(inTest.stripeTestPriceId()).isEqualTo("price_test_fastbite_restaurant_v1");
        assertThat(inTest.hasLiveStripePrice()).isFalse();

        // Key switches from TEST to LIVE: checkout creates the live product/price without touching test ids
        stripe.mode = StripeMode.LIVE;
        var inLive = service.checkoutPrice("RESTAURANT");
        assertThat(inLive.stripeLiveProductId()).isEqualTo("fastbite_plan_live_restaurant");
        assertThat(inLive.stripeLivePriceId()).isEqualTo("price_live_fastbite_restaurant_v1");
        assertThat(inLive.stripeTestProductId()).isEqualTo("fastbite_plan_test_restaurant");
        assertThat(inLive.stripeTestPriceId()).isEqualTo("price_test_fastbite_restaurant_v1");
        assertThat(stripe.created).containsExactly("test:fastbite_restaurant_v1", "live:fastbite_restaurant_v1");

        // Second live checkout reuses the stored live price without calling Stripe again
        var inLiveAgain = service.checkoutPrice("RESTAURANT");
        assertThat(inLiveAgain.stripeLivePriceId()).isEqualTo("price_live_fastbite_restaurant_v1");
        assertThat(stripe.created).containsExactly("test:fastbite_restaurant_v1", "live:fastbite_restaurant_v1");

        // Webhooks recognise BOTH the test price id and the live price id (even after a newer version is added)
        service.addPrice("brasatech", "RESTAURANT", 5900, "month", "exclusive");
        assertThat(service.priceByStripeId("price_test_fastbite_restaurant_v1")).map(PlanPrice::id).contains(inTest.id());
        assertThat(service.priceByStripeId("price_live_fastbite_restaurant_v1")).map(PlanPrice::id).contains(inLive.id());
    }

    @Test void checkoutOfAPlanNotOnOfferIsRefused() {
        assertThatThrownBy(() -> service.checkoutPrice("PLUS")).hasMessage(SubscriptionPlanService.NOT_OFFERED);
        stripe.down = true;
        assertThatThrownBy(() -> service.checkoutPrice("RESTAURANT")).isInstanceOf(IllegalStateException.class);
        assertThat(port.prices.getFirst().hasStripePrice(StripeMode.TEST)).isFalse();
    }

    @Test void theConfiguredRestaurantPriceIsAdoptedAsV1SoItsSubscriptionsStayRecognised() {
        stripe.legacy = "price_legacy_env";
        var adopted = service.priceByStripeId("price_legacy_env").orElseThrow();
        assertThat(adopted.id()).isEqualTo(InMemorySubscriptionPlanPort.RESTAURANT_V1);
        assertThat(adopted.stripePriceId(StripeMode.TEST)).isEqualTo("price_legacy_env");
        assertThat(service.priceByStripeId("price_other")).isEmpty();
        assertThat(service.checkoutPrice(null).stripePriceId(StripeMode.TEST)).isEqualTo("price_legacy_env");
        assertThat(stripe.created).isEmpty();
    }

    @Test void plansAreCachedBrieflyAndReadAgainAfterTheTtl() {
        var moving = new java.util.concurrent.atomic.AtomicReference<>(now);
        Clock ticking = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return moving.get(); }
        };
        var cached = new SubscriptionPlanService(port, stripe, new PlatformAdmins("brasatech"), audit, ticking);
        cached.features("RESTAURANT");
        cached.features("FREE");
        assertThat(port.loads).isEqualTo(1);
        moving.set(now.plus(SubscriptionPlanService.CACHE_TTL).plusSeconds(1));
        cached.features("RESTAURANT");
        assertThat(port.loads).isEqualTo(2);
    }

    @Test void adminCreatesAPlanAddsVersionsDeactivatesAndHidesItAllAudited() {
        var plan = service.createPlan("brasatech", new SubscriptionPlanService.NewPlan("plus-test", "TEST Plus", "", null,
                30, 20, EnumSet.of(PlanFeature.ANALYTICS, PlanFeature.AI_IMPORTER)));
        assertThat(plan.code()).isEqualTo("PLUS-TEST");
        assertThat(plan.nameEn()).isEqualTo("TEST Plus");
        assertThat(plan.kind()).isEqualTo(PlanDefinition.KIND_BASE);
        assertThat(plan.billingScope()).isEqualTo(PlanDefinition.SCOPE_LOCATION);
        // No price yet: not offered
        assertThat(service.offer("PLUS-TEST")).isEmpty();
        var v1 = service.addPrice("brasatech", "PLUS-TEST", 7900, "month", "inclusive");
        assertThat(v1.stripeError()).isNull();
        assertThat(v1.price().version()).isEqualTo(1);
        assertThat(v1.price().stripePriceId(StripeMode.TEST)).isEqualTo("price_test_fastbite_plus-test_v1");
        var v2 = service.addPrice("brasatech", "PLUS-TEST", 8900, "month", "exclusive");
        assertThat(service.currentPrice("PLUS-TEST").orElseThrow().version()).isEqualTo(2);
        service.setPriceActive("brasatech", v2.price().id(), false);
        assertThat(service.currentPrice("PLUS-TEST").orElseThrow().version()).isEqualTo(1);
        // An old version's price is still recognised for its subscribers
        assertThat(service.priceByStripeId(v2.price().stripePriceId(StripeMode.TEST))).isPresent();
        assertThat(service.offers()).extracting(o -> o.plan().code()).containsExactly("RESTAURANT", "PLUS-TEST");
        service.setPlanFlags("brasatech", "PLUS-TEST", true, true);
        assertThat(service.offers()).extracting(o -> o.plan().code()).containsExactly("RESTAURANT");
        assertThat(service.selectable("PLUS-TEST")).isFalse();
        service.setFeatures("brasatech", "PLUS-TEST", EnumSet.of(PlanFeature.KDS_TIMERS));
        assertThat(new PlanEntitlementService(service).getEnabledFeatures("PLUS-TEST")).containsExactly(PlanFeature.KDS_TIMERS);
        verify(audit).record(eq("brasatech"), eq("PLAN_CREATE"), isNull(), isNull(), isNull(), anyString(), anyString(), eq(now));
        verify(audit, times(2)).record(eq("brasatech"), eq("PLAN_PRICE_ADD"), isNull(), isNull(), isNull(), anyString(), anyString(), eq(now));
        verify(audit).record(eq("brasatech"), eq("PLAN_PRICE_DEACTIVATE"), isNull(), isNull(), anyString(), anyString(), anyString(), eq(now));
        verify(audit).record(eq("brasatech"), eq("PLAN_FLAGS"), isNull(), isNull(), anyString(), anyString(), anyString(), eq(now));
        verify(audit).record(eq("brasatech"), eq("PLAN_FEATURES"), isNull(), isNull(), anyString(), anyString(), anyString(), eq(now));
    }

    @Test void aVersionWhoseStripePriceFailsIsKeptAndCreatedLater() {
        service.createPlan("brasatech", new SubscriptionPlanService.NewPlan("PLUS", "Plus", null, null, 30, 20, Set.of()));
        stripe.down = true;
        var result = service.addPrice("brasatech", "PLUS", 7900, "month", "exclusive");
        assertThat(result.stripeError()).isNotNull();
        assertThat(result.price().hasStripePrice(StripeMode.TEST)).isFalse();
        stripe.down = false;
        // Lazily at the first checkout
        assertThat(service.checkoutPrice("PLUS").stripePriceId(StripeMode.TEST)).isEqualTo("price_test_fastbite_plus_v1");
    }

    @Test void onlyPlatformAdminsManagePlansAndInputIsChecked() {
        assertThatThrownBy(() -> service.adminPlans("owner")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createPlan("owner", new SubscriptionPlanService.NewPlan("X1", "X", null, null, 0, 0, Set.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.addPrice("owner", "RESTAURANT", 5900, "month", "exclusive"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createPlan("brasatech", new SubscriptionPlanService.NewPlan("restaurant", "Dup", null, null, 0, 0, Set.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createPlan("brasatech", new SubscriptionPlanService.NewPlan("bad code!", "X", null, null, 0, 0, Set.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.addPrice("brasatech", "FREE", 100, "month", "exclusive")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.addPrice("brasatech", "RESTAURANT", 0, "month", "exclusive")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.addPrice("brasatech", "RESTAURANT", 4900, "week", "exclusive")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.addPrice("brasatech", "RESTAURANT", 4900, "month", "gross")).isInstanceOf(IllegalArgumentException.class);
        verify(audit, never()).record(anyString(), anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test void adminViewCountsLiveSubscriptionsPerVersion() {
        port.linkSubscription("cafe", "RESTAURANT", InMemorySubscriptionPlanPort.RESTAURANT_V1);
        port.linkSubscription("bar", "RESTAURANT", InMemorySubscriptionPlanPort.RESTAURANT_V1);
        var restaurant = service.adminPlan("brasatech", "RESTAURANT").orElseThrow();
        assertThat(restaurant.prices()).hasSize(1);
        assertThat(restaurant.prices().getFirst().subscribers()).isEqualTo(2);
        assertThat(restaurant.prices().getFirst().current()).isTrue();
        assertThat(restaurant.subscribers()).isEqualTo(2);
        assertThat(service.subscribedPrice("cafe").orElseThrow().version()).isEqualTo(1);
    }
}
