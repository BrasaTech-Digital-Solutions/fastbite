package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanFeature;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The subscription plans as data: what owners are offered, which features a plan has, which Stripe
 * price a checkout uses, and the admin console's "Planes". Plans and prices are read through a short
 * cache (three instances, a pool of two connections): an admin's change is seen at once on the
 * instance that made it and within {@link #CACHE_TTL} on the others.
 *
 * <p>The Stripe price of a version is created by FastBite: when an admin adds the version, or at the
 * first checkout if that failed; never at start-up.
 */
@Service
public class SubscriptionPlanService {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionPlanService.class);
    static final Duration CACHE_TTL = Duration.ofSeconds(30);
    public static final String NOT_OFFERED = "This plan is not available.";
    public static final String UNAVAILABLE = "Billing is temporarily unavailable. Please try again shortly.";

    public record Offer(PlanDefinition plan, PlanPrice price) { }

    public record PriceRow(PlanPrice price, boolean current, int subscribers) { }

    public record AdminPlan(PlanDefinition plan, List<PriceRow> prices) {
        public int subscribers() {
            return prices.stream().mapToInt(PriceRow::subscribers).sum();
        }
    }

    public record NewPlan(String code, String nameEs, String nameEn, String namePt, int trialDays, int sortOrder,
            Set<PlanFeature> features) { }

    /** @param stripeError why the Stripe price is not there yet (it is created at the first checkout), or null */
    public record PriceResult(PlanPrice price, String stripeError) { }

    private record Cached(SubscriptionPlanPort.Catalog catalog, Instant loadedAt) { }

    private final SubscriptionPlanPort port;
    private final PlanPriceGateway gateway;
    private final PlatformAdmins admins;
    private final AdminAuditPort audit;
    private final Clock clock;
    private volatile Cached cached;

    @Autowired
    public SubscriptionPlanService(SubscriptionPlanPort port, @Autowired(required = false) PlanPriceGateway gateway,
            PlatformAdmins admins, @Autowired(required = false) AdminAuditPort audit,
            @Autowired(required = false) Clock clock) {
        this.port = Objects.requireNonNull(port, "port");
        this.gateway = gateway;
        this.admins = Objects.requireNonNull(admins, "admins");
        this.audit = audit;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    // ----- reading (cached) -----

    SubscriptionPlanPort.Catalog catalog() {
        Cached current = cached;
        Instant now = clock.instant();
        if (current != null && now.isBefore(current.loadedAt().plus(CACHE_TTL))) {
            return current.catalog();
        }
        try {
            SubscriptionPlanPort.Catalog fresh = port.load();
            cached = new Cached(fresh, now);
            return fresh;
        } catch (RuntimeException e) {
            if (current != null) {
                log.warn("Subscription plans could not be read again; the previous ones are kept for now");
                return current.catalog();
            }
            throw e;
        }
    }

    /** Reads the plans now (before taking a row lock, so a lookup inside it needs no other connection). */
    public void warm() {
        catalog();
    }

    public void invalidate() {
        cached = null;
    }

    public List<PlanDefinition> plans() {
        return catalog().plans().stream()
                .sorted(Comparator.comparingInt(PlanDefinition::sortOrder).thenComparing(PlanDefinition::code))
                .toList();
    }

    public Optional<PlanDefinition> plan(String code) {
        if (code == null) return Optional.empty();
        return catalog().plans().stream().filter(p -> p.code().equals(code)).findFirst();
    }

    /** The features of a location's plan; none for an unknown plan. */
    public Set<PlanFeature> features(String code) {
        return plan(code).map(PlanDefinition::features).orElse(Set.of());
    }

    /** Every version of a plan, the newest first. */
    public List<PlanPrice> prices(String code) {
        return catalog().prices().stream().filter(p -> p.planCode().equals(code))
                .sorted(Comparator.comparingInt(PlanPrice::version).reversed()).toList();
    }

    /** The version new subscriptions get: the plan's highest active version. */
    public Optional<PlanPrice> currentPrice(String code) {
        return prices(code).stream().filter(PlanPrice::active).findFirst();
    }

    /** The paid plans owners may subscribe to now, with their current price, in the admins' order. */
    public List<Offer> offers() {
        return plans().stream().filter(p -> !p.free() && p.offerable())
                .flatMap(p -> currentPrice(p.code()).map(price -> new Offer(p, price)).stream())
                .toList();
    }

    public Optional<Offer> offer(String code) {
        return offers().stream().filter(o -> o.plan().code().equals(code)).findFirst();
    }

    /** The plan a checkout without a choice is for: Restaurant while it is offered, else the first one. */
    public Optional<Offer> defaultOffer() {
        List<Offer> all = offers();
        return all.stream().filter(o -> PlanDefinition.RESTAURANT.equals(o.plan().code())).findFirst()
                .or(() -> all.stream().findFirst());
    }

    /** Whether an owner may switch a location to this plan (Free, or a paid plan on offer). */
    public boolean selectable(String code) {
        if (PlanDefinition.FREE.equalsIgnoreCase(code == null ? "" : code)) {
            return plan(PlanDefinition.FREE).map(PlanDefinition::offerable).orElse(true);
        }
        return offer(code).isPresent();
    }

    /**
     * The version a checkout for a plan uses, with its Stripe price (created now if it is still missing).
     *
     * @param code the plan chosen, or null for {@link #defaultOffer()}
     */
    public PlanPrice checkoutPrice(String code) {
        Offer offer = (code == null || code.isBlank() ? defaultOffer() : offer(code))
                .orElseThrow(() -> new IllegalArgumentException(NOT_OFFERED));
        return ensureStripe(offer.plan(), offer.price());
    }

    /** The Stripe mode of the configured gateway, or empty when Stripe is not configured. */
    public Optional<StripeMode> stripeMode() {
        return gateway == null ? Optional.empty() : gateway.mode();
    }

    /**
     * The version a Stripe price was created for, old versions and both test and live modes included.
     * The price configured before plans were data ({@code STRIPE_RESTAURANT_PRICE_ID}) is adopted as
     * Restaurant v1 in the current mode the first time it is seen, so the subscriptions sold with it
     * stay recognised.
     */
    public Optional<PlanPrice> priceByStripeId(String stripePriceId) {
        if (stripePriceId == null || stripePriceId.isBlank()) return Optional.empty();
        Optional<PlanPrice> known = findByStripeId(stripePriceId);
        if (known.isPresent()) return known;
        // Another instance may have stored it since this one read the plans
        invalidate();
        known = findByStripeId(stripePriceId);
        if (known.isPresent() || gateway == null || !gateway.configured()
                || !stripePriceId.equals(gateway.legacyRestaurantPriceId())) {
            return known;
        }
        StripeMode mode = gateway.mode().orElse(null);
        if (mode == null) return Optional.empty();
        Optional<PlanPrice> v1 = prices(PlanDefinition.RESTAURANT).stream().filter(p -> p.version() == 1).findFirst();
        Optional<PlanDefinition> restaurant = plan(PlanDefinition.RESTAURANT);
        if (v1.isEmpty() || restaurant.isEmpty() || v1.get().hasStripePrice(mode)) return Optional.empty();
        try {
            PlanPrice adopted = ensureStripe(restaurant.get(), v1.get());
            return stripePriceId.equals(adopted.stripePriceId(mode)) ? Optional.of(adopted) : Optional.empty();
        } catch (RuntimeException e) {
            log.warn("The configured Restaurant price could not be adopted as Restaurant v1: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<PlanPrice> findByStripeId(String stripePriceId) {
        return catalog().prices().stream().filter(p -> p.matchesStripePriceId(stripePriceId)).findFirst();
    }

    private PlanPrice ensureStripe(PlanDefinition plan, PlanPrice price) {
        if (gateway == null || !gateway.configured()) throw new IllegalStateException(UNAVAILABLE);
        StripeMode mode = gateway.mode().orElseThrow(() -> new IllegalStateException(UNAVAILABLE));
        if (price.hasStripePrice(mode)) return price;
        // Stripe first, with no connection held; then the ids are kept for this mode (the first stored wins)
        PlanPriceGateway.StripeIds ids = gateway.ensure(plan, price);
        PlanPrice stored = port.storeStripe(price.id(), mode, ids.productId(), ids.priceId());
        invalidate();
        log.info("Plan {} v{} uses Stripe {} price {}", plan.code(), price.version(), mode.keyPart(),
                stored.stripePriceId(mode));
        return stored;
    }

    /** A location's subscription is to this version: its plan (and features) follow it. */
    public void linkSubscription(String tenantId, String planCode, String planPriceId) {
        if (tenantId == null || planCode == null || planPriceId == null) return;
        port.linkSubscription(tenantId, planCode, planPriceId);
    }

    /** The version a location's subscription was sold with (it may be an old one). */
    public Optional<PlanPrice> subscribedPrice(String tenantId) {
        if (tenantId == null) return Optional.empty();
        return port.subscribedPriceId(tenantId)
                .flatMap(id -> catalog().prices().stream().filter(p -> p.id().equals(id)).findFirst());
    }

    // ----- the admin console -----

    /** Every plan with every version and its live subscriptions, read now (not cached). */
    public List<AdminPlan> adminPlans(String admin) {
        requireAdmin(admin);
        invalidate();
        SubscriptionPlanPort.Catalog fresh = catalog();
        Map<String, Integer> counts = port.subscriberCounts();
        return plans().stream().map(plan -> {
            Optional<PlanPrice> current = currentPrice(plan.code());
            List<PriceRow> rows = fresh.prices().stream().filter(p -> p.planCode().equals(plan.code()))
                    .sorted(Comparator.comparingInt(PlanPrice::version).reversed())
                    .map(p -> new PriceRow(p, current.map(c -> c.id().equals(p.id())).orElse(false),
                            counts.getOrDefault(p.id(), 0)))
                    .toList();
            return new AdminPlan(plan, rows);
        }).toList();
    }

    public Optional<AdminPlan> adminPlan(String admin, String code) {
        return adminPlans(admin).stream().filter(p -> p.plan().code().equals(code)).findFirst();
    }

    public PlanDefinition createPlan(String admin, NewPlan input) {
        requireAdmin(admin);
        String code = input.code() == null ? "" : input.code().strip().toUpperCase(Locale.ROOT);
        if (!PlanDefinition.validCode(code)) throw new IllegalArgumentException("Invalid plan code.");
        String es = name(input.nameEs());
        String en = optionalName(input.nameEn(), es);
        String pt = optionalName(input.namePt(), es);
        if (input.trialDays() < 0 || input.trialDays() > 365) throw new IllegalArgumentException("Invalid trial days.");
        if (input.sortOrder() < 0 || input.sortOrder() > 1000) throw new IllegalArgumentException("Invalid order.");
        if (plan(code).isPresent()) throw new IllegalArgumentException("A plan with this code exists.");
        Set<PlanFeature> features = input.features() == null || input.features().isEmpty()
                ? Set.of() : EnumSet.copyOf(input.features());
        Instant now = clock.instant();
        PlanDefinition plan = new PlanDefinition(code, es, en, pt, PlanDefinition.KIND_BASE,
                PlanDefinition.SCOPE_LOCATION, true, false, input.sortOrder(), input.trialDays(), features, now,
                admin.strip());
        port.insertPlan(plan);
        invalidate();
        record(admin, "PLAN_CREATE", null, code + " (" + es + ") features=" + featureList(features), now);
        return plan;
    }

    /**
     * Adds a price version: for new subscriptions only (existing ones keep theirs). Its Stripe price is
     * created now; when Stripe cannot be reached the version is kept and its price is created at the
     * first checkout (or with "Create in Stripe").
     */
    public PriceResult addPrice(String admin, String code, long unitAmountCents, String interval, String taxBehavior) {
        requireAdmin(admin);
        PlanDefinition plan = plan(code).orElseThrow(() -> new IllegalArgumentException("Unknown plan."));
        if (plan.free()) throw new IllegalArgumentException("The Free plan has no price.");
        if (unitAmountCents <= 0 || unitAmountCents > PlanPrice.MAX_UNIT_AMOUNT_CENTS) {
            throw new IllegalArgumentException("Invalid amount.");
        }
        if (!PlanPrice.INTERVALS.contains(interval)) throw new IllegalArgumentException("Invalid interval.");
        if (!PlanPrice.TAX_BEHAVIORS.contains(taxBehavior)) throw new IllegalArgumentException("Invalid tax behaviour.");
        Instant now = clock.instant();
        PlanPrice price = port.insertPrice(plan.code(), PlanPrice.EUR, unitAmountCents, interval, taxBehavior,
                admin.strip(), now);
        invalidate();
        record(admin, "PLAN_PRICE_ADD", null, describe(price), now);
        if (gateway == null || !gateway.configured()) {
            return new PriceResult(price, "Stripe is not configured");
        }
        try {
            return new PriceResult(ensureStripe(plan, price), null);
        } catch (RuntimeException e) {
            log.warn("Stripe price of {} v{} not created yet: {}", plan.code(), price.version(), e.getMessage());
            return new PriceResult(price, e.getMessage());
        }
    }

    /** "Create in Stripe" for a version whose price could not be created when it was added. */
    public PlanPrice ensureStripe(String admin, String priceId) {
        requireAdmin(admin);
        invalidate();
        PlanPrice price = catalog().prices().stream().filter(p -> p.id().equals(priceId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown price."));
        PlanDefinition plan = plan(price.planCode()).orElseThrow(() -> new IllegalArgumentException("Unknown plan."));
        StripeMode mode = gateway == null ? null : gateway.mode().orElse(null);
        boolean had = mode != null && price.hasStripePrice(mode);
        PlanPrice stored = ensureStripe(plan, price);
        if (!had && mode != null) {
            record(admin, "PLAN_PRICE_STRIPE", null,
                    describe(stored) + " " + mode.keyPart() + ":" + stored.stripePriceId(mode), clock.instant());
        }
        return stored;
    }

    public void setPriceActive(String admin, String priceId, boolean active) {
        requireAdmin(admin);
        invalidate();
        PlanPrice price = catalog().prices().stream().filter(p -> p.id().equals(priceId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown price."));
        if (price.active() == active) return;
        port.setPriceActive(priceId, active);
        invalidate();
        record(admin, active ? "PLAN_PRICE_ACTIVATE" : "PLAN_PRICE_DEACTIVATE", describe(price),
                describe(price.withActive(active)), clock.instant());
    }

    public void setPlanFlags(String admin, String code, boolean active, boolean hidden) {
        requireAdmin(admin);
        invalidate();
        PlanDefinition plan = plan(code).orElseThrow(() -> new IllegalArgumentException("Unknown plan."));
        if (plan.active() == active && plan.hidden() == hidden) return;
        port.updatePlanFlags(code, active, hidden);
        invalidate();
        record(admin, "PLAN_FLAGS", code + " active=" + plan.active() + " hidden=" + plan.hidden(),
                code + " active=" + active + " hidden=" + hidden, clock.instant());
    }

    public void setFeatures(String admin, String code, Set<PlanFeature> features) {
        requireAdmin(admin);
        invalidate();
        PlanDefinition plan = plan(code).orElseThrow(() -> new IllegalArgumentException("Unknown plan."));
        Set<PlanFeature> next = features == null || features.isEmpty() ? Set.of() : EnumSet.copyOf(features);
        if (plan.features().equals(next)) return;
        port.replaceFeatures(code, next);
        invalidate();
        record(admin, "PLAN_FEATURES", code + " " + featureList(plan.features()), code + " " + featureList(next),
                clock.instant());
    }

    private void requireAdmin(String admin) {
        if (!admins.isAdmin(admin)) throw new IllegalArgumentException("Only a platform administrator may manage plans.");
    }

    private void record(String admin, String action, String before, String after, Instant now) {
        if (audit != null) audit.record(admin.strip(), action, null, null, before, after, "Subscription plans", now);
    }

    private static String describe(PlanPrice p) {
        return p.planCode() + " v" + p.version() + " " + p.unitAmountCents() + " " + p.currency() + "/" + p.interval()
                + " " + p.taxBehavior() + (p.active() ? "" : " (inactive)");
    }

    private static String featureList(Set<PlanFeature> features) {
        return features.isEmpty() ? "-" : features.stream().map(Enum::name).sorted().collect(Collectors.joining(","));
    }

    private static String name(String value) {
        String clean = value == null ? "" : value.strip();
        if (clean.isEmpty() || clean.length() > 80) throw new IllegalArgumentException("Invalid plan name.");
        return clean;
    }

    private static String optionalName(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : name(value);
    }
}
