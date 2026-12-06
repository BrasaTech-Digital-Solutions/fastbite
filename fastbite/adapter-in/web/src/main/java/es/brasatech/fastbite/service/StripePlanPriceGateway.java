package es.brasatech.fastbite.service;

import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.Price;
import com.stripe.model.Product;
import com.stripe.net.RequestOptions;
import com.stripe.param.PriceCreateParams;
import com.stripe.param.PriceListParams;
import com.stripe.param.ProductCreateParams;
import es.brasatech.fastbite.application.tenant.PlanPriceGateway;
import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Optional;

/**
 * Creates the Stripe Product of a plan and the Price of each of its versions, idempotently, so no
 * price id has to be configured. In order:
 * <ol>
 *   <li>Restaurant v1 adopts {@code STRIPE_RESTAURANT_PRICE_ID} when it is set and has v1's terms
 *       (the price sold before plans were data); otherwise that setting is ignored.</li>
 *   <li>A price with the version's lookup key ({@code fastbite_<code>_v<n>}) is reused when its terms
 *       match; with other terms nothing is created and the admin is told.</li>
 *   <li>Otherwise the product (fixed id {@code fastbite_plan_<code>}, so it is found again) and the
 *       price are created with idempotency keys: two instances doing it at once get the same ones.</li>
 * </ol>
 * Called when an admin adds a version and lazily at the first checkout, never at start-up.
 */
@Service
public class StripePlanPriceGateway implements PlanPriceGateway {

    private static final Logger log = LoggerFactory.getLogger(StripePlanPriceGateway.class);
    private final String key;
    private final StripeMode mode;
    private final String legacyPriceId;

    public StripePlanPriceGateway(@Value("${stripe.secret.key:}") String key,
            @Value("${stripe.restaurant-price-id:}") String legacyPriceId) {
        this.key = key == null ? "" : key.strip();
        this.mode = StripeMode.fromSecretKey(this.key).orElse(null);
        this.legacyPriceId = legacyPriceId == null || legacyPriceId.isBlank() ? null : legacyPriceId.strip();
        if (this.mode != null) {
            log.info("Stripe billing mode: {}", this.mode);
        } else if (this.key.isBlank()) {
            log.info("Stripe billing mode: UNCONFIGURED");
        } else {
            log.warn("Stripe billing mode: UNKNOWN (unrecognised key prefix)");
        }
    }

    @Override
    public boolean configured() {
        return mode != null;
    }

    @Override
    public Optional<StripeMode> mode() {
        return Optional.ofNullable(mode);
    }

    @Override
    public String legacyRestaurantPriceId() {
        return legacyPriceId;
    }

    static String productId(String planCode) {
        return "fastbite_plan_" + planCode.toLowerCase(Locale.ROOT);
    }

    @Override
    public StripeIds ensure(PlanDefinition plan, PlanPrice version) {
        if (!configured()) throw new IllegalStateException("Stripe is not configured");
        try {
            if (legacyPriceId != null && PlanDefinition.RESTAURANT.equals(plan.code()) && version.version() == 1) {
                StripeIds adopted = adoptLegacy(version);
                if (adopted != null) return adopted;
            }
            var found = Price.list(PriceListParams.builder().addLookupKey(version.lookupKey()).setLimit(1L).build(),
                    options(null)).getData();
            String archivedId = null;
            if (found != null && !found.isEmpty()) {
                Price existing = found.getFirst();
                if (!StripeBillingGateway.validPrice(existing, version)) {
                    log.warn("Stripe price {} with lookup key {} has other terms than {} v{}", existing.getId(),
                            version.lookupKey(), plan.code(), version.version());
                    throw new IllegalStateException("A Stripe price with lookup key " + version.lookupKey()
                            + " exists with other terms");
                }
                if (Boolean.TRUE.equals(existing.getActive())) {
                    log.info("Plan {} v{} reuses Stripe price {} (lookup key {})", plan.code(), version.version(),
                            existing.getId(), version.lookupKey());
                    return new StripeIds(existing.getProduct(), existing.getId());
                }
                // Archived in the dashboard: a new price takes its lookup key over
                archivedId = existing.getId();
            }
            String productId = ensureProduct(plan);
            Price created = Price.create(PriceCreateParams.builder()
                    .setProduct(productId)
                    .setCurrency(version.currency())
                    .setUnitAmount(version.unitAmountCents())
                    .setTaxBehavior(PlanPrice.TAX_INCLUSIVE.equals(version.taxBehavior())
                            ? PriceCreateParams.TaxBehavior.INCLUSIVE : PriceCreateParams.TaxBehavior.EXCLUSIVE)
                    .setRecurring(PriceCreateParams.Recurring.builder()
                            .setInterval(PlanPrice.YEAR.equals(version.interval())
                                    ? PriceCreateParams.Recurring.Interval.YEAR : PriceCreateParams.Recurring.Interval.MONTH)
                            .setIntervalCount(1L)
                            .build())
                    .setLookupKey(version.lookupKey())
                    .setTransferLookupKey(archivedId != null)
                    .setNickname(plan.code() + " v" + version.version())
                    .putMetadata("fastbite_plan", plan.code())
                    .putMetadata("fastbite_plan_version", String.valueOf(version.version()))
                    // Keyed by mode, the version's row (and the archived price it replaces): test and live
                    // calls never collide, the same version retried gets the same price, while another
                    // database's version with this lookup key does not
                    .build(), options("fastbite-plan-price-" + mode.keyPart() + "-" + version.id()
                            + (archivedId == null ? "" : "-" + archivedId)));
            log.info("Plan {} v{}: created Stripe {} price {} (lookup key {})", plan.code(), version.version(),
                    mode.keyPart(), created.getId(), version.lookupKey());
            return new StripeIds(productId, created.getId());
        } catch (StripeException e) {
            log.warn("Stripe plan price call failed: code={} param={} status={} requestId={}", e.getCode(),
                    e.getStripeError() == null ? null : e.getStripeError().getParam(), e.getStatusCode(), e.getRequestId());
            throw new IllegalStateException("Stripe could not create the price now (" + e.getCode() + ")");
        }
    }

    private StripeIds adoptLegacy(PlanPrice version) throws StripeException {
        try {
            Price legacy = Price.retrieve(legacyPriceId, options(null));
            if (Boolean.TRUE.equals(legacy.getActive()) && StripeBillingGateway.validPrice(legacy, version)) {
                log.info("Restaurant v1 adopts the configured Stripe price {}", legacy.getId());
                return new StripeIds(legacy.getProduct(), legacy.getId());
            }
            log.warn("STRIPE_RESTAURANT_PRICE_ID is ignored: its price does not have Restaurant v1's terms");
        } catch (InvalidRequestException e) {
            log.warn("STRIPE_RESTAURANT_PRICE_ID is ignored: Stripe does not know it ({})", e.getCode());
        }
        return null;
    }

    private String ensureProduct(PlanDefinition plan) throws StripeException {
        String id = productId(plan.code());
        try {
            return Product.retrieve(id, options(null)).getId();
        } catch (InvalidRequestException e) {
            if (!"resource_missing".equals(e.getCode())) throw e;
        }
        Product created = Product.create(ProductCreateParams.builder()
                .setId(id)
                .setName("FastBite " + plan.nameEs())
                .putMetadata("fastbite_plan", plan.code())
                .build(), options("fastbite-plan-product-" + mode.keyPart() + "-" + id));
        log.info("Plan {}: created Stripe {} product {}", plan.code(), mode.keyPart(), created.getId());
        return created.getId();
    }

    private RequestOptions options(String idempotencyKey) {
        return RequestOptions.builder().setApiKey(key).setIdempotencyKey(idempotencyKey).setConnectTimeout(5000)
                .setReadTimeout(15000).setMaxNetworkRetries(0).build();
    }
}
