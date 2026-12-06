package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A subscription plan as data ({@code public.subscription_plans}): what platform admins create in the
 * admin console without a code change. Its {@code code} is stable and is what a location's plan names
 * ({@code tenant_locations.plan}); its prices are versioned apart ({@link PlanPrice}).
 *
 * @param kind         {@link #KIND_BASE} (the location's plan); {@link #KIND_ADDON} is reserved for later
 * @param billingScope {@link #SCOPE_LOCATION} (one subscription per location); {@link #SCOPE_NIF} is
 *                     reserved for add-ons billed once per NIF
 * @param hidden       kept for its subscribers but not offered to owners
 * @param trialDays    the plan's trial length, stored for later: the location trial still governs
 */
public record PlanDefinition(String code, String nameEs, String nameEn, String namePt, String kind,
        String billingScope, boolean active, boolean hidden, int sortOrder, int trialDays,
        Set<PlanFeature> features, Instant createdAt, String createdBy) {

    public static final String KIND_BASE = "BASE";
    public static final String KIND_ADDON = "ADDON";
    public static final String SCOPE_LOCATION = "LOCATION";
    public static final String SCOPE_NIF = "NIF";
    /** The free plan: no Stripe price, the 2.5 % fee on online orders instead. */
    public static final String FREE = SubscriptionPlan.FREE.name();
    public static final String RESTAURANT = SubscriptionPlan.RESTAURANT.name();
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_-]{1,31}");

    public PlanDefinition {
        features = features == null || features.isEmpty() ? Set.of()
                : Collections.unmodifiableSet(EnumSet.copyOf(features));
    }

    public static boolean validCode(String code) {
        return code != null && CODE.matcher(code).matches();
    }

    /** The plan's name in a language (es, en, pt); Spanish when the language has none. */
    public String name(String language) {
        String lang = language == null ? "es" : language.toLowerCase(Locale.ROOT);
        String name = switch (lang) {
            case "en" -> nameEn;
            case "pt" -> namePt;
            default -> nameEs;
        };
        return name == null || name.isBlank() ? nameEs : name;
    }

    public boolean free() {
        return FREE.equals(code);
    }

    /** Whether owners may choose it for a location now. */
    public boolean offerable() {
        return active && !hidden && KIND_BASE.equals(kind) && SCOPE_LOCATION.equals(billingScope);
    }

    public PlanDefinition withFlags(boolean newActive, boolean newHidden) {
        return new PlanDefinition(code, nameEs, nameEn, namePt, kind, billingScope, newActive, newHidden, sortOrder,
                trialDays, features, createdAt, createdBy);
    }

    public PlanDefinition withFeatures(Set<PlanFeature> newFeatures) {
        return new PlanDefinition(code, nameEs, nameEn, namePt, kind, billingScope, active, hidden, sortOrder,
                trialDays, newFeatures, createdAt, createdBy);
    }
}
