package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Checkout and subscriptions with plans as data. */
class SubscriptionServicePlansTest {
    BillingPort billing = mock(BillingPort.class);
    SubscriptionGateway gateway = mock(SubscriptionGateway.class);
    InMemorySubscriptionPlanPort port = new InMemorySubscriptionPlanPort();
    SubscriptionPlanServiceTest.FakeStripe stripe = new SubscriptionPlanServiceTest.FakeStripe();
    SubscriptionPlanService plans = new SubscriptionPlanService(port, stripe, new PlatformAdmins("brasatech"), null, null);
    SubscriptionService service = new SubscriptionService(billing, gateway, new PlatformEnvironment("production"), new PlatformAdmins("brasatech"));
    BillingAccount account;

    @BeforeEach void setup() {
        service.setPlans(plans);
        when(gateway.configured()).thenReturn(true);
        account = new BillingAccount("cafe", "owner", "billing-key", Instant.now(), "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0);
        when(billing.find("cafe")).thenAnswer(call -> Optional.of(account));
        when(billing.findTenantBySubscription("sub_1")).thenAnswer(call -> Optional.ofNullable("sub_1".equals(account.subscriptionId()) ? "cafe" : null));
        when(billing.updateLocked(eq("cafe"), any())).thenAnswer(call -> {
            account = call.<java.util.function.UnaryOperator<BillingAccount>>getArgument(1).apply(account);
            return account;
        });
        plans.createPlan("brasatech", new SubscriptionPlanService.NewPlan("PLUS", "Plus", null, null, 30, 20, Set.of()));
        plans.addPrice("brasatech", "PLUS", 7900, "month", "exclusive");
    }

    private static SubscriptionGateway.Checkout open(String id, String plan) {
        return new SubscriptionGateway.Checkout(id, "https://checkout.stripe.com/" + id, Instant.now().getEpochSecond() + 3600,
                "cafe", null, false, "billing-key", "1", plan);
    }

    @Test void checkoutUsesTheChosenPlansVersionWithItsStripePriceCreatedLazily() {
        when(gateway.createCheckout(any(), any(), anyString())).thenReturn(open("cs_1", "RESTAURANT"));
        service.checkout("cafe", "owner");
        var price = ArgumentCaptor.forClass(PlanPrice.class);
        verify(gateway).createCheckout(any(), price.capture(), eq("fastbite-subscription-billing-key-1"));
        assertThat(price.getValue().planCode()).isEqualTo("RESTAURANT");
        assertThat(price.getValue().stripePriceId(StripeMode.TEST)).isEqualTo("price_test_fastbite_restaurant_v1");
        // PLUS v1 was created when the admin added it; Restaurant v1 only now, at its first checkout
        assertThat(stripe.created).containsExactly("test:fastbite_plus_v1", "test:fastbite_restaurant_v1");
    }

    @Test void checkoutAfterLiveKeySwitchCreatesAndPassesLivePriceLeavingTestPriceIntact() {
        when(gateway.createCheckout(any(), any(), anyString())).thenReturn(open("cs_live_1", "RESTAURANT"));
        // Pre-populate TEST price
        plans.checkoutPrice("RESTAURANT");
        // Switch gateway to LIVE mode and run checkout
        stripe.mode = StripeMode.LIVE;
        service.checkout("cafe", "owner", "RESTAURANT");
        var price = ArgumentCaptor.forClass(PlanPrice.class);
        verify(gateway).createCheckout(any(), price.capture(), eq("fastbite-subscription-billing-key-1"));
        assertThat(price.getValue().stripeTestPriceId()).isEqualTo("price_test_fastbite_restaurant_v1");
        assertThat(price.getValue().stripeLivePriceId()).isEqualTo("price_live_fastbite_restaurant_v1");
    }

    @Test void choosingAnotherPlanClosesTheOpenCheckoutFirst() {
        when(gateway.createCheckout(any(), any(), anyString())).thenReturn(open("cs_1", "RESTAURANT"), open("cs_2", "PLUS"));
        when(gateway.checkout("cs_1")).thenReturn(open("cs_1", "RESTAURANT"));
        service.checkout("cafe", "owner", "RESTAURANT");
        // The same plan again reuses the open checkout
        assertThat(service.checkout("cafe", "owner", "RESTAURANT")).endsWith("cs_1");
        verify(gateway, never()).expireCheckout(anyString());
        assertThat(service.checkout("cafe", "owner", "PLUS")).endsWith("cs_2");
        verify(gateway).expireCheckout("cs_1");
        assertThat(account.attempt()).isEqualTo(2);
    }

    @Test void aLiveSubscriptionNamesTheLocationsPlanAndVersion() {
        account = account.checkout("cs_1", "https://checkout.stripe.com/cs_1", Instant.now().getEpochSecond() + 3600);
        String plusV1 = plans.currentPrice("PLUS").orElseThrow().id();
        when(gateway.checkout("cs_1")).thenReturn(new SubscriptionGateway.Checkout("cs_1", null, 0, "cafe", "sub_1", true, "billing-key", "0", "PLUS"));
        when(gateway.subscription("sub_1")).thenReturn(new SubscriptionGateway.Subscription("sub_1", "cus_1", "cafe", "owner",
                "billing-key", "active", Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond(), 0, false, true, "PLUS", plusV1));
        service.refreshCheckout("cs_1");
        assertThat(account.status()).isEqualTo("active");
        assertThat(port.locationPlan).containsEntry("cafe", "PLUS");
        assertThat(port.linkedPrice).containsEntry("cafe", plusV1);
    }

    @Test void ownersSwitchOnlyToFreeOrAPlanOnOffer() {
        plans.setPlanFlags("brasatech", "PLUS", true, true);
        assertThatThrownBy(() -> service.updateTenantPlan("cafe", "owner", "PLUS")).hasMessage("Invalid restaurant plan.");
        assertThatThrownBy(() -> service.updateTenantPlan("cafe", "owner", "Enterprise")).hasMessage("Invalid restaurant plan.");
        service.updateTenantPlan("cafe", "owner", "RESTAURANT");
        service.updateTenantPlan("cafe", "owner", "FREE");
        verify(billing).updateTenantPlan("cafe", "RESTAURANT");
        verify(billing).updateTenantPlan("cafe", "FREE");
    }

    @Test void aLiveSubscriptionCannotLendAnotherPaidPlansFeatures() {
        String restaurantV1 = plans.currentPrice("RESTAURANT").orElseThrow().id();
        port.linkSubscription("cafe", "RESTAURANT", restaurantV1);
        account = account.subscribed("cus_1", "sub_1", "active", Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond(), 0, false);
        assertThatThrownBy(() -> service.updateTenantPlan("cafe", "owner", "PLUS")).hasMessage(SubscriptionService.SWITCH_PAID_PLAN);
        service.updateTenantPlan("cafe", "owner", "RESTAURANT");
        verify(billing, never()).updateTenantPlan("cafe", "PLUS");
        verify(billing).updateTenantPlan("cafe", "RESTAURANT");
    }
}
