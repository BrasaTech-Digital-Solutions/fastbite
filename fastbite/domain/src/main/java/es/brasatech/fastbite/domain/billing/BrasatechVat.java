package es.brasatech.fastbite.domain.billing;

import es.brasatech.fastbite.domain.fiscal.VatRates;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * The VAT of Brasatech's subscription invoices, in cents. Stripe's own tax split is kept when the
 * Stripe invoice has one; otherwise the amount paid is read as VAT included at the default rate
 * (21 %), base = total / 1.21 rounded to the cent and VAT = total - base, so base + VAT is always
 * exactly the amount charged.
 */
public final class BrasatechVat {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    /** The Spanish VAT rates a split from Stripe is matched against, highest first. */
    private static final List<BigDecimal> RATES = List.of(VatRates.GENERAL, VatRates.REDUCED, VatRates.SUPER_REDUCED);

    /**
     * @param assumed Stripe had no tax data, so the rate is the default one, not Stripe's
     */
    public record Amounts(long baseCents, long vatCents, long totalCents, BigDecimal rate, boolean assumed) {

        public Amounts {
            if (baseCents + vatCents != totalCents) {
                throw new IllegalArgumentException("Base plus VAT must equal the total");
            }
        }
    }

    private BrasatechVat() {
    }

    /**
     * The amounts of a paid Stripe invoice.
     *
     * @param totalCents  what the invoice comes to, VAT included
     * @param taxCents    the tax Stripe computed; 0 when Stripe has no tax data
     * @param defaultRate the rate used when Stripe has no tax data
     */
    public static Amounts fromStripe(long totalCents, long taxCents, BigDecimal defaultRate) {
        if (taxCents > 0 && taxCents < totalCents) {
            long base = totalCents - taxCents;
            return new Amounts(base, taxCents, totalCents, nearestRate(base, taxCents), false);
        }
        return inclusive(totalCents, defaultRate, true);
    }

    /** A VAT-included amount at a rate: the base is rounded to the cent, the VAT is the rest. */
    public static Amounts inclusive(long totalCents, BigDecimal rate, boolean assumed) {
        BigDecimal scaled = rate.setScale(2, RoundingMode.HALF_UP);
        long base = BigDecimal.valueOf(totalCents).multiply(HUNDRED)
                .divide(HUNDRED.add(scaled), 0, RoundingMode.HALF_UP).longValueExact();
        return new Amounts(base, totalCents - base, totalCents, scaled, assumed);
    }

    /**
     * The negative amounts of a corrective invoice for part or all of an invoice, at its rate. A
     * correction of the whole invoice gives back exactly its base and VAT.
     */
    public static Amounts correction(long correctedCents, long originalBase, long originalVat, BigDecimal rate,
            boolean assumed) {
        if (correctedCents <= 0) {
            throw new IllegalArgumentException("A correction is for a positive amount");
        }
        if (correctedCents == originalBase + originalVat) {
            return new Amounts(-originalBase, -originalVat, -correctedCents, rate, assumed);
        }
        Amounts part = inclusive(correctedCents, rate, assumed);
        return new Amounts(-part.baseCents(), -part.vatCents(), -part.totalCents(), part.rate(), assumed);
    }

    /** The Spanish rate closest to a split, so a rounded Stripe split still names the right rate. */
    static BigDecimal nearestRate(long baseCents, long vatCents) {
        BigDecimal exact = BigDecimal.valueOf(vatCents).multiply(HUNDRED)
                .divide(BigDecimal.valueOf(baseCents), 4, RoundingMode.HALF_UP);
        BigDecimal best = RATES.getFirst();
        for (BigDecimal rate : RATES) {
            if (rate.subtract(exact).abs().compareTo(best.subtract(exact).abs()) < 0) {
                best = rate;
            }
        }
        return best;
    }

    public static BigDecimal euros(long cents) {
        return BigDecimal.valueOf(cents, 2);
    }
}
