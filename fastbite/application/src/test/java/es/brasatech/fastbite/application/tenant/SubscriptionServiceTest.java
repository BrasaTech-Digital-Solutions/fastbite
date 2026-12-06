package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.BillingAccount;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SubscriptionServiceTest {
    BillingPort port = mock(BillingPort.class);
    SubscriptionGateway gateway = mock(SubscriptionGateway.class);
    es.brasatech.fastbite.application.platform.PlatformAdmins admins = new es.brasatech.fastbite.application.platform.PlatformAdmins("brasatech");
    SubscriptionService service = new SubscriptionService(port, gateway, new es.brasatech.fastbite.application.platform.PlatformEnvironment("sandbox"), admins);
    BillingAccount account;
    @BeforeEach void setup() {
        when(gateway.configured()).thenReturn(true);
        account = new BillingAccount("cafe", "owner", "billing-key", Instant.now(), "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0);
        when(port.find("cafe")).thenAnswer(call -> Optional.of(account));
        when(port.updateLocked(eq("cafe"), any())).thenAnswer(call -> {
            BillingAccount updated = call.<java.util.function.UnaryOperator<BillingAccount>>getArgument(1).apply(account);
            account = updated;
            return updated;
        });
    }
    private SubscriptionGateway.Checkout checkout(boolean complete) {
        return new SubscriptionGateway.Checkout("checkout", complete ? null : "https://checkout.stripe.com/example", Instant.now().getEpochSecond()+3600,
                "cafe", complete ? "subscription" : null, complete, "billing-key", "1");
    }
    private SubscriptionGateway.Subscription subscription(String status, boolean supported) {
        return new SubscriptionGateway.Subscription("subscription", "customer", "cafe", "owner", "billing-key", status,
                Instant.now().plus(30,ChronoUnit.DAYS).getEpochSecond(), 0, false, supported);
    }
    @Test void trialExpiresAtThirtyDaysAndUnknownRestaurantsCannotOrder() {
        assertThat(service.canTakeOrders("cafe")).isTrue();
        assertThat(account.canTakeOrders(account.trialEndsAt())).isFalse();
        assertThat(service.canTakeOrders("unknown")).isFalse();
        assertThat(service.canTakeOrders(null)).isFalse();
    }
    @Test void onlyOwnerCanViewStartOrManageBilling() {
        assertThatThrownBy(()->service.account("cafe","other")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.checkout("cafe","other")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.portal("cafe","other")).isInstanceOf(IllegalArgumentException.class);
        verify(gateway,never()).createCheckout(any(),any(),anyString());
    }
    @Test void repeatedClicksReuseCheckoutAndPersistAttemptBeforeNetworkCall() {
        when(gateway.createCheckout(any(),any(),anyString())).thenAnswer(call -> {
            assertThat(account.checkoutId()).startsWith("pending:");
            assertThat(account.attempt()).isEqualTo(1);
            return checkout(false);
        });
        when(gateway.checkout("checkout")).thenReturn(checkout(false));
        assertThat(service.checkout("cafe","owner")).startsWith("https://checkout.stripe.com/");
        service.checkout("cafe","owner");
        verify(gateway,times(1)).createCheckout(any(),any(),eq("fastbite-subscription-billing-key-1"));
        assertThat(account.attempt()).isEqualTo(1);
    }
    @Test void timeoutRetriesSameDurableAttemptAndDoesNotResetTrial() {
        Instant start=account.trialStartedAt();
        when(gateway.createCheckout(any(),any(),anyString())).thenThrow(new IllegalStateException("Timeout")).thenReturn(checkout(false));
        assertThatThrownBy(()->service.checkout("cafe","owner")).isInstanceOf(IllegalStateException.class);
        assertThat(account.checkoutId()).startsWith("pending:");
        service.checkout("cafe","owner");
        verify(gateway,times(2)).createCheckout(any(),any(),eq("fastbite-subscription-billing-key-1"));
        assertThat(account.trialStartedAt()).isEqualTo(start);
    }
    @Test void expiredUnresolvedAttemptCannotCreateAnotherCharge() {
        account=account.reserveCheckout(Instant.now().minusSeconds(1).getEpochSecond());
        assertThatThrownBy(()->service.checkout("cafe","owner")).isInstanceOf(IllegalArgumentException.class);
        verify(gateway,never()).createCheckout(any(),any(),anyString());
    }
    @Test void verifiedCheckoutActivatesAndDuplicateEventsReadCurrentState() {
        account=account.reserveCheckout(Instant.now().plusSeconds(3600).getEpochSecond());
        when(gateway.checkout("checkout")).thenReturn(checkout(true));
        when(gateway.subscription("subscription")).thenReturn(subscription("active",true));
        service.refreshCheckout("checkout"); // Recovers even if the process crashed before storing the Stripe session ID.
        assertThat(account.status()).isEqualTo("active");
        assertThat(account.subscriptionId()).isEqualTo("subscription");
        assertThat(service.canTakeOrders("cafe")).isTrue();
        when(gateway.subscription("subscription")).thenReturn(subscription("past_due",true));
        service.refreshSubscription("subscription");
        service.refreshCheckout("checkout");
        assertThat(account.status()).isEqualTo("past_due");
        assertThat(account.pastDueSince()).isNotNull();
        assertThat(service.canTakeOrders("cafe")).isTrue(); // J65: 3-day grace after a failed renewal
        when(gateway.subscription("subscription")).thenReturn(subscription("active",true));
        service.refreshSubscription("subscription");
        assertThat(service.canTakeOrders("cafe")).isTrue();
    }
    @Test void mismatchedPriceOrOwnerCannotActivate() {
        account=account.reserveCheckout(Instant.now().plusSeconds(3600).getEpochSecond());
        when(gateway.checkout("checkout")).thenReturn(checkout(true));
        when(gateway.subscription("subscription")).thenReturn(subscription("active",false));
        assertThatThrownBy(()->service.refreshCheckout("checkout")).isInstanceOf(IllegalArgumentException.class);
        assertThat(account.status()).isEqualTo("LOCAL_TRIAL");
        when(gateway.subscription("subscription")).thenReturn(new SubscriptionGateway.Subscription("subscription","customer","cafe","other","billing-key","active",9999999999L,0,false,true));
        assertThatThrownBy(()->service.refreshCheckout("checkout")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void cancelledOrUnpaidSubscriptionsCannotFallBackToUnusedTrial() {
        for(String state: new String[]{"canceled","unpaid","incomplete","incomplete_expired","paused","past_due"}) {
            account=account.subscribed("customer","subscription",state,Instant.now().plusSeconds(3600).getEpochSecond(),0,false);
            assertThat(service.canTakeOrders("cafe")).as(state).isFalse();
        }
        account=account.subscribed("customer","subscription","active",Instant.now().plusSeconds(3600).getEpochSecond(),0,true);
        assertThat(service.canTakeOrders("cafe")).isTrue(); // Scheduled cancellation keeps the paid period.
        assertThat(account.canTakeOrders(Instant.ofEpochSecond(account.periodEnd()))).isFalse();
    }
    @Test void activeSubscriptionUsesPortalInsteadOfAnotherCheckout() {
        account=account.subscribed("customer","subscription","active",9999999999L,0,false);
        when(gateway.subscription("subscription")).thenReturn(subscription("active",true));
        assertThatThrownBy(()->service.checkout("cafe","owner")).isInstanceOf(IllegalArgumentException.class);
        when(gateway.portal("customer", "cafe")).thenReturn("https://billing.stripe.com/example");
        assertThat(service.portal("cafe","owner")).isEqualTo("https://billing.stripe.com/example");
        verify(gateway,never()).createCheckout(any(),any(),anyString());
    }
    @Test void quoteRequiresRealContactAndThreeLocations() {
        assertThatThrownBy(()->service.requestGroupQuote("owner","invalid",3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.requestGroupQuote("owner","a@example.test",2)).isInstanceOf(IllegalArgumentException.class);
        service.requestGroupQuote("owner","a@example.test",3);
        verify(port).requestGroupQuote("owner","a@example.test",3);
    }
    @Test void webhookCompletingBetweenCheckoutPhasesReturnsBillingInsteadOfNullUrl() {
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        when(port.updateLocked(eq("cafe"),any())).thenAnswer(call->{
            if(calls.incrementAndGet()==2) account=account.checkout("checkout",null,9999999999L).subscribed("customer","subscription","active",9999999999L,0,false);
            account=call.<java.util.function.UnaryOperator<BillingAccount>>getArgument(1).apply(account);return account;
        });
        assertThat(service.checkout("cafe","owner")).isEqualTo("/owner/billing/cafe");
        verify(gateway,never()).createCheckout(any(),any(),anyString());
    }
    @Test void platformSettingsDelegatesToPort() {
        var settings = new es.brasatech.fastbite.domain.tenant.PlatformBillingSettings(5000, 20, 200);
        when(port.getPlatformSettings()).thenReturn(settings);
        assertThat(service.platformSettings()).isEqualTo(settings);
        service.updatePlatformSettings(settings);
        verify(port).updatePlatformSettings(settings);
        assertThatThrownBy(() -> service.updatePlatformSettings(new es.brasatech.fastbite.domain.tenant.PlatformBillingSettings(-1, 20, 200)))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void freePlanInProductionPausesOrdersUntilStripeChargesAreEnabledWhileSandboxStaysUsable() {
        var prodService = new SubscriptionService(port, gateway, new es.brasatech.fastbite.application.platform.PlatformEnvironment("production"), admins);
        var sandboxService = new SubscriptionService(port, gateway, new es.brasatech.fastbite.application.platform.PlatformEnvironment("sandbox"), admins);

        account = new BillingAccount("cafe", "owner", "billing-key", Instant.now(), "FREE", null, null, 0, 0, false, null, null, 0, 0, null, false);
        assertThat(prodService.canTakeOrders("cafe")).isFalse();
        assertThat(sandboxService.canTakeOrders("cafe")).isTrue();
        assertThat(account.displayStatus()).isEqualTo("Free Plan · Connect payments");

        account = new BillingAccount("cafe", "owner", "billing-key", Instant.now(), "FREE", null, null, 0, 0, false, null, null, 0, 0, "acct_123", false);
        assertThat(prodService.canTakeOrders("cafe")).isFalse();
        assertThat(sandboxService.canTakeOrders("cafe")).isTrue();

        account = new BillingAccount("cafe", "owner", "billing-key", Instant.now(), "FREE", null, null, 0, 0, false, null, null, 0, 0, "acct_123", true);
        assertThat(prodService.canTakeOrders("cafe")).isTrue();
        assertThat(sandboxService.canTakeOrders("cafe")).isTrue();
        assertThat(account.displayStatus()).isEqualTo("Free Plan (0€/mo)");
    }
    @Test void onlyOwnerCanSwitchPlanAndOnlyPlatformAdminCanExtendTrial() {
        assertThatThrownBy(() -> service.updateTenantPlan("cafe", "other", "FREE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("You do not own this location.");
        verify(port, never()).updateTenantPlan(anyString(), anyString());

        service.updateTenantPlan("cafe", "owner", "FREE");
        verify(port).updateTenantPlan("cafe", "FREE");

        // An owner cannot extend their own trial (or anyone else's)
        assertThatThrownBy(() -> service.extendTenantTrial("cafe", "owner", 14))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Only a platform administrator may extend a trial.");
        assertThatThrownBy(() -> service.extendTenantTrial("cafe", "other", 14))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Only a platform administrator may extend a trial.");
        verify(port, never()).extendTenantTrial(anyString(), anyInt());

        // Blank FASTBITE_PLATFORM_ADMINS means nobody is an admin
        var noAdmins = new es.brasatech.fastbite.application.platform.PlatformAdmins("   ,  ");
        assertThat(noAdmins.isAdmin("")).isFalse();
        assertThat(noAdmins.isAdmin("   ")).isFalse();
        assertThat(noAdmins.isAdmin(null)).isFalse();
        assertThat(noAdmins.isAdmin("brasatech")).isFalse();
        var serviceWithoutAdmins = new SubscriptionService(port, gateway,
                new es.brasatech.fastbite.application.platform.PlatformEnvironment("production"), noAdmins);
        assertThatThrownBy(() -> serviceWithoutAdmins.extendTenantTrial("cafe", "brasatech", 14))
                .isInstanceOf(IllegalArgumentException.class);

        // 1-180 days bound is enforced even for platform admins
        assertThatThrownBy(() -> service.extendTenantTrial("cafe", "brasatech", 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.extendTenantTrial("cafe", "brasatech", 181))
                .isInstanceOf(IllegalArgumentException.class);
        verify(port, never()).extendTenantTrial(anyString(), anyInt());

        // A platform admin can extend another owner's location
        service.extendTenantTrial("cafe", "brasatech", 14);
        verify(port).extendTenantTrial("cafe", 14);
    }

    @Test void expireCheckoutClearsMatchingSessionAndAllowsFreshAttempt() {
        account = account.checkout("cs_expired", "https://checkout.stripe.com/expired", Instant.now().minusSeconds(60).getEpochSecond());
        when(gateway.checkout("cs_expired")).thenReturn(new SubscriptionGateway.Checkout(
                "cs_expired", null, Instant.now().minusSeconds(60).getEpochSecond(), "cafe", null, false, "billing-key", "1"));

        service.expireCheckout("cs_expired");

        assertThat(account.checkoutId()).isNull();
        assertThat(account.checkoutUrl()).isNull();
        assertThat(account.checkoutExpires()).isZero();
    }

    @Test void resumeSubscriptionClearsCancelAtPeriodEnd() {
        long periodEnd = Instant.now().plus(20, ChronoUnit.DAYS).getEpochSecond();
        account = account.subscribed("customer", "subscription", "active", periodEnd, 0, true);
        when(gateway.resumeAtPeriodEnd("subscription")).thenReturn(new SubscriptionGateway.Subscription(
                "subscription", "customer", "cafe", "owner", "billing-key", "active", periodEnd, 0, false, true));

        service.resumeSubscription("cafe", "owner");

        assertThat(account.cancelAtPeriodEnd()).isFalse();
        assertThat(account.status()).isEqualTo("active");
        verify(gateway).resumeAtPeriodEnd("subscription");
    }

    @Test void updateTenantPlanToFreeIsBlockedWhileStripeSubscriptionActive() {
        long periodEnd = Instant.now().plus(20, ChronoUnit.DAYS).getEpochSecond();
        account = account.subscribed("customer", "subscription", "active", periodEnd, 0, false);

        assertThatThrownBy(() -> service.updateTenantPlan("cafe", "owner", "FREE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Cancel your active subscription before switching to the Free plan.");
        verify(port, never()).updateTenantPlan(anyString(), anyString());
    }

    @Test void listAllAccountsOverlaysSharedNifTrialEndDate() {
        NifTrialPort nifTrials = mock(NifTrialPort.class);
        var prodService = new SubscriptionService(port, gateway,
                new es.brasatech.fastbite.application.platform.PlatformEnvironment("production"),
                admins, nifTrials, java.time.Clock.systemUTC());
        Instant sharedEnd = Instant.now().plus(12, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        when(port.findAll()).thenReturn(java.util.List.of(account));
        when(nifTrials.findNifForTenant("cafe")).thenReturn(Optional.of("B12345678"));
        when(nifTrials.findByNif("B12345678")).thenReturn(Optional.of(
                new NifTrialPort.NifTrial("B12345678", sharedEnd.minus(30, ChronoUnit.DAYS), sharedEnd)));

        var all = prodService.listAllAccounts("brasatech");
        assertThat(all).hasSize(1);
        assertThat(all.getFirst().trialEndsAt()).isEqualTo(sharedEnd);
    }

    @Test void paymentFailureStartsTheThreeDayGraceAndPayingClearsIt() {
        java.util.concurrent.atomic.AtomicReference<Instant> now = new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-01T10:00:00Z"));
        java.time.Clock clock = new java.time.Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        var timed = new SubscriptionService(port, gateway, new es.brasatech.fastbite.application.platform.PlatformEnvironment("production"), admins, null, clock);
        long periodEnd = now.get().plus(25, ChronoUnit.DAYS).getEpochSecond();
        account = account.subscribed("customer", "subscription", "active", periodEnd, 0, false);
        when(gateway.subscription("subscription")).thenReturn(new SubscriptionGateway.Subscription("subscription", "customer",
                "cafe", "owner", "billing-key", "past_due", periodEnd, 0, false, true));

        timed.refreshSubscription("subscription");
        Instant failedAt = now.get();
        assertThat(account.status()).isEqualTo("past_due");
        assertThat(account.pastDueSince()).isEqualTo(failedAt);
        assertThat(timed.canTakeOrders("cafe")).isTrue();

        // A later event keeps the first failure date.
        now.set(failedAt.plus(1, ChronoUnit.DAYS));
        timed.refreshSubscription("subscription");
        assertThat(account.pastDueSince()).isEqualTo(failedAt);

        now.set(failedAt.plus(3, ChronoUnit.DAYS));
        assertThat(timed.canTakeOrders("cafe")).isFalse();

        when(gateway.subscription("subscription")).thenReturn(subscription("active", true));
        timed.refreshSubscription("subscription");
        assertThat(account.pastDueSince()).isNull();
        assertThat(timed.canTakeOrders("cafe")).isTrue();
    }
    @Test void pastDueGraceDayBoundaries() {
        Instant since = Instant.parse("2026-12-01T10:00:00Z");
        long periodEnd = since.plus(30, ChronoUnit.DAYS).getEpochSecond();
        BillingAccount pastDue = account.subscribed("customer", "subscription", "past_due", periodEnd, 0, false).withPastDueSince(since);
        assertThat(pastDue.canTakeOrders(since, true)).as("day 0").isTrue();
        assertThat(pastDue.canTakeOrders(since.plus(2, ChronoUnit.DAYS), true)).as("day 2").isTrue();
        assertThat(pastDue.canTakeOrders(since.plus(3, ChronoUnit.DAYS).minusSeconds(1), true)).as("just before day 3").isTrue();
        assertThat(pastDue.canTakeOrders(since.plus(3, ChronoUnit.DAYS), true)).as("day 3").isFalse();
        assertThat(pastDue.pastDueGraceEndsAt()).isEqualTo(since.plus(3, ChronoUnit.DAYS));
        assertThat(pastDue.computePausedSince(since.plus(5, ChronoUnit.DAYS))).isEqualTo(since.plus(3, ChronoUnit.DAYS));
        // Without a recorded failure date (or for unpaid) orders stay paused, as before J65.
        assertThat(account.subscribed("customer", "subscription", "past_due", periodEnd, 0, false).canTakeOrders(since, true)).isFalse();
        assertThat(pastDue.subscribed("customer", "subscription", "unpaid", periodEnd, 0, false).canTakeOrders(since, true)).isFalse();
    }
    @Test void outOfOrderAndLateSubscriptionEventsRefetchCurrentState() {
        long periodEnd = Instant.now().plus(20, ChronoUnit.DAYS).getEpochSecond();
        account = account.subscribed("customer", "subscription", "active", periodEnd, 0, false);
        // Stripe's current state is "canceled": the deletion arrives first, the older "updated" afterwards.
        when(gateway.subscription("subscription")).thenReturn(subscription("canceled", true));
        service.refreshSubscription("subscription");
        service.refreshSubscription("subscription");
        assertThat(account.status()).isEqualTo("canceled");
        assertThat(account.subscriptionId()).isEqualTo("subscription");
        assertThat(service.canTakeOrders("cafe")).isFalse();
    }
    @Test void cancelledSubscriptionCanResubscribeWithTheSameCustomerInANewCheckout() {
        account = account.subscribed("customer", "subscription", "canceled", Instant.now().minusSeconds(60).getEpochSecond(), 0, false);
        when(gateway.subscription("subscription")).thenReturn(subscription("canceled", true));
        when(gateway.createCheckout(any(),any(),anyString())).thenAnswer(call -> {
            BillingAccount sent = call.getArgument(0);
            assertThat(sent.customerId()).isEqualTo("customer");
            return new SubscriptionGateway.Checkout("cs_again", "https://checkout.stripe.com/again",
                    Instant.now().getEpochSecond() + 3600, "cafe", null, false, "billing-key", "1");
        });

        assertThat(service.checkout("cafe", "owner")).isEqualTo("https://checkout.stripe.com/again");

        when(gateway.checkout("cs_again")).thenReturn(new SubscriptionGateway.Checkout("cs_again", null,
                Instant.now().getEpochSecond() + 3600, "cafe", "sub_again", true, "billing-key", "1"));
        when(gateway.subscription("sub_again")).thenReturn(new SubscriptionGateway.Subscription("sub_again", "customer",
                "cafe", "owner", "billing-key", "active", Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond(), 0, false, true));
        service.refreshCheckout("cs_again");

        assertThat(account.subscriptionId()).isEqualTo("sub_again");
        assertThat(account.status()).isEqualTo("active");
        assertThat(service.canTakeOrders("cafe")).isTrue();
    }

    @Test void aLateEventOfTheOldSubscriptionCannotOverwriteTheNewOne() {
        long periodEnd = Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond();
        account = account.checkout("cs_new", null, 0).subscribed("customer", "sub_new", "active", periodEnd, 0, false);
        when(gateway.subscription("sub_old")).thenReturn(new SubscriptionGateway.Subscription("sub_old", "customer",
                "cafe", "owner", "billing-key", "canceled", periodEnd, 0, false, true));
        when(gateway.checkout("cs_new")).thenReturn(new SubscriptionGateway.Checkout("cs_new", null, 0, "cafe", "sub_new", true, "billing-key", "1"));

        service.refreshSubscription("sub_old");

        assertThat(account.subscriptionId()).isEqualTo("sub_new");
        assertThat(account.status()).isEqualTo("active");
    }

    @Test void customerPortalReturnsToTheLocationsBillingPage() {
        account = account.subscribed("customer", "subscription", "active", Instant.now().plus(5, ChronoUnit.DAYS).getEpochSecond(), 0, false);
        when(gateway.portal("customer", "cafe")).thenReturn("https://billing.stripe.com/session");
        assertThat(service.portal("cafe", "owner")).isEqualTo("https://billing.stripe.com/session");
        verify(gateway).portal("customer", "cafe");
    }

    @Test void aRefreshWhoseStripeReadWentStaleWhileAnotherOneWroteReadsStripeAgain() {
        long periodEnd = Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond();
        account = account.subscribed("customer", "subscription", "trialing", periodEnd, 0, false);
        when(port.findTenantBySubscription("subscription")).thenReturn(Optional.of("cafe"));
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        when(gateway.subscription("subscription")).thenAnswer(call -> {
            if (reads.incrementAndGet() == 1) {
                // While this read is in flight, a concurrent refresh stores Stripe's newer state ...
                account = account.subscribed("customer", "subscription", "active", periodEnd, 0, true);
                // ... and this read is the older one
                return subscription("trialing", true);
            }
            return new SubscriptionGateway.Subscription("subscription", "customer", "cafe", "owner", "billing-key",
                    "active", periodEnd, 0, true, true);
        });

        service.refreshSubscription("subscription");

        assertThat(reads.get()).isEqualTo(2);
        assertThat(account.status()).isEqualTo("active");
        assertThat(account.cancelAtPeriodEnd()).isTrue();
    }

    @Test void aRowThatKeepsChangingFailsTheRefreshAfterThreeReadsSoStripeRetriesIt() {
        long periodEnd = Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond();
        account = account.subscribed("customer", "subscription", "trialing", periodEnd, 0, false);
        when(port.findTenantBySubscription("subscription")).thenReturn(Optional.of("cafe"));
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        when(gateway.subscription("subscription")).thenAnswer(call -> {
            account = account.subscribed("customer", "subscription", "active", periodEnd + reads.incrementAndGet(), 0, false);
            return subscription("trialing", true);
        });

        assertThatThrownBy(() -> service.refreshSubscription("subscription")).isInstanceOf(IllegalStateException.class);
        assertThat(reads.get()).isEqualTo(SubscriptionService.STALE_RETRIES);
        assertThat(account.status()).isEqualTo("active");
    }

    @Test void aCheckoutRefreshAlsoRereadsStripeWhenTheRowChangedMeanwhile() {
        when(gateway.checkout("checkout")).thenReturn(checkout(true));
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        account = account.checkout("checkout", null, 0);
        when(gateway.subscription("subscription")).thenAnswer(call -> {
            if (reads.incrementAndGet() == 1) {
                account = account.subscribed("customer", "subscription", "active", 0, 0, true);
                return subscription("trialing", true);
            }
            return new SubscriptionGateway.Subscription("subscription", "customer", "cafe", "owner", "billing-key",
                    "active", Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond(), 0, true, true);
        });

        service.refreshCheckout("checkout");

        assertThat(reads.get()).isEqualTo(2);
        assertThat(account.status()).isEqualTo("active");
        assertThat(account.cancelAtPeriodEnd()).isTrue();
    }
}
