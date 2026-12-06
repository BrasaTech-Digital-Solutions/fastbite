package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.PlanFeature;
import org.springframework.stereotype.Service;
import java.util.Set;

/**
 * Which features a location's plan has. Which plan has which feature is data (the admin console's
 * "Planes", {@code public.subscription_plan_features}); the features themselves come with the code
 * ({@link PlanFeature}). Trial and billing status are evaluated separately.
 */
@Service
public class PlanEntitlementService {
    private final SubscriptionPlanService plans;

    public PlanEntitlementService(SubscriptionPlanService plans) {
        this.plans = java.util.Objects.requireNonNull(plans, "plans");
    }

    public boolean isFeatureEnabled(String plan, PlanFeature feature) { return getEnabledFeatures(plan).contains(feature); }

    public Set<PlanFeature> getEnabledFeatures(String plan) {
        return plan == null || plan.isBlank() ? Set.of() : plans.features(plan);
    }
}
