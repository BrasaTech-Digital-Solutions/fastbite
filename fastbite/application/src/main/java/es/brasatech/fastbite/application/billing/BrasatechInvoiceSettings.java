package es.brasatech.fastbite.application.billing;

import java.math.BigDecimal;
import java.time.ZoneId;

/**
 * How Brasatech issues its own invoices (J52). Everything comes from properties; nothing secret.
 *
 * @param issuerNif            Brasatech's NIF (test value B09767898)
 * @param issuerName           its legal name, exactly as the AEAT knows it (BRASATECH_LEGAL_NAME)
 * @param issuerAddress        its address as printed on the invoice (placeholder until Ricardo sets it)
 * @param seriesPrefix         invoices are numbered FB-2026-000001
 * @param correctivePrefix     corrective invoices have their own series, FBR-2026-000001
 * @param description          the line of the invoice when Stripe gives none
 * @param operationDescription DescripcionOperacion of the VERI*FACTU record
 * @param defaultVatRate       used when Stripe has no tax data (21)
 * @param simplifiedLimitCents a simplified invoice is allowed up to this total, VAT included (400 €)
 * @param zone                 invoices are dated in this time zone
 * @param productionEnabled    VERIFACTU_PRODUCTION_ENABLED: off sends records to the AEAT test environment
 * @param testSeriesPrefix     J71: while production sending is off, invoices are numbered FBT-2026-000001
 * @param testCorrectivePrefix and corrective invoices FBRT-2026-000001; the FB/FBR series start with production
 * @param liveStripeKey        STRIPE_SECRET_KEY is a live key (prefix only; the key itself is never kept)
 */
public record BrasatechInvoiceSettings(String issuerNif, String issuerName, String issuerAddress, String seriesPrefix,
        String correctivePrefix, String description, String operationDescription, BigDecimal defaultVatRate,
        long simplifiedLimitCents, ZoneId zone, boolean productionEnabled, String testSeriesPrefix,
        String testCorrectivePrefix, boolean liveStripeKey) {

    public BrasatechInvoiceSettings(String issuerNif, String issuerName, String issuerAddress, String seriesPrefix,
            String correctivePrefix, String description, String operationDescription, BigDecimal defaultVatRate,
            long simplifiedLimitCents, ZoneId zone, boolean productionEnabled) {
        this(issuerNif, issuerName, issuerAddress, seriesPrefix, correctivePrefix, description, operationDescription,
                defaultVatRate, simplifiedLimitCents, zone, productionEnabled, seriesPrefix + "T", correctivePrefix + "T",
                false);
    }

    /** The invoice series of a year: FB-2026 in production, FBT-2026 while records go to the AEAT test environment. */
    public String series(int year, boolean testEnvironment) {
        return (testEnvironment ? testSeriesPrefix : seriesPrefix) + "-" + year;
    }

    /** The corrective series, in the same family as the invoice it corrects: FBR-2026 or FBRT-2026. */
    public String correctiveSeries(int year, boolean testEnvironment) {
        return (testEnvironment ? testCorrectivePrefix : correctivePrefix) + "-" + year;
    }

    public static String fullNumber(String series, int number) {
        return series + "-" + String.format("%06d", number);
    }
}
