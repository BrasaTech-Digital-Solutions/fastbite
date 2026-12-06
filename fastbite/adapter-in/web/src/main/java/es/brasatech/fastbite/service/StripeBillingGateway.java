package es.brasatech.fastbite.service;

import com.stripe.exception.StripeException;
import com.stripe.model.Price;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionCancelParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.checkout.SessionCreateParams;
import es.brasatech.fastbite.application.tenant.SubscriptionGateway;
import es.brasatech.fastbite.application.tenant.SubscriptionPlanService;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Subscriptions through Stripe Checkout and Billing. The price of a checkout is the plan version's
 * own Stripe price (created by FastBite, see {@link StripePlanPriceGateway}); a subscription is
 * recognised when its price is any version's, old versions included.
 */
@Service
public class StripeBillingGateway implements SubscriptionGateway {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StripeBillingGateway.class);
    private static final long MIN_STRIPE_TRIAL_REMAINING_HOURS = 48;
    private final String key, publicUrl;
    private final StripeMode mode;
    private final boolean automaticTax;
    private final Clock clock;
    private final SubscriptionPlanService plans;

    @Autowired
    public StripeBillingGateway(@Value("${stripe.secret.key:}") String key,
            @Value("${fastbite.public-url:http://localhost:8080}") String publicUrl,
            @Value("${stripe.automatic-tax:false}") boolean automaticTax,
            Clock clock, SubscriptionPlanService plans) {
        this.key = key == null ? "" : key.strip();
        this.mode = StripeMode.fromSecretKey(this.key).orElse(null);
        this.publicUrl = publicUrl.replaceAll("/+$", "");
        this.automaticTax = automaticTax;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.plans = java.util.Objects.requireNonNull(plans, "plans");
    }
    /** The price is no longer configured: FastBite creates each plan version's price itself. */
    @Override public boolean configured() { return mode != null; }
    private RequestOptions options(String idempotencyKey) {
        if (!configured()) throw new IllegalArgumentException("Subscription checkout is not available yet. Your trial remains available.");
        return RequestOptions.builder().setApiKey(key).setIdempotencyKey(idempotencyKey).setConnectTimeout(5000).setReadTimeout(15000)
                // No silent retries: a webhook request must not hold one of the two pooled connections for minutes.
                .setMaxNetworkRetries(0).build();
    }
    @Override public Checkout createCheckout(BillingAccount account, PlanPrice version, String idempotencyKey) {
        String stripePriceId = version == null ? null : version.stripePriceId(mode);
        if (stripePriceId == null || stripePriceId.isBlank()) {
            throw new IllegalStateException("Billing is temporarily unavailable. Please try again shortly.");
        }
        try {
            Price price = Price.retrieve(stripePriceId, options(null));
            if (!validPrice(price, version) || !Boolean.TRUE.equals(price.getActive())) {
                log.warn("Stripe price {} no longer has the terms of {} v{}", stripePriceId, version.planCode(), version.version());
                throw new IllegalStateException("Billing is temporarily unavailable. Please try again shortly.");
            }
            return map(Session.create(buildCheckoutParams(account, version, stripePriceId), options(idempotencyKey)));
        } catch (StripeException e) { throw unavailable(e); }
    }

    SessionCreateParams buildCheckoutParams(BillingAccount account, PlanPrice version) {
        return buildCheckoutParams(account, version, version.stripePriceId(mode));
    }

    private SessionCreateParams buildCheckoutParams(BillingAccount account, PlanPrice version, String stripePriceId) {
        Map<String,String> metadata = Map.of("type", "PLATFORM_SUBSCRIPTION", "plan", version.planCode(),
                "planVersion", String.valueOf(version.version()),
                "tenantId", account.tenantId(), "ownerUsername", account.owner(), "billingKey", account.billingKey(), "checkoutAttempt", String.valueOf(account.attempt()));
        SessionCreateParams.SubscriptionData.Builder subscriptionData = SessionCreateParams.SubscriptionData.builder()
                .putAllMetadata(metadata);
        if ("LOCAL_TRIAL".equals(account.status()) && account.trialStartedAt() != null) {
            Instant trialEndsAt = account.trialEndsAt();
            if (trialEndsAt != null && trialEndsAt.isAfter(clock.instant().plus(MIN_STRIPE_TRIAL_REMAINING_HOURS, ChronoUnit.HOURS))) {
                subscriptionData.setTrialEnd(trialEndsAt.getEpochSecond());
            }
        }
        var params = SessionCreateParams.builder().setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                .setSuccessUrl(publicUrl + "/owner/billing/" + account.tenantId() + "?checkout=returned")
                .setCancelUrl(publicUrl + "/owner/billing/" + account.tenantId() + "?checkout=canceled")
                .setExpiresAt(account.checkoutExpires()).setClientReferenceId(account.tenantId()).putAllMetadata(metadata)
                .setSubscriptionData(subscriptionData.build())
                .addLineItem(SessionCreateParams.LineItem.builder().setPrice(stripePriceId).setQuantity(1L).build())
                .setAllowPromotionCodes(true)
                .setAutomaticTax(SessionCreateParams.AutomaticTax.builder().setEnabled(automaticTax).build())
                .setBillingAddressCollection(SessionCreateParams.BillingAddressCollection.REQUIRED)
                .setTaxIdCollection(SessionCreateParams.TaxIdCollection.builder().setEnabled(true).build());
        // Each location has its own customer: its portal cannot expose another owner's subscriptions.
        if (account.customerId() != null) {
            // Resubscribing reuses the customer. Stripe refuses tax ID and address collection for an existing
            // customer unless Checkout may update its name and address.
            params.setCustomer(account.customerId())
                    .setCustomerUpdate(SessionCreateParams.CustomerUpdate.builder()
                            .setName(SessionCreateParams.CustomerUpdate.Name.AUTO)
                            .setAddress(SessionCreateParams.CustomerUpdate.Address.AUTO)
                            .build());
        }
        return params.build();
    }
    @Override public Checkout checkout(String id) {
        try { return map(Session.retrieve(id, options(null))); } catch (StripeException e) { throw unavailable(e); }
    }
    @Override public void expireCheckout(String id) {
        try {
            Session session = Session.retrieve(id, options(null));
            if ("open".equals(session.getStatus())) {
                session.expire(com.stripe.param.checkout.SessionExpireParams.builder().build(), options("fastbite-expire-" + id));
            }
        } catch (StripeException e) { throw unavailable(e); }
    }
    private Checkout map(Session s) {
        return new Checkout(s.getId(), s.getUrl(), s.getExpiresAt() == null ? 0 : s.getExpiresAt(),
                s.getMetadata() == null ? null : s.getMetadata().get("tenantId"), s.getSubscription(),
                "subscription".equals(s.getMode()) && "complete".equals(s.getStatus()),
                s.getMetadata() == null ? null : s.getMetadata().get("billingKey"),
                s.getMetadata() == null ? null : s.getMetadata().get("checkoutAttempt"),
                s.getMetadata() == null ? null : s.getMetadata().get("plan"));
    }
    @Override public Subscription subscription(String id) {
        try {
            return mapSubscription(com.stripe.model.Subscription.retrieve(id, options(null)));
        } catch (StripeException e) { throw unavailable(e); }
    }
    @Override public void cancelImmediately(String subscriptionId) {
        try {
            var s = com.stripe.model.Subscription.retrieve(subscriptionId, options(null));
            if (!Set.of("canceled", "incomplete_expired").contains(s.getStatus())) {
                s.cancel(SubscriptionCancelParams.builder().build(), options("fastbite-cancel-now-" + subscriptionId));
            }
        } catch (StripeException e) { throw unavailable(e); }
    }
    @Override public Subscription cancelAtPeriodEnd(String subscriptionId) {
        try {
            var s = com.stripe.model.Subscription.retrieve(subscriptionId, options(null));
            if (!Set.of("canceled", "incomplete_expired").contains(s.getStatus())
                    && !Boolean.TRUE.equals(s.getCancelAtPeriodEnd())) {
                var params = SubscriptionUpdateParams.builder()
                        .setCancelAtPeriodEnd(true)
                        .build();
                s = s.update(params, options(null));
            }
            return mapSubscription(s);
        } catch (StripeException e) { throw unavailable(e); }
    }
    @Override public Subscription resumeAtPeriodEnd(String subscriptionId) {
        try {
            var s = com.stripe.model.Subscription.retrieve(subscriptionId, options(null));
            if (!Set.of("canceled", "incomplete_expired").contains(s.getStatus())
                    && Boolean.TRUE.equals(s.getCancelAtPeriodEnd())) {
                var params = SubscriptionUpdateParams.builder()
                        .setCancelAtPeriodEnd(false)
                        .build();
                s = s.update(params, options(null));
            }
            return mapSubscription(s);
        } catch (StripeException e) { throw unavailable(e); }
    }
    Subscription mapSubscription(com.stripe.model.Subscription s) {
        var m = s.getMetadata() == null ? Map.<String,String>of() : s.getMetadata();
        var items = s.getItems() == null || s.getItems().getData() == null ? java.util.List.<com.stripe.model.SubscriptionItem>of() : s.getItems().getData();
        Price price = items.size() == 1 ? items.getFirst().getPrice() : null;
        // Any version's price is recognised, old ones too: a new price is for new subscriptions only
        Optional<PlanPrice> version = price == null ? Optional.empty() : plans.priceByStripeId(price.getId());
        boolean supported = version.isPresent() && Long.valueOf(1).equals(items.getFirst().getQuantity())
                && validPrice(price, version.get())
                && "PLATFORM_SUBSCRIPTION".equals(m.get("type")) && version.get().planCode().equals(m.get("plan"));
        return new Subscription(s.getId(), s.getCustomer(), m.get("tenantId"), m.get("ownerUsername"), m.get("billingKey"),
                s.getStatus(), s.getCurrentPeriodEnd() == null ? 0 : s.getCurrentPeriodEnd(), s.getTrialEnd() == null ? 0 : s.getTrialEnd(),
                Boolean.TRUE.equals(s.getCancelAtPeriodEnd()), supported,
                supported ? version.get().planCode() : null, supported ? version.get().id() : null);
    }
    /** Whether a Stripe price has the terms of the stored version (not the constants of one plan). */
    static boolean validPrice(Price p, PlanPrice version) {
        return p != null && version != null && p.getRecurring() != null
                && version.matches(p.getCurrency(), p.getUnitAmount(), p.getTaxBehavior(),
                        p.getRecurring().getInterval(), p.getRecurring().getIntervalCount());
    }
    @Override public String portal(String customerId) { return portalReturningTo(customerId, publicUrl + "/owner/console"); }
    // The owner comes back to the location's billing page, where the new state is shown at once.
    @Override public String portal(String customerId, String tenantId) {
        return portalReturningTo(customerId, tenantId == null ? publicUrl + "/owner/console" : publicUrl + "/owner/billing/" + tenantId);
    }
    private String portalReturningTo(String customerId, String returnUrl) {
        try {
            return com.stripe.model.billingportal.Session.create(com.stripe.param.billingportal.SessionCreateParams.builder()
                    .setCustomer(customerId).setReturnUrl(returnUrl).build(), options(null)).getUrl();
        } catch (StripeException e) { throw unavailable(e); }
    }
    private IllegalStateException unavailable(StripeException e) {
        // Stripe's code and parameter only: messages may echo customer details.
        log.warn("Stripe billing call failed: code={} param={} status={} requestId={}",
                e.getCode(), e.getStripeError() == null ? null : e.getStripeError().getParam(), e.getStatusCode(), e.getRequestId());
        return new IllegalStateException("Billing is temporarily unavailable. Please try again shortly.");
    }
}
