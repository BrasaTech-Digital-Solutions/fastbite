package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanFeature;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** The plans port in memory, seeded as V57 seeds the platform schema. */
class InMemorySubscriptionPlanPort implements SubscriptionPlanPort {
    static final String RESTAURANT_V1 = "6f1c2a57-0000-4000-8000-000000000001";
    final List<PlanDefinition> plans = new ArrayList<>();
    final List<PlanPrice> prices = new ArrayList<>();
    final Map<String, String> linkedPrice = new HashMap<>();
    final Map<String, String> locationPlan = new HashMap<>();
    int loads;

    InMemorySubscriptionPlanPort() {
        Instant seeded = Instant.parse("2026-12-06T00:00:00Z");
        plans.add(new PlanDefinition("FREE", "Gratis", "Free", "Gratuito", "BASE", "LOCATION", true, false, 0, 0,
                Set.of(), seeded, "V57"));
        plans.add(new PlanDefinition("RESTAURANT", "Restaurante", "Restaurant", "Restaurante", "BASE", "LOCATION", true,
                false, 10, 30, EnumSet.of(PlanFeature.ANALYTICS, PlanFeature.BULK_OPERATIONS, PlanFeature.REVIEW_COLLECTOR,
                PlanFeature.KDS_TIMERS), seeded, "V57"));
        prices.add(new PlanPrice(RESTAURANT_V1, "RESTAURANT", 1, "eur", 4900, "month", "exclusive",
                null, null, null, null, "fastbite_restaurant_v1", true, seeded, "V57"));
    }

    @Override public synchronized Catalog load() { loads++; return new Catalog(plans, prices); }

    @Override public synchronized void insertPlan(PlanDefinition plan) {
        if (plans.stream().anyMatch(p -> p.code().equals(plan.code()))) throw new IllegalArgumentException("exists");
        plans.add(plan);
    }

    @Override public synchronized void updatePlanFlags(String code, boolean active, boolean hidden) {
        replacePlan(code, plan(code).withFlags(active, hidden));
    }

    @Override public synchronized void replaceFeatures(String code, Set<PlanFeature> features) {
        replacePlan(code, plan(code).withFeatures(features));
    }

    @Override public synchronized PlanPrice insertPrice(String planCode, String currency, long unitAmountCents,
            String interval, String taxBehavior, String createdBy, Instant now) {
        plan(planCode);
        int version = prices.stream().filter(p -> p.planCode().equals(planCode)).mapToInt(PlanPrice::version).max().orElse(0) + 1;
        PlanPrice price = new PlanPrice(UUID.randomUUID().toString(), planCode, version, currency, unitAmountCents, interval,
                taxBehavior, null, null, null, null, PlanPrice.lookupKey(planCode, version), true, now, createdBy);
        prices.add(price);
        return price;
    }

    @Override public synchronized void setPriceActive(String priceId, boolean active) {
        PlanPrice price = price(priceId);
        prices.set(prices.indexOf(price), price.withActive(active));
    }

    @Override public synchronized PlanPrice storeStripe(String priceId, StripeMode mode, String stripeProductId, String stripePriceId) {
        PlanPrice price = price(priceId);
        if (price.hasStripePrice(mode)) return price;
        PlanPrice stored = price.withStripe(mode, stripeProductId, stripePriceId);
        prices.set(prices.indexOf(price), stored);
        return stored;
    }

    @Override public synchronized Optional<PlanPrice> findByStripePriceId(String stripePriceId) {
        return prices.stream().filter(p -> p.matchesStripePriceId(stripePriceId)).findFirst();
    }

    @Override public synchronized Map<String, Integer> subscriberCounts() {
        Map<String, Integer> counts = new HashMap<>();
        linkedPrice.values().forEach(id -> counts.merge(id, 1, Integer::sum));
        return counts;
    }

    @Override public synchronized void linkSubscription(String tenantId, String planCode, String planPriceId) {
        linkedPrice.put(tenantId, planPriceId);
        locationPlan.put(tenantId, planCode);
    }

    @Override public synchronized Optional<String> subscribedPriceId(String tenantId) {
        return Optional.ofNullable(linkedPrice.get(tenantId));
    }

    private PlanDefinition plan(String code) {
        return plans.stream().filter(p -> p.code().equals(code)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown plan."));
    }

    private PlanPrice price(String id) {
        return prices.stream().filter(p -> p.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown price."));
    }

    private void replacePlan(String code, PlanDefinition plan) {
        plans.set(plans.indexOf(plan(code)), plan);
    }
}
