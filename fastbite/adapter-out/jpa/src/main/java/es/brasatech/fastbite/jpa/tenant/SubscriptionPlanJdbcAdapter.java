package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.tenant.SubscriptionPlanPort;
import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanFeature;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

/**
 * The subscription plans (V57) in the platform schema, with plain JDBC. Every statement names the
 * {@code public} schema and every parameter is compared with a typed column (no untyped bare
 * {@code ?}, which PostgreSQL 16 refuses).
 */
@Component
public class SubscriptionPlanJdbcAdapter implements SubscriptionPlanPort {

    private static final String PRICE_COLUMNS = "id, plan_code, version, currency, unit_amount, billing_interval, "
            + "tax_behavior, stripe_test_product_id, stripe_test_price_id, stripe_live_product_id, stripe_live_price_id, "
            + "lookup_key, active, created_at, created_by";

    private final DataSource source;

    public SubscriptionPlanJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public Catalog load() {
        return transaction(source, c -> {
            Map<String, Set<PlanFeature>> features = new HashMap<>();
            try (var q = statement(c, "SELECT plan_code, feature FROM public.subscription_plan_features");
                    var r = q.executeQuery()) {
                while (r.next()) {
                    String plan = r.getString(1);
                    var known = feature(r.getString(2));
                    if (known.isPresent()) features.computeIfAbsent(plan, k -> EnumSet.noneOf(PlanFeature.class)).add(known.get());
                }
            }
            List<PlanDefinition> plans = new ArrayList<>();
            try (var q = statement(c, "SELECT code, name_es, name_en, name_pt, kind, billing_scope, active, hidden, "
                    + "sort_order, trial_days, created_at, created_by FROM public.subscription_plans ORDER BY sort_order, code");
                    var r = q.executeQuery()) {
                while (r.next()) {
                    String code = r.getString("code");
                    plans.add(new PlanDefinition(code, r.getString("name_es"), r.getString("name_en"),
                            r.getString("name_pt"), r.getString("kind"), r.getString("billing_scope"),
                            r.getBoolean("active"), r.getBoolean("hidden"), r.getInt("sort_order"),
                            r.getInt("trial_days"), features.getOrDefault(code, Set.of()),
                            instant(r.getTimestamp("created_at")), r.getString("created_by")));
                }
            }
            List<PlanPrice> prices = new ArrayList<>();
            try (var q = statement(c, "SELECT " + PRICE_COLUMNS + " FROM public.subscription_plan_prices ORDER BY plan_code, version");
                    var r = q.executeQuery()) {
                while (r.next()) prices.add(price(r));
            }
            return new Catalog(plans, prices);
        });
    }

    @Override
    public void insertPlan(PlanDefinition plan) {
        transaction(source, c -> {
            try (var q = statement(c, "SELECT code FROM public.subscription_plans WHERE code = ?", plan.code());
                    var r = q.executeQuery()) {
                if (r.next()) throw new IllegalArgumentException("A plan with this code exists.");
            }
            update(c, "INSERT INTO public.subscription_plans (code, name_es, name_en, name_pt, kind, billing_scope, "
                            + "active, hidden, sort_order, trial_days, created_at, created_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    plan.code(), plan.nameEs(), plan.nameEn(), plan.namePt(), plan.kind(), plan.billingScope(),
                    plan.active(), plan.hidden(), plan.sortOrder(), plan.trialDays(),
                    Timestamp.from(plan.createdAt() == null ? Instant.now() : plan.createdAt()), plan.createdBy());
            writeFeatures(c, plan.code(), plan.features());
            return null;
        });
    }

    @Override
    public void updatePlanFlags(String code, boolean active, boolean hidden) {
        transaction(source, c -> {
            if (update(c, "UPDATE public.subscription_plans SET active = ?, hidden = ? WHERE code = ?", active, hidden, code) == 0) {
                throw new IllegalArgumentException("Unknown plan.");
            }
            return null;
        });
    }

    @Override
    public void replaceFeatures(String code, Set<PlanFeature> features) {
        transaction(source, c -> {
            lockPlan(c, code);
            update(c, "DELETE FROM public.subscription_plan_features WHERE plan_code = ?", code);
            writeFeatures(c, code, features);
            return null;
        });
    }

    @Override
    public PlanPrice insertPrice(String planCode, String currency, long unitAmountCents, String interval,
            String taxBehavior, String createdBy, Instant now) {
        return transaction(source, c -> {
            // The plan row is the lock: two admins (or instances) adding a version get two numbers
            lockPlan(c, planCode);
            int version;
            try (var q = statement(c, "SELECT COALESCE(MAX(version), 0) FROM public.subscription_plan_prices WHERE plan_code = ?", planCode);
                    var r = q.executeQuery()) {
                r.next();
                version = r.getInt(1) + 1;
            }
            String id = UUID.randomUUID().toString();
            update(c, "INSERT INTO public.subscription_plan_prices (id, plan_code, version, currency, unit_amount, "
                            + "billing_interval, tax_behavior, lookup_key, active, created_at, created_by) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    id, planCode, version, currency, unitAmountCents, interval, taxBehavior,
                    PlanPrice.lookupKey(planCode, version), true, Timestamp.from(now), createdBy);
            return readPrice(c, id);
        });
    }

    @Override
    public void setPriceActive(String priceId, boolean active) {
        transaction(source, c -> {
            if (update(c, "UPDATE public.subscription_plan_prices SET active = ? WHERE id = ?", active, priceId) == 0) {
                throw new IllegalArgumentException("Unknown price.");
            }
            return null;
        });
    }

    @Override
    public PlanPrice storeStripe(String priceId, StripeMode mode, String stripeProductId, String stripePriceId) {
        Objects.requireNonNull(mode, "mode");
        return transaction(source, c -> {
            // The first one stored for this mode wins; the other mode's columns are never touched
            String sql = mode == StripeMode.LIVE
                    ? "UPDATE public.subscription_plan_prices SET stripe_live_product_id = ?, stripe_live_price_id = ? "
                            + "WHERE id = ? AND stripe_live_price_id IS NULL"
                    : "UPDATE public.subscription_plan_prices SET stripe_test_product_id = ?, stripe_test_price_id = ? "
                            + "WHERE id = ? AND stripe_test_price_id IS NULL";
            update(c, sql, stripeProductId, stripePriceId, priceId);
            return readPrice(c, priceId);
        });
    }

    @Override
    public Optional<PlanPrice> findByStripePriceId(String stripePriceId) {
        if (stripePriceId == null || stripePriceId.isBlank()) {
            return Optional.empty();
        }
        return transaction(source, c -> {
            try (var q = statement(c, "SELECT " + PRICE_COLUMNS + " FROM public.subscription_plan_prices "
                    + "WHERE stripe_test_price_id = ? OR stripe_live_price_id = ?", stripePriceId, stripePriceId);
                    var r = q.executeQuery()) {
                return r.next() ? Optional.of(price(r)) : Optional.empty();
            }
        });
    }

    @Override
    public Map<String, Integer> subscriberCounts() {
        return transaction(source, c -> {
            Map<String, Integer> counts = new LinkedHashMap<>();
            try (var q = statement(c, "SELECT plan_price_id, COUNT(*) FROM public.tenant_billing WHERE plan_price_id IS NOT NULL "
                    + "AND subscription_id IS NOT NULL AND status NOT IN ('canceled', 'incomplete_expired') GROUP BY plan_price_id");
                    var r = q.executeQuery()) {
                while (r.next()) counts.put(r.getString(1), r.getInt(2));
            }
            return counts;
        });
    }

    @Override
    public void linkSubscription(String tenantId, String planCode, String planPriceId) {
        transaction(source, c -> {
            update(c, "UPDATE public.tenant_billing SET plan_price_id = ? WHERE tenant_id = ? "
                    + "AND (plan_price_id IS NULL OR plan_price_id <> ?)", planPriceId, tenantId, planPriceId);
            update(c, "UPDATE public.tenant_locations SET plan = ? WHERE tenant_id = ? AND (plan IS NULL OR plan <> ?)",
                    planCode, tenantId, planCode);
            return null;
        });
    }

    @Override
    public java.util.Optional<String> subscribedPriceId(String tenantId) {
        return transaction(source, c -> {
            try (var q = statement(c, "SELECT plan_price_id FROM public.tenant_billing WHERE tenant_id = ?", tenantId);
                    var r = q.executeQuery()) {
                return r.next() ? java.util.Optional.ofNullable(r.getString(1)) : java.util.Optional.<String>empty();
            }
        });
    }

    private static void lockPlan(Connection c, String code) throws SQLException {
        try (var q = statement(c, "SELECT code FROM public.subscription_plans WHERE code = ? FOR UPDATE", code);
                var r = q.executeQuery()) {
            if (!r.next()) throw new IllegalArgumentException("Unknown plan.");
        }
    }

    private static void writeFeatures(Connection c, String code, Set<PlanFeature> features) throws SQLException {
        for (PlanFeature f : features) {
            update(c, "INSERT INTO public.subscription_plan_features (plan_code, feature) VALUES (?, ?)", code, f.name());
        }
    }

    private static PlanPrice readPrice(Connection c, String id) throws SQLException {
        try (var q = statement(c, "SELECT " + PRICE_COLUMNS + " FROM public.subscription_plan_prices WHERE id = ?", id);
                var r = q.executeQuery()) {
            if (!r.next()) throw new IllegalArgumentException("Unknown price.");
            return price(r);
        }
    }

    private static PlanPrice price(ResultSet r) throws SQLException {
        return new PlanPrice(r.getString("id"), r.getString("plan_code"), r.getInt("version"), r.getString("currency"),
                r.getLong("unit_amount"), r.getString("billing_interval"), r.getString("tax_behavior"),
                r.getString("stripe_test_product_id"), r.getString("stripe_test_price_id"),
                r.getString("stripe_live_product_id"), r.getString("stripe_live_price_id"),
                r.getString("lookup_key"), r.getBoolean("active"), instant(r.getTimestamp("created_at")),
                r.getString("created_by"));
    }

    /** A feature the code no longer knows is ignored (a newer instance may have added it). */
    private static java.util.Optional<PlanFeature> feature(String name) {
        try {
            return java.util.Optional.of(PlanFeature.valueOf(name));
        } catch (IllegalArgumentException | NullPointerException e) {
            return java.util.Optional.empty();
        }
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
