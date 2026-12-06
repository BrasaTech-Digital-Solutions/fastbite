package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.SubscriptionPlan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

@Service
public class SubscriptionService {
    private static final Logger log = LoggerFactory.getLogger(SubscriptionService.class);
    private final BillingPort billing;
    private final SubscriptionGateway gateway;
    private final PlatformEnvironment environment;
    private final PlatformAdmins admins;
    private final NifTrialPort nifTrials;
    private final Clock clock;
    /** The plans as data; absent only in unit tests that build this service by hand. */
    private SubscriptionPlanService plans;
    public static final String SWITCH_PAID_PLAN = "Cancel your active subscription before switching to another plan.";
    private static final Set<String> STATES = Set.of("active", "trialing", "past_due", "unpaid", "canceled", "incomplete", "incomplete_expired", "paused");

    @Autowired
    public SubscriptionService(BillingPort billing, SubscriptionGateway gateway,
            PlatformEnvironment environment,
            PlatformAdmins admins,
            @Autowired(required = false) NifTrialPort nifTrials,
            @Autowired(required = false) Clock clock) {
        this.billing = Objects.requireNonNull(billing, "billing");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.environment = Objects.requireNonNull(environment, "environment");
        this.admins = Objects.requireNonNull(admins, "admins");
        this.nifTrials = nifTrials;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public SubscriptionService(BillingPort billing, SubscriptionGateway gateway,
            PlatformEnvironment environment,
            PlatformAdmins admins) {
        this(billing, gateway, environment, admins, null, Clock.systemUTC());
    }

    @Autowired(required = false)
    public void setPlans(SubscriptionPlanService plans) {
        this.plans = plans;
    }

    public BillingAccount account(String tenant, String owner) {
        BillingAccount account = billing.find(tenant).orElseThrow(() -> new IllegalArgumentException("Billing is not available for this location."));
        requireOwner(account, owner);
        return overlayNifTrial(account);
    }
    public boolean configured() { return gateway.configured(); }
    public boolean canTakeOrders(String tenant) {
        return tenant != null && billing.find(tenant)
                .map(this::overlayNifTrial)
                .map(a -> a.canTakeOrders(clock.instant(), environment.production()))
                .orElse(false);
    }
    public boolean isFreePlan(String tenant) {
        return tenant != null && billing.find(tenant).map(BillingAccount::isFreePlan).orElse(false);
    }
    public boolean isTrialNotStarted(String tenant) {
        return tenant != null && billing.find(tenant).map(BillingAccount::trialNotStarted).orElse(false);
    }
    public boolean isClosed(String tenant) {
        return tenant != null && billing.find(tenant).map(BillingAccount::isClosed).orElse(false);
    }
    public void startTrialIfNeeded(String tenant, Instant now) {
        startTrialIfNeeded(tenant, null, now);
    }
    public void startTrialIfNeeded(String tenant, String taxId, Instant now) {
        if (tenant == null || now == null) {
            return;
        }
        Instant effectiveStart = now;
        if (environment.production() && nifTrials != null) {
            String resolvedNif = (taxId != null && !taxId.isBlank())
                    ? taxId
                    : nifTrials.findNifForTenant(tenant).orElse(null);
            if (resolvedNif != null && !resolvedNif.isBlank()) {
                NifTrialPort.NifTrial nifTrial = nifTrials.startOrGet(resolvedNif, now, SubscriptionPlan.TRIAL_DAYS);
                effectiveStart = nifTrial.trialEndsAt().minus(SubscriptionPlan.TRIAL_DAYS, ChronoUnit.DAYS);
            }
        }
        billing.startTrialIfNeeded(tenant, effectiveStart);
    }
    public Optional<NifTrialPort.NifTrial> findNifTrial(String taxId) {
        if (!environment.production() || nifTrials == null || taxId == null || taxId.isBlank()) {
            return Optional.empty();
        }
        return nifTrials.findByNif(taxId);
    }
    public Optional<NifTrialPort.NifTrial> findNifTrialForTenant(String tenantId) {
        if (!environment.production() || nifTrials == null || tenantId == null || tenantId.isBlank()) {
            return Optional.empty();
        }
        return nifTrials.findNifForTenant(tenantId).flatMap(nifTrials::findByNif);
    }
    public static long remainingTrialDays(Instant trialEndsAt, Instant now) {
        if (trialEndsAt == null || now == null || !trialEndsAt.isAfter(now)) {
            return 0L;
        }
        long seconds = Duration.between(now, trialEndsAt).toSeconds();
        return Math.max(1L, (seconds + 86_399L) / 86_400L);
    }
    private BillingAccount overlayNifTrial(BillingAccount account) {
        if (!environment.production() || nifTrials == null || account == null
                || !"LOCAL_TRIAL".equals(account.status()) || account.trialStartedAt() == null) {
            return account;
        }
        Optional<NifTrialPort.NifTrial> nifTrial = nifTrials.findNifForTenant(account.tenantId())
                .flatMap(nifTrials::findByNif);
        if (nifTrial.isEmpty()) {
            return account;
        }
        Instant effectiveStart = nifTrial.get().trialEndsAt().minus(SubscriptionPlan.TRIAL_DAYS, ChronoUnit.DAYS);
        if (effectiveStart.equals(account.trialStartedAt())) {
            return account;
        }
        return account.withTrialStartedAt(effectiveStart);
    }
    public Optional<String> resolveOwnerEmail(String tenant, String ownerUsername) {
        return tenant == null ? Optional.empty() : billing.resolveOwnerEmail(tenant, ownerUsername);
    }
    public String checkout(String tenant, String owner) {
        return checkout(tenant, owner, null);
    }
    /**
     * @param plan the plan chosen by the owner; null for the default one (Restaurant while it is offered)
     */
    public String checkout(String tenant, String owner, String plan) {
        var existing = account(tenant, owner);
        if (existing.isClosed()) throw new IllegalArgumentException("This location is closed and its contract has ended.");
        if (!gateway.configured()) throw new IllegalArgumentException("Subscription checkout is not available yet. Contact the platform operator.");
        // The version's Stripe price is ensured before any row lock: no pooled connection waits on Stripe for it
        var price = plans == null ? null : plans.checkoutPrice(plan);
        if (plans != null) plans.warm();
        long nowEpoch = clock.instant().getEpochSecond();
        // Commit the attempt BEFORE calling Stripe. A timeout or process crash must not lose its identity.
        billing.updateLocked(tenant, account -> {
            requireOwner(account, owner);
            if (account.checkoutId() != null && account.checkoutId().startsWith("pending:")) return account;
            if (account.subscriptionId() != null) {
                var current = gateway.subscription(account.subscriptionId());
                if (!Set.of("canceled", "incomplete_expired").contains(current.status()))
                    throw new IllegalArgumentException("A subscription already exists. Use Manage billing to update it.");
            }
            if (account.checkoutId() != null) {
                var pending = gateway.checkout(account.checkoutId());
                if (pending.complete() && !pending.subscriptionId().equals(account.subscriptionId()))
                    throw new IllegalArgumentException("Your subscription is being confirmed. Refresh billing shortly.");
                boolean samePlan = price == null || pending.plan() == null || price.planCode().equals(pending.plan());
                if (!pending.complete() && pending.expires() > nowEpoch && pending.url() != null) {
                    if (samePlan) return account;
                    // Another plan was chosen: the open checkout is closed first, so only one can be paid
                    gateway.expireCheckout(pending.id());
                }
            }
            return account.reserveCheckout(nowEpoch + 23 * 3600);
        });
        var ready = billing.updateLocked(tenant, account -> {
            requireOwner(account, owner);
            if (!account.checkoutId().startsWith("pending:")) return account;
            if (account.checkoutExpires() < clock.instant().getEpochSecond() + 31 * 60)
                throw new IllegalArgumentException("This checkout needs a billing review. Contact support before trying again.");
            var session = gateway.createCheckout(overlayNifTrial(account), price, "fastbite-subscription-" + account.billingKey() + "-" + account.attempt());
            return account.checkout(session.id(), session.url(), session.expires());
        });
        return ready.checkoutUrl() != null ? ready.checkoutUrl() : "/owner/billing/" + tenant;
    }
    public String portal(String tenant, String owner) {
        var account = account(tenant, owner);
        if (account.customerId() == null) throw new IllegalArgumentException("Activate a subscription before managing billing.");
        return gateway.portal(account.customerId(), tenant);
    }
    /** How many times a refresh reads Stripe again when the billing row changed meanwhile. */
    static final int STALE_RETRIES = 3;

    public void refreshCheckout(String checkoutId) {
        var session = gateway.checkout(checkoutId);
        if (!session.complete() || session.subscriptionId() == null || session.tenant() == null) return;
        for (int retry = 0; ; retry++) {
            // Snapshot before the Stripe read: a refresh that wrote meanwhile makes this read stale (see below).
            var snapshot = billing.find(session.tenant());
            if (snapshot.isEmpty()) return;
            // Stripe is read before the row lock: no pooled connection is held during the network call.
            var subscription = gateway.subscription(session.subscriptionId());
            var stale = new java.util.concurrent.atomic.AtomicBoolean();
            var applied = new java.util.concurrent.atomic.AtomicBoolean();
            billing.updateLocked(session.tenant(), account -> {
                if (!account.equals(snapshot.get())) { stale.set(true); return account; }
                if (!checkoutId.equals(account.checkoutId())) {
                    if (account.checkoutId() == null || !account.checkoutId().startsWith("pending:")
                            || !account.billingKey().equals(session.billingKey()) || !String.valueOf(account.attempt()).equals(session.attempt())) return account;
                }
                var linked = account.checkout(session.id(), session.url(), session.expires());
                applied.set(true);
                return apply(linked, subscription);
            });
            if (!stale.get()) {
                if (applied.get()) linkPlan(session.tenant(), subscription);
                return;
            }
            staleRetry(retry, session.tenant());
        }
    }
    /**
     * Two refreshes of one subscription can run at once (a webhook and the owner's Refresh, or two
     * instances). Each reads Stripe before taking the row lock, so the slower one could overwrite a newer
     * state with its older read. The row is snapshotted before the Stripe read; if it changed by the time
     * the lock is held, the refresh reads Stripe again, at most {@link #STALE_RETRIES} times, then fails so
     * the webhook is retried by Stripe.
     */
    private static void staleRetry(int retry, String tenant) {
        if (retry + 1 >= STALE_RETRIES) {
            throw new IllegalStateException("Billing of " + tenant + " kept changing during the refresh; retry later.");
        }
    }
    public void expireCheckout(String checkoutId) {
        if (checkoutId == null || checkoutId.isBlank()) return;
        var session = gateway.checkout(checkoutId);
        if (session.complete() || session.tenant() == null || billing.find(session.tenant()).isEmpty()) return;
        billing.updateLocked(session.tenant(), account -> {
            if (!checkoutId.equals(account.checkoutId())) return account;
            return account.clearCheckout();
        });
    }
    public void refreshSubscription(String subscriptionId) {
        refreshSubscriptionReturning(subscriptionId);
    }
    public Optional<BillingAccount> refreshSubscriptionReturning(String subscriptionId) {
        // Stripe is read before the row lock (pool of 2): the current subscription, and the open checkout
        // that may link it. Every event re-reads Stripe's current state, so a late event cannot regress it,
        // and the row is snapshotted before those reads so a concurrent refresh cannot be overwritten.
        String tenant = billing.findTenantBySubscription(subscriptionId).orElse(null);
        for (int retry = 0; ; ) {
            var snapshot = tenant == null ? Optional.<BillingAccount>empty() : billing.find(tenant);
            var current = gateway.subscription(subscriptionId);
            if (current.tenant() == null) return Optional.empty();
            if (!current.tenant().equals(tenant)) {
                // First event of a subscription not linked yet: its location is known only now, so the
                // snapshot is taken and Stripe read again
                tenant = current.tenant();
                if (billing.find(tenant).isEmpty()) return Optional.empty();
                continue;
            }
            if (snapshot.isEmpty()) return Optional.empty();
            String linkingCheckoutId = snapshot.get().checkoutId();
            var linking = !subscriptionId.equals(snapshot.get().subscriptionId())
                    && linkingCheckoutId != null && !linkingCheckoutId.startsWith("pending:")
                    ? gateway.checkout(linkingCheckoutId) : null;
            var stale = new java.util.concurrent.atomic.AtomicBoolean();
            var applied = new java.util.concurrent.atomic.AtomicBoolean();
            BillingAccount before = snapshot.get();
            BillingAccount updated = billing.updateLocked(tenant, account -> {
                if (!account.equals(before)) { stale.set(true); return account; }
                if (!subscriptionId.equals(account.subscriptionId())) {
                    if (linking == null || !linkingCheckoutId.equals(account.checkoutId())
                            || !linking.complete() || !subscriptionId.equals(linking.subscriptionId())) return account;
                }
                applied.set(true);
                return apply(account, current);
            });
            if (!stale.get()) {
                if (applied.get()) linkPlan(tenant, current);
                return Optional.of(updated);
            }
            staleRetry(retry++, tenant);
        }
    }
    public void refresh(String tenant, String owner) {
        var account = account(tenant, owner);
        if (account.checkoutId() != null && !account.checkoutId().startsWith("pending:")) refreshCheckout(account.checkoutId());
        account = account(tenant, owner);
        if (account.subscriptionId() != null) refreshSubscription(account.subscriptionId());
    }
    public void cancelSubscriptionImmediately(String tenant, String owner) {
        var existingOpt = billing.find(tenant);
        if (existingOpt.isEmpty()) return;
        var existing = existingOpt.get();
        requireOwner(existing, owner);
        if (existing.subscriptionId() == null || Set.of("canceled", "incomplete_expired").contains(existing.status())) {
            return;
        }
        if (!gateway.configured()) {
            throw new IllegalStateException("Billing is temporarily unavailable. Please try again shortly.");
        }
        gateway.cancelImmediately(existing.subscriptionId());
    }
    public void cancelSubscriptionAtPeriodEnd(String tenant, String owner) {
        var existingOpt = billing.find(tenant);
        if (existingOpt.isEmpty()) return;
        var existing = existingOpt.get();
        requireOwner(existing, owner);
        if (existing.subscriptionId() == null
                || Set.of("canceled", "incomplete_expired").contains(existing.status())
                || existing.cancelAtPeriodEnd()) {
            return;
        }
        if (!gateway.configured()) {
            throw new IllegalStateException("Billing is temporarily unavailable. Please try again shortly.");
        }
        var updated = gateway.cancelAtPeriodEnd(existing.subscriptionId());
        storeGatewayState(tenant, updated);
    }
    /**
     * Prevents renewals or trial-end charges while a location is hidden during its undo window
     * by setting Stripe {@code cancel_at_period_end = true}.
     *
     * @return the previous {@code cancelAtPeriodEnd} state ({@code false} if flipped by us,
     *         {@code true} if already canceling), or {@code null} when no active Stripe subscription exists
     */
    public Boolean pauseBillingForPendingDelete(String tenant, String owner) {
        var existingOpt = billing.find(tenant);
        if (existingOpt.isEmpty()) return null;
        var existing = existingOpt.get();
        requireOwner(existing, owner);
        if (existing.subscriptionId() == null
                || Set.of("canceled", "incomplete_expired").contains(existing.status())) {
            return null;
        }
        boolean wasCanceling = existing.cancelAtPeriodEnd();
        if (!wasCanceling) {
            cancelSubscriptionAtPeriodEnd(tenant, owner);
        }
        return wasCanceling;
    }
    /**
     * Restores the Stripe subscription to its exact state before the location was hidden.
     * Only clears {@code cancel_at_period_end} when {@code previousCancelAtPeriodEnd} was {@code false}.
     */
    public void restoreBillingAfterUndo(String tenant, String owner, Boolean previousCancelAtPeriodEnd) {
        if (!Boolean.FALSE.equals(previousCancelAtPeriodEnd)) {
            return;
        }
        var existingOpt = billing.find(tenant);
        if (existingOpt.isEmpty()) return;
        var existing = existingOpt.get();
        requireOwner(existing, owner);
        if (existing.subscriptionId() == null
                || Set.of("canceled", "incomplete_expired").contains(existing.status())
                || !existing.cancelAtPeriodEnd()) {
            return;
        }
        if (!gateway.configured()) {
            throw new IllegalStateException("Billing is temporarily unavailable. Please try again shortly.");
        }
        var updated = gateway.resumeAtPeriodEnd(existing.subscriptionId());
        storeGatewayState(tenant, updated);
    }
    private BillingAccount apply(BillingAccount account, SubscriptionGateway.Subscription sub) {
        if (!account.tenantId().equals(sub.tenant()) || !account.owner().equals(sub.owner())
                || !account.billingKey().equals(sub.billingKey()) || !sub.supportedPrice()
                || !STATES.contains(sub.status()) || sub.customerId() == null
                || (account.customerId() != null && !account.customerId().equals(sub.customerId())))
            throw new IllegalArgumentException("Subscription does not match this restaurant and plan.");
        return trackPastDue(account,
                account.subscribed(sub.customerId(), sub.id(), sub.status(), sub.periodEnd(), sub.trialEnd(), sub.cancelAtPeriodEnd()));
    }
    /**
     * A live subscription names the location's plan: its features follow the plan version paid for
     * (a Free location that subscribes leaves the Free plan). A canceled one changes nothing.
     */
    private void linkPlan(String tenant, SubscriptionGateway.Subscription sub) {
        if (plans == null || sub.plan() == null || sub.planPriceId() == null
                || Set.of("canceled", "incomplete_expired").contains(sub.status())) return;
        plans.linkSubscription(tenant, sub.plan(), sub.planPriceId());
    }
    /** J65: remembers when a renewal first failed (past_due); any other state clears it. */
    private BillingAccount trackPastDue(BillingAccount before, BillingAccount after) {
        if (!"past_due".equals(after.status())) return after.pastDueSince() == null ? after : after.withPastDueSince(null);
        Instant since = "past_due".equals(before.status()) && before.pastDueSince() != null ? before.pastDueSince() : clock.instant();
        return after.withPastDueSince(since);
    }
    private static void requireOwner(BillingAccount account, String owner) {
        if (owner == null || !owner.equals(account.owner())) throw new IllegalArgumentException("You do not own this location.");
    }
    public void requestGroupQuote(String owner, String email, int locations) {
        if (email == null || email.length() > 254 || !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+") || locations < 3 || locations > 1000)
            throw new IllegalArgumentException("Enter a valid email and between 3 and 1000 locations.");
        billing.requestGroupQuote(owner, email, locations);
    }
    public es.brasatech.fastbite.domain.tenant.PlatformBillingSettings platformSettings() {
        return billing.getPlatformSettings();
    }
    public void updatePlatformSettings(es.brasatech.fastbite.domain.tenant.PlatformBillingSettings settings) {
        if (settings.monthlyPriceCents() < 0 || settings.trialDays() < 0 || settings.freePlanCutBps() < 0) {
            throw new IllegalArgumentException("Billing parameters cannot be negative.");
        }
        billing.updatePlatformSettings(settings);
    }
    /** Undoes a cancellation scheduled for the period end ("cancel, then resubscribe" before the period closes). */
    public void resumeSubscription(String tenant, String owner) {
        var existing = account(tenant, owner);
        if (existing.isClosed()) throw new IllegalArgumentException("This location is closed and its contract has ended.");
        if (!existing.hasActiveSubscription() || !existing.cancelAtPeriodEnd()) {
            throw new IllegalArgumentException("No scheduled cancellation to resume.");
        }
        if (!gateway.configured()) {
            throw new IllegalStateException("Billing is temporarily unavailable. Please try again shortly.");
        }
        storeGatewayState(tenant, gateway.resumeAtPeriodEnd(existing.subscriptionId()));
    }
    private void storeGatewayState(String tenant, SubscriptionGateway.Subscription updated) {
        if (updated == null) return;
        billing.updateLocked(tenant, account -> trackPastDue(account, account.subscribed(
                updated.customerId() != null ? updated.customerId() : account.customerId(),
                updated.id() != null ? updated.id() : account.subscriptionId(),
                updated.status() != null ? updated.status() : account.status(),
                updated.periodEnd() > 0 ? updated.periodEnd() : account.periodEnd(),
                updated.trialEnd() > 0 ? updated.trialEnd() : account.stripeTrialEnd(),
                updated.cancelAtPeriodEnd())));
    }
    public void updateTenantPlan(String tenantId, String owner, String plan) {
        var existing = account(tenantId, owner);
        if (existing.isClosed()) throw new IllegalArgumentException("This location is closed and its contract has ended.");
        if ("FREE".equalsIgnoreCase(plan) && existing.hasActiveSubscription()) {
            throw new IllegalArgumentException("Cancel your active subscription before switching to the Free plan.");
        }
        // Only Free or a plan on offer: a hidden or unknown plan must not lend its features to a trial
        if (plans != null && !plans.selectable(plan)) throw new IllegalArgumentException("Invalid restaurant plan.");
        // A live subscription pays for one plan: another paid plan's features are not lent to it
        if (plans != null && existing.hasActiveSubscription()) {
            var subscribed = plans.subscribedPrice(tenantId).map(es.brasatech.fastbite.domain.tenant.PlanPrice::planCode);
            if (subscribed.isPresent() && !subscribed.get().equalsIgnoreCase(plan)) {
                throw new IllegalArgumentException(SWITCH_PAID_PLAN);
            }
        }
        billing.updateTenantPlan(tenantId, plan);
    }
    public java.util.List<BillingAccount> listAllAccounts(String admin) {
        if (!admins.isAdmin(admin)) throw new IllegalArgumentException("Only a platform administrator may view all trials.");
        return billing.findAll().stream().map(this::overlayNifTrial).toList();
    }
    public BillingAccount extendTenantTrial(String tenantId, String admin, int extraDays) {
        if (!admins.isAdmin(admin)) throw new IllegalArgumentException("Only a platform administrator may extend a trial.");
        if (extraDays < 1 || extraDays > 180) throw new IllegalArgumentException("Trial extension must be between 1 and 180 days.");
        var existing = billing.find(tenantId).orElseThrow(() -> new IllegalArgumentException("Billing is not available for this location."));
        if (existing.isClosed()) throw new IllegalArgumentException("This location is closed and its contract has ended.");
        if (existing.trialNotStarted()) throw new IllegalArgumentException("Trial has not started yet.");
        billing.extendTenantTrial(tenantId, extraDays);
        if (environment.production() && nifTrials != null) {
            nifTrials.findNifForTenant(tenantId).ifPresent(nif ->
                    nifTrials.extendByDays(nif, extraDays, clock.instant()).ifPresent(extended -> {
                        Instant effectiveStart = extended.trialEndsAt().minus(SubscriptionPlan.TRIAL_DAYS, ChronoUnit.DAYS);
                        List<String> siblings = nifTrials.findTenantsForNif(nif);
                        for (String sibling : siblings) {
                            billing.setTrialStartedAt(sibling, effectiveStart);
                        }
                    }));
        }
        BillingAccount updated = billing.find(tenantId)
                .map(this::overlayNifTrial)
                .orElseThrow(() -> new IllegalArgumentException("Billing is not available for this location."));
        log.info("Platform admin '{}' extended trial for location '{}' by {} days (new trial end: {})",
                admin.trim(), tenantId, extraDays, updated.trialEndsAt());
        return updated;
    }

    public NifTrialPort.NifTrial resetNifTrial(String nif, String admin) {
        if (!admins.isAdmin(admin)) {
            throw new IllegalArgumentException("Only a platform administrator may reset a NIF trial.");
        }
        if (!environment.production() || nifTrials == null) {
            throw new IllegalStateException("NIF trials are only available in production.");
        }
        Instant now = clock.instant();
        NifTrialPort.NifTrial reset = nifTrials.resetTrial(nif, now, SubscriptionPlan.TRIAL_DAYS);
        Instant effectiveStart = reset.trialEndsAt().minus(SubscriptionPlan.TRIAL_DAYS, ChronoUnit.DAYS);
        for (String sibling : nifTrials.findTenantsForNif(reset.nif())) {
            billing.setTrialStartedAt(sibling, effectiveStart);
        }
        log.info("Platform admin '{}' reset trial for NIF '{}' (new trial end: {})",
                admin.trim(), reset.nif(), reset.trialEndsAt());
        return reset;
    }

    public NifTrialPort.NifTrial grantNifTrialDays(String nif, String admin, int extraDays) {
        if (!admins.isAdmin(admin)) {
            throw new IllegalArgumentException("Only a platform administrator may extend a NIF trial.");
        }
        if (extraDays < 1 || extraDays > 365) {
            throw new IllegalArgumentException("Trial extension must be between 1 and 365 days.");
        }
        if (!environment.production() || nifTrials == null) {
            throw new IllegalStateException("NIF trials are only available in production.");
        }
        Instant now = clock.instant();
        NifTrialPort.NifTrial updated = nifTrials.extendByDays(nif, extraDays, now)
                .orElseGet(() -> nifTrials.startOrGet(nif, now, SubscriptionPlan.TRIAL_DAYS + extraDays));
        Instant effectiveStart = updated.trialEndsAt().minus(SubscriptionPlan.TRIAL_DAYS, ChronoUnit.DAYS);
        for (String sibling : nifTrials.findTenantsForNif(updated.nif())) {
            billing.setTrialStartedAt(sibling, effectiveStart);
        }
        log.info("Platform admin '{}' granted {} extra trial days for NIF '{}' (new trial end: {})",
                admin.trim(), extraDays, updated.nif(), updated.trialEndsAt());
        return updated;
    }
}
