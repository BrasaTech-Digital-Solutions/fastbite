package es.brasatech.fastbite.domain.billing;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * An invoice Brasatech issues for a paid FastBite subscription invoice from Stripe (J52), or the
 * corrective invoice of a refund or credit note. Brasatech is always the issuer; the restaurant
 * location is the recipient. Kept exactly as issued: a refund never changes it, it adds a
 * corrective invoice that refers to it.
 *
 * @param sourceId        what made it, unique: the Stripe invoice id of an invoice, the credit note
 *                        id or the refund key of a corrective invoice
 * @param stripeInvoiceId the Stripe subscription invoice it belongs to (also on corrective invoices)
 * @param invoiceType     AEAT type: F1 full, F2 simplified, R1 corrective of an F1, R5 of an F2
 * @param recipient       the location's fiscal details; null on a simplified invoice
 * @param simplifiedReason why a simplified invoice was issued instead of a full one
 * @param baseCents       taxable base in cents; negative on corrective invoices
 * @param vatAssumed      Stripe had no tax data: the total was read as VAT included at the default rate
 * @param corrects        the invoice a corrective invoice corrects
 * @param testEnvironment its VERI*FACTU record goes to the AEAT test environment (production sending off)
 */
public record BrasatechInvoice(
        String id,
        String sourceId,
        String stripeInvoiceId,
        String invoiceType,
        String series,
        int number,
        String fullNumber,
        OffsetDateTime issuedAt,
        String tenantId,
        String ownerUsername,
        Party issuer,
        Party recipient,
        String simplifiedReason,
        String description,
        LocalDate periodStart,
        LocalDate periodEnd,
        long baseCents,
        long vatCents,
        long totalCents,
        BigDecimal vatRate,
        boolean vatAssumed,
        String currency,
        Correction corrects,
        boolean testEnvironment) {

    /** Who issues or receives an invoice: NIF, legal name and address. */
    public record Party(String nif, String name, String address) {
    }

    /** The invoice a corrective invoice corrects. */
    public record Correction(String invoiceId, String fullNumber, LocalDate issuedOn, String invoiceType, String reason) {
    }

    public static final String FULL = "F1";
    public static final String SIMPLIFIED = "F2";
    public static final String CORRECTS_FULL = "R1";
    public static final String CORRECTS_SIMPLIFIED = "R5";

    public boolean corrective() {
        return invoiceType.startsWith("R");
    }

    public boolean simplified() {
        return SIMPLIFIED.equals(invoiceType) || CORRECTS_SIMPLIFIED.equals(invoiceType);
    }

    public LocalDate issuedOn() {
        return issuedAt.toLocalDate();
    }

    public BigDecimal base() {
        return BrasatechVat.euros(baseCents);
    }

    public BigDecimal vat() {
        return BrasatechVat.euros(vatCents);
    }

    public BigDecimal total() {
        return BrasatechVat.euros(totalCents);
    }

    /** The file name of its PDF, such as FB-2026-000001.pdf. */
    public String fileName() {
        return fullNumber.replaceAll("[^A-Za-z0-9-]", "") + ".pdf";
    }
}
