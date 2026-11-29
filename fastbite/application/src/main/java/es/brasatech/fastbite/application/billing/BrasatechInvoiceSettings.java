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
 */
public record BrasatechInvoiceSettings(String issuerNif, String issuerName, String issuerAddress, String seriesPrefix,
        String correctivePrefix, String description, String operationDescription, BigDecimal defaultVatRate,
        long simplifiedLimitCents, ZoneId zone, boolean productionEnabled) {

    public String series(int year) {
        return seriesPrefix + "-" + year;
    }

    public String correctiveSeries(int year) {
        return correctivePrefix + "-" + year;
    }

    public static String fullNumber(String series, int number) {
        return series + "-" + String.format("%06d", number);
    }
}
