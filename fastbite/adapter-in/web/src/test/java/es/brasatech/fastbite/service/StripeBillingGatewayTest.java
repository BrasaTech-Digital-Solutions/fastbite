package es.brasatech.fastbite.service;

import com.stripe.model.Price;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.checkout.SessionCreateParams;
import es.brasatech.fastbite.application.tenant.SubscriptionPlanService;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StripeBillingGatewayTest {
    private final SubscriptionPlanService plans = mock(SubscriptionPlanService.class);
    private static PlanPrice version(String id, int number, String stripeTestPriceId, boolean active) {
        return new PlanPrice(id, "RESTAURANT", number, "eur", 4900, "month", "exclusive",
                stripeTestPriceId == null ? null : "fastbite_plan_restaurant", stripeTestPriceId,
                null, null, PlanPrice.lookupKey("RESTAURANT", number), active, Instant.now(), "V57");
    }
    private static PlanPrice v1() { return version("v1", 1, "price_restaurant", true); }
    private StripeBillingGateway gateway(Clock clock) {
        return new StripeBillingGateway("sk_test_unit", "https://fastbite.example", false, clock, plans);
    }
    private Price price() {
        var price=new Price(); price.setId("price_restaurant"); price.setActive(true); price.setCurrency("eur"); price.setUnitAmount(4900L); price.setTaxBehavior("exclusive");
        var recurring=new Price.Recurring(); recurring.setInterval("month"); recurring.setIntervalCount(1L); price.setRecurring(recurring); return price;
    }
    private BillingAccount account() {
        return new BillingAccount("cafe","owner","key",Instant.now(),"LOCAL_TRIAL",null,null,0,0,false,null,null,0,0)
                .reserveCheckout(Instant.now().getEpochSecond()+23*3600);
    }
    @Test void createsRecurringCheckoutWithServerPriceAndDurableMetadata() throws Exception {
        try(var prices=mockStatic(Price.class);var sessions=mockStatic(Session.class)) {
            prices.when(()->Price.retrieve(eq("price_restaurant"),any(RequestOptions.class))).thenReturn(price());
            sessions.when(()->Session.create(any(SessionCreateParams.class),any(RequestOptions.class))).thenAnswer(call->{
                SessionCreateParams params=call.getArgument(0); RequestOptions options=call.getArgument(1);
                assertThat(params.getMode()).isEqualTo(SessionCreateParams.Mode.SUBSCRIPTION);
                assertThat(params.getLineItems()).hasSize(1);
                assertThat(params.getLineItems().getFirst().getPrice()).isEqualTo("price_restaurant");
                assertThat(params.getLineItems().getFirst().getQuantity()).isEqualTo(1);
                assertThat(params.getMetadata()).containsEntry("plan","RESTAURANT").containsEntry("planVersion","1").containsEntry("billingKey","key").containsEntry("checkoutAttempt","1");
                assertThat(params.getSubscriptionData().getMetadata()).isEqualTo(params.getMetadata());
                assertThat(params.getSuccessUrl()).isEqualTo("https://fastbite.example/owner/billing/cafe?checkout=returned");
                assertThat(options.getIdempotencyKey()).isEqualTo("durable-attempt");
                assertThat(params.getSubscriptionData().getTrialPeriodDays()).isNull(); // Trial is local, purchase starts now.
                var session=new Session();session.setId("checkout");session.setUrl("https://checkout.stripe.com/example");session.setExpiresAt(params.getExpiresAt());return session;
            });
            var gateway=gateway(Clock.systemUTC());
            assertThat(gateway.createCheckout(account(),v1(),"durable-attempt").id()).isEqualTo("checkout");
        }
    }
    @Test void rejectsWrongAmountCurrencyRecurrenceAndTaxBehavior() {
        var p=price();assertThat(StripeBillingGateway.validPrice(p,v1())).isTrue();
        p.setUnitAmount(2900L);assertThat(StripeBillingGateway.validPrice(p,v1())).isFalse();
        p=price();p.setCurrency("usd");assertThat(StripeBillingGateway.validPrice(p,v1())).isFalse();
        p=price();p.getRecurring().setInterval("year");assertThat(StripeBillingGateway.validPrice(p,v1())).isFalse();
        p=price();p.getRecurring().setIntervalCount(2L);assertThat(StripeBillingGateway.validPrice(p,v1())).isFalse();
        p=price();p.setTaxBehavior("inclusive");assertThat(StripeBillingGateway.validPrice(p,v1())).isFalse();
        // The stored version's terms decide, not one plan's constants: a VAT-included yearly version
        var yearly=new PlanPrice("v2","RESTAURANT",2,"eur",52900,"year","inclusive",null,"price_y",null,null,PlanPrice.lookupKey("RESTAURANT",2),true,Instant.now(),"admin");
        p=price();p.setUnitAmount(52900L);p.setTaxBehavior("inclusive");p.getRecurring().setInterval("year");
        assertThat(StripeBillingGateway.validPrice(p,yearly)).isTrue();
        assertThat(new StripeBillingGateway("","https://fastbite.example",false,Clock.systemUTC(),plans).configured()).isFalse();
        // No price to configure any more: the secret key is enough
        assertThat(gateway(Clock.systemUTC()).configured()).isTrue();
    }

    @Test void setsTrialEndWhenLocalTrialHasMoreThan48HoursRemaining() {
        Instant now = Instant.parse("2026-11-20T12:00:00Z");
        var gateway = gateway(Clock.fixed(now, ZoneOffset.UTC));

        // 10 days into 30-day trial (20 days remaining > 48h) -> trial_end preserved
        BillingAccount plentyLeft = new BillingAccount("cafe", "owner", "key", now.minus(10, ChronoUnit.DAYS),
                "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0)
                .reserveCheckout(now.plusSeconds(23 * 3600).getEpochSecond());
        SessionCreateParams paramsPlenty = gateway.buildCheckoutParams(plentyLeft, v1());
        assertThat(paramsPlenty.getSubscriptionData().getTrialEnd())
                .isEqualTo(plentyLeft.trialEndsAt().getEpochSecond());

        // 29 days into 30-day trial (24h remaining <= 48h) -> no trial_end
        BillingAccount under48h = new BillingAccount("cafe", "owner", "key", now.minus(29, ChronoUnit.DAYS),
                "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0)
                .reserveCheckout(now.plusSeconds(23 * 3600).getEpochSecond());
        assertThat(gateway.buildCheckoutParams(under48h, v1()).getSubscriptionData().getTrialEnd()).isNull();

        // Trial not started yet (trialStartedAt == null) -> no trial_end
        BillingAccount notStarted = new BillingAccount("cafe", "owner", "key", null,
                "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0)
                .reserveCheckout(now.plusSeconds(23 * 3600).getEpochSecond());
        assertThat(gateway.buildCheckoutParams(notStarted, v1()).getSubscriptionData().getTrialEnd()).isNull();

        // Non-trial (FREE) -> no trial_end
        BillingAccount freePlan = new BillingAccount("cafe", "owner", "key", now,
                "FREE", null, null, 0, 0, false, null, null, 0, 0)
                .reserveCheckout(now.plusSeconds(23 * 3600).getEpochSecond());
        assertThat(gateway.buildCheckoutParams(freePlan, v1()).getSubscriptionData().getTrialEnd()).isNull();
    }

    @Test void resubscribingWithTheSameCustomerLetsCheckoutUpdateItsNameAndAddress() {
        Instant now = Instant.parse("2026-11-20T12:00:00Z");
        var gateway = gateway(Clock.fixed(now, ZoneOffset.UTC));
        BillingAccount canceled = new BillingAccount("cafe", "owner", "key", now.minus(40, ChronoUnit.DAYS),
                "canceled", "cus_existing", "sub_old", 0, 0, false, null, null, 0, 1)
                .reserveCheckout(now.plusSeconds(23 * 3600).getEpochSecond());
        SessionCreateParams params = gateway.buildCheckoutParams(canceled, v1());
        assertThat(params.getCustomer()).isEqualTo("cus_existing");
        assertThat(params.getCustomerUpdate().getName()).isEqualTo(SessionCreateParams.CustomerUpdate.Name.AUTO);
        assertThat(params.getCustomerUpdate().getAddress()).isEqualTo(SessionCreateParams.CustomerUpdate.Address.AUTO);
        assertThat(params.getTaxIdCollection().getEnabled()).isTrue();

        BillingAccount first = new BillingAccount("cafe", "owner", "key", now.minus(1, ChronoUnit.DAYS),
                "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0)
                .reserveCheckout(now.plusSeconds(23 * 3600).getEpochSecond());
        assertThat(gateway.buildCheckoutParams(first, v1()).getCustomerUpdate()).isNull();
    }

    private static com.stripe.model.Subscription subscription(String priceId, String planMetadata) {
        var price = new Price(); price.setId(priceId); price.setActive(true); price.setCurrency("eur"); price.setUnitAmount(4900L);
        price.setTaxBehavior("exclusive");
        var recurring = new Price.Recurring(); recurring.setInterval("month"); recurring.setIntervalCount(1L); price.setRecurring(recurring);
        var item = new com.stripe.model.SubscriptionItem(); item.setPrice(price); item.setQuantity(1L);
        var items = new com.stripe.model.SubscriptionItemCollection(); items.setData(java.util.List.of(item));
        var s = new com.stripe.model.Subscription(); s.setId("sub_1"); s.setCustomer("cus_1"); s.setStatus("active"); s.setItems(items);
        s.setMetadata(java.util.Map.of("type", "PLATFORM_SUBSCRIPTION", "plan", planMetadata, "tenantId", "cafe",
                "ownerUsername", "owner", "billingKey", "key"));
        return s;
    }

    @Test void recognisesASubscriptionSoldWithAnOldVersionsPrice() {
        // v1 is no longer sold (v2 is current) but its subscribers keep it
        var old = version("v1", 1, "price_old_v1", false);
        when(plans.priceByStripeId("price_old_v1")).thenReturn(java.util.Optional.of(old));
        var mapped = gateway(Clock.systemUTC()).mapSubscription(subscription("price_old_v1", "RESTAURANT"));
        assertThat(mapped.supportedPrice()).isTrue();
        assertThat(mapped.plan()).isEqualTo("RESTAURANT");
        assertThat(mapped.planPriceId()).isEqualTo("v1");
    }

    @Test void refusesAPriceFastBiteDidNotCreateOrOfAnotherPlan() {
        when(plans.priceByStripeId("price_unknown")).thenReturn(java.util.Optional.empty());
        var unknown = gateway(Clock.systemUTC()).mapSubscription(subscription("price_unknown", "RESTAURANT"));
        assertThat(unknown.supportedPrice()).isFalse();
        assertThat(unknown.plan()).isNull();
        when(plans.priceByStripeId("price_restaurant")).thenReturn(java.util.Optional.of(v1()));
        // The metadata names another plan than the price's version
        assertThat(gateway(Clock.systemUTC()).mapSubscription(subscription("price_restaurant", "PLUS")).supportedPrice()).isFalse();
    }

    @Test void checkoutRefusesAVersionWithoutStripePriceOrWithChangedTerms() throws Exception {
        assertThatThrownBy(() -> gateway(Clock.systemUTC()).createCheckout(account(), version("v1", 1, null, true), "k"))
                .isInstanceOf(IllegalStateException.class);
        try (var prices = mockStatic(Price.class)) {
            var changed = price(); changed.setUnitAmount(5900L);
            prices.when(() -> Price.retrieve(eq("price_restaurant"), any(RequestOptions.class))).thenReturn(changed);
            assertThatThrownBy(() -> gateway(Clock.systemUTC()).createCheckout(account(), v1(), "k"))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void liveGatewayUsesLivePriceIdAndNeverFallsBackToTestPriceId() {
        var liveGateway = new StripeBillingGateway("sk_live_unit", "https://fastbite.example", false, Clock.systemUTC(), plans);
        // Only test price stored: live checkout must refuse rather than sending a test price id
        assertThatThrownBy(() -> liveGateway.createCheckout(account(), v1(), "k"))
                .isInstanceOf(IllegalStateException.class);

        // Both test and live stored: live checkout uses the live price id
        var both = v1().withStripe(StripeMode.LIVE, "fastbite_plan_restaurant", "price_live_restaurant");
        try (var prices = mockStatic(Price.class); var sessions = mockStatic(Session.class)) {
            var livePrice = price();
            livePrice.setId("price_live_restaurant");
            prices.when(() -> Price.retrieve(eq("price_live_restaurant"), any(RequestOptions.class))).thenReturn(livePrice);
            sessions.when(() -> Session.create(any(SessionCreateParams.class), any(RequestOptions.class))).thenAnswer(call -> {
                SessionCreateParams params = call.getArgument(0);
                assertThat(params.getLineItems().getFirst().getPrice()).isEqualTo("price_live_restaurant");
                var session = new Session(); session.setId("cs_live"); session.setUrl("https://checkout.stripe.com/live");
                session.setExpiresAt(params.getExpiresAt());
                return session;
            });
            assertThat(liveGateway.createCheckout(account(), both, "live-attempt").id()).isEqualTo("cs_live");
        }
    }
}
