package es.brasatech.fastbite.domain.billing;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BrasatechVatTest {

    private static final BigDecimal GENERAL = new BigDecimal("21");

    @Test
    void withoutStripeTaxDataTheAmountPaidIsVatIncludedAtTheDefaultRate() {
        BrasatechVat.Amounts amounts = BrasatechVat.fromStripe(4900, 0, GENERAL);
        // 49.00 / 1.21 = 40.495... -> 40.50; VAT is the rest, so base + VAT is exactly what was charged
        assertThat(amounts.baseCents()).isEqualTo(4050);
        assertThat(amounts.vatCents()).isEqualTo(850);
        assertThat(amounts.totalCents()).isEqualTo(4900);
        assertThat(amounts.rate()).isEqualByComparingTo("21.00");
        assertThat(amounts.assumed()).isTrue();
    }

    @Test
    void stripesOwnTaxSplitIsKeptAndItsRateNamed() {
        // 49.00 + 21 % computed by Stripe: 59.29 total, 10.29 tax
        BrasatechVat.Amounts amounts = BrasatechVat.fromStripe(5929, 1029, GENERAL);
        assertThat(amounts.baseCents()).isEqualTo(4900);
        assertThat(amounts.vatCents()).isEqualTo(1029);
        assertThat(amounts.rate()).isEqualByComparingTo("21.00");
        assertThat(amounts.assumed()).isFalse();
        // A split that rounds near 10 % is named 10 %
        assertThat(BrasatechVat.fromStripe(1100, 100, GENERAL).rate()).isEqualByComparingTo("10.00");
    }

    @Test
    void roundingNeverLosesACentOverManyAmounts() {
        for (long total = 1; total <= 50000; total += 7) {
            BrasatechVat.Amounts amounts = BrasatechVat.inclusive(total, GENERAL, true);
            assertThat(amounts.baseCents() + amounts.vatCents()).isEqualTo(total);
            // The base is the rounded VAT-excluded amount: within half a cent of total / 1.21
            double exact = total / 1.21;
            assertThat(Math.abs(amounts.baseCents() - exact)).isLessThanOrEqualTo(0.5);
        }
    }

    @Test
    void aFullCorrectionGivesBackExactlyTheBaseAndVatAndAPartialOneIsProportional() {
        BrasatechVat.Amounts full = BrasatechVat.correction(4900, 4050, 850, GENERAL, true);
        assertThat(full.baseCents()).isEqualTo(-4050);
        assertThat(full.vatCents()).isEqualTo(-850);
        assertThat(full.totalCents()).isEqualTo(-4900);

        BrasatechVat.Amounts part = BrasatechVat.correction(1000, 4050, 850, GENERAL, true);
        assertThat(part.totalCents()).isEqualTo(-1000);
        assertThat(part.baseCents()).isEqualTo(-826);
        assertThat(part.vatCents()).isEqualTo(-174);
        assertThatThrownBy(() -> BrasatechVat.correction(0, 4050, 850, GENERAL, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
