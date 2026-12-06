package es.brasatech.fastbite.service;

import com.stripe.exception.InvalidRequestException;
import com.stripe.model.Price;
import com.stripe.model.PriceCollection;
import com.stripe.model.Product;
import com.stripe.net.RequestOptions;
import com.stripe.param.PriceCreateParams;
import com.stripe.param.PriceListParams;
import com.stripe.param.ProductCreateParams;
import es.brasatech.fastbite.domain.tenant.PlanDefinition;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import es.brasatech.fastbite.domain.tenant.StripeMode;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

class StripePlanPriceGatewayTest {
    private static final PlanDefinition RESTAURANT = new PlanDefinition("RESTAURANT", "Restaurante", "Restaurant",
            "Restaurante", "BASE", "LOCATION", true, false, 10, 30, Set.of(), Instant.now(), "V57");
    private static final PlanPrice V1 = new PlanPrice("v1", "RESTAURANT", 1, "eur", 4900, "month", "exclusive",
            null, null, null, null, "fastbite_restaurant_v1", true, Instant.now(), "V57");

    private static Price stripePrice(String id, long amount, boolean active) {
        var price = new Price(); price.setId(id); price.setProduct("fastbite_plan_restaurant"); price.setActive(active);
        price.setCurrency("eur"); price.setUnitAmount(amount); price.setTaxBehavior("exclusive");
        var recurring = new Price.Recurring(); recurring.setInterval("month"); recurring.setIntervalCount(1L);
        price.setRecurring(recurring);
        return price;
    }

    private static PriceCollection listOf(Price... prices) {
        var collection = new PriceCollection(); collection.setData(List.of(prices)); return collection;
    }

    @Test void anExistingPriceWithTheLookupKeyIsReusedAndNothingIsCreated() {
        try (var prices = mockStatic(Price.class); var products = mockStatic(Product.class)) {
            prices.when(() -> Price.list(any(PriceListParams.class), any(RequestOptions.class))).thenAnswer(call -> {
                PriceListParams params = call.getArgument(0);
                assertThat(params.getLookupKeys()).containsExactly("fastbite_restaurant_v1");
                return listOf(stripePrice("price_existing", 4900, true));
            });
            var ids = new StripePlanPriceGateway("sk_test_unit", "").ensure(RESTAURANT, V1);
            assertThat(ids.priceId()).isEqualTo("price_existing");
            assertThat(ids.productId()).isEqualTo("fastbite_plan_restaurant");
            prices.verify(() -> Price.create(any(PriceCreateParams.class), any(RequestOptions.class)), never());
            products.verify(() -> Product.create(any(ProductCreateParams.class), any(RequestOptions.class)), never());
        }
    }

    @Test void aMissingPriceIsCreatedOnceWithLookupKeyTermsAndIdempotencyKeys() {
        try (var prices = mockStatic(Price.class); var products = mockStatic(Product.class)) {
            prices.when(() -> Price.list(any(PriceListParams.class), any(RequestOptions.class))).thenReturn(listOf());
            products.when(() -> Product.retrieve(eq("fastbite_plan_restaurant"), any(RequestOptions.class)))
                    .thenThrow(new InvalidRequestException("No such product", "id", "req_1", "resource_missing", 404, null));
            products.when(() -> Product.create(any(ProductCreateParams.class), any(RequestOptions.class))).thenAnswer(call -> {
                ProductCreateParams params = call.getArgument(0);
                RequestOptions options = call.getArgument(1);
                assertThat(params.getId()).isEqualTo("fastbite_plan_restaurant");
                assertThat(params.getName()).isEqualTo("FastBite Restaurante");
                assertThat(params.getMetadata()).containsEntry("fastbite_plan", "RESTAURANT");
                assertThat(options.getIdempotencyKey()).isEqualTo("fastbite-plan-product-test-fastbite_plan_restaurant");
                var product = new Product(); product.setId(params.getId()); return product;
            });
            prices.when(() -> Price.create(any(PriceCreateParams.class), any(RequestOptions.class))).thenAnswer(call -> {
                PriceCreateParams params = call.getArgument(0);
                RequestOptions options = call.getArgument(1);
                assertThat(params.getProduct()).isEqualTo("fastbite_plan_restaurant");
                assertThat(params.getCurrency()).isEqualTo("eur");
                assertThat(params.getUnitAmount()).isEqualTo(4900L);
                assertThat(params.getTaxBehavior()).isEqualTo(PriceCreateParams.TaxBehavior.EXCLUSIVE);
                assertThat(params.getRecurring().getInterval()).isEqualTo(PriceCreateParams.Recurring.Interval.MONTH);
                assertThat(params.getRecurring().getIntervalCount()).isEqualTo(1L);
                assertThat(params.getLookupKey()).isEqualTo("fastbite_restaurant_v1");
                assertThat(params.getTransferLookupKey()).isFalse();
                assertThat(options.getIdempotencyKey()).isEqualTo("fastbite-plan-price-test-v1");
                return stripePrice("price_created", 4900, true);
            });
            var ids = new StripePlanPriceGateway("sk_test_unit", "").ensure(RESTAURANT, V1);
            assertThat(ids.priceId()).isEqualTo("price_created");
            prices.verify(() -> Price.create(any(PriceCreateParams.class), any(RequestOptions.class)), times(1));
        }
    }

    @Test void liveModeUsesLiveIdempotencyKeysSoTestAndLiveNeverCollide() {
        try (var prices = mockStatic(Price.class); var products = mockStatic(Product.class)) {
            prices.when(() -> Price.list(any(PriceListParams.class), any(RequestOptions.class))).thenReturn(listOf());
            products.when(() -> Product.retrieve(eq("fastbite_plan_restaurant"), any(RequestOptions.class)))
                    .thenThrow(new InvalidRequestException("No such product", "id", "req_1", "resource_missing", 404, null));
            products.when(() -> Product.create(any(ProductCreateParams.class), any(RequestOptions.class))).thenAnswer(call -> {
                RequestOptions options = call.getArgument(1);
                assertThat(options.getIdempotencyKey()).isEqualTo("fastbite-plan-product-live-fastbite_plan_restaurant");
                var product = new Product(); product.setId("fastbite_plan_restaurant"); return product;
            });
            prices.when(() -> Price.create(any(PriceCreateParams.class), any(RequestOptions.class))).thenAnswer(call -> {
                RequestOptions options = call.getArgument(1);
                assertThat(options.getIdempotencyKey()).isEqualTo("fastbite-plan-price-live-v1");
                return stripePrice("price_live_created", 4900, true);
            });
            var gateway = new StripePlanPriceGateway("sk_live_unit", "");
            assertThat(gateway.configured()).isTrue();
            assertThat(gateway.mode()).contains(StripeMode.LIVE);
            assertThat(gateway.ensure(RESTAURANT, V1).priceId()).isEqualTo("price_live_created");
        }
    }

    @Test void aLookupKeyPriceWithOtherTermsIsNotUsedNorReplaced() {
        try (var prices = mockStatic(Price.class)) {
            prices.when(() -> Price.list(any(PriceListParams.class), any(RequestOptions.class)))
                    .thenReturn(listOf(stripePrice("price_other", 5900, true)));
            assertThatThrownBy(() -> new StripePlanPriceGateway("sk_test_unit", "").ensure(RESTAURANT, V1))
                    .isInstanceOf(IllegalStateException.class);
            prices.verify(() -> Price.create(any(PriceCreateParams.class), any(RequestOptions.class)), never());
        }
    }

    @Test void theConfiguredRestaurantPriceIsAdoptedForV1WhenItHasV1sTermsOtherwiseIgnored() {
        try (var prices = mockStatic(Price.class)) {
            prices.when(() -> Price.retrieve(eq("price_env"), any(RequestOptions.class))).thenReturn(stripePrice("price_env", 4900, true));
            var gateway = new StripePlanPriceGateway("sk_test_unit", "price_env");
            assertThat(gateway.legacyRestaurantPriceId()).isEqualTo("price_env");
            assertThat(gateway.ensure(RESTAURANT, V1).priceId()).isEqualTo("price_env");
            prices.verify(() -> Price.list(any(PriceListParams.class), any(RequestOptions.class)), never());
        }
        try (var prices = mockStatic(Price.class)) {
            prices.when(() -> Price.retrieve(eq("price_env"), any(RequestOptions.class))).thenReturn(stripePrice("price_env", 2900, true));
            prices.when(() -> Price.list(any(PriceListParams.class), any(RequestOptions.class)))
                    .thenReturn(listOf(stripePrice("price_lookup", 4900, true)));
            assertThat(new StripePlanPriceGateway("sk_test_unit", "price_env").ensure(RESTAURANT, V1).priceId())
                    .isEqualTo("price_lookup");
        }
    }

    @Test void withoutASecretKeyOrWithUnrecognisedPrefixNothingIsCalled() {
        var gateway = new StripePlanPriceGateway("", "");
        assertThat(gateway.configured()).isFalse();
        assertThat(gateway.mode()).isEmpty();
        assertThat(gateway.legacyRestaurantPriceId()).isNull();
        assertThatThrownBy(() -> gateway.ensure(RESTAURANT, V1)).isInstanceOf(IllegalStateException.class);

        var unknown = new StripePlanPriceGateway("not-a-stripe-key", "");
        assertThat(unknown.configured()).isFalse();
        assertThat(unknown.mode()).isEmpty();
        assertThatThrownBy(() -> unknown.ensure(RESTAURANT, V1)).isInstanceOf(IllegalStateException.class);
    }
}
