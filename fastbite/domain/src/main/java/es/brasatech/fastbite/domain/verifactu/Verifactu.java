package es.brasatech.fastbite.domain.verifactu;

import es.brasatech.fastbite.domain.fiscal.TicketKind;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;

/**
 * The rules of VERI*FACTU (Real Decreto 1007/2023 and Orden HAC/1177/2024) that FastBite applies
 * itself: invoice types, the fingerprint that chains records, and the QR code printed on invoices.
 */
public final class Verifactu {

    /** The AEAT page that checks an invoice from its QR code. */
    public static final String QR_PRODUCTION = "https://www2.agenciatributaria.gob.es/wlpl/TIKE-CONT/ValidarQR";
    /** The same page in the AEAT test environment, used by the sandbox. */
    public static final String QR_TEST = "https://prewww2.aeat.es/wlpl/TIKE-CONT/ValidarQR";

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd-MM-yyyy");

    private Verifactu() {
    }

    /**
     * The AEAT invoice type of a ticket. A correction of a simplified invoice is R5; of a full
     * invoice R1 (art. 80 of the VAT law: the sale was undone). A correction of the customer's
     * details is R4: the AEAT's FAQ ("Tipo de facturas") gives R4 "cuando se haya consignado
     * erróneamente algún dato no monetario de la factura". DECISION NEEDED: advisor to confirm R4
     * (rather than R1, "error fundado en derecho") for a wrong customer detail.
     *
     * @param correctedKind the kind of the ticket a corrective ticket corrects; ignored otherwise
     */
    public static String invoiceType(TicketKind kind, TicketKind correctedKind) {
        return switch (kind) {
            case SIMPLIFIED -> "F2";
            case FULL -> "F1";
            case REPLACEMENT -> "F3";
            case RECTIFYING -> correctedKind == TicketKind.SIMPLIFIED ? "R5" : "R1";
            case CUSTOMER_CORRECTION -> "R4";
        };
    }

    /** Dates as the AEAT writes them: 09-10-2026. */
    public static String date(LocalDate date) {
        return date.format(DATE);
    }

    /** Amounts as the AEAT writes them: two decimals and a point, negative with a minus sign. */
    public static String amount(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** The generation time of a record: to the second, with its UTC offset. */
    public static String timestamp(OffsetDateTime time) {
        return time.truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    /**
     * The fingerprint (huella) of a record of an issued invoice: the SHA-256 of its key fields and
     * of the previous record's fingerprint, joined as name=value pairs, in uppercase hexadecimal.
     */
    public static String fingerprint(String issuerNif, String invoiceNumber, LocalDate issueDate, String invoiceType,
            BigDecimal taxTotal, BigDecimal amountTotal, String previousFingerprint, OffsetDateTime generatedAt) {
        String input = "IDEmisorFactura=" + issuerNif.trim()
                + "&NumSerieFactura=" + invoiceNumber.trim()
                + "&FechaExpedicionFactura=" + date(issueDate)
                + "&TipoFactura=" + invoiceType
                + "&CuotaTotal=" + amount(taxTotal)
                + "&ImporteTotal=" + amount(amountTotal)
                + "&Huella=" + (previousFingerprint == null ? "" : previousFingerprint)
                + "&FechaHoraHusoGenRegistro=" + timestamp(generatedAt);
        return sha256(input);
    }

    private static String sha256(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().withUpperCase().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * Whether a record is correctly chained (Orden HAC/1177/2024, art. 7.i): its fingerprint
     * matches its own data, and it points at the record before it, by invoice and fingerprint.
     *
     * @param previous the record before it in the chain; null when it is the first
     */
    public static boolean chained(VerifactuRecord record, VerifactuRecord previous) {
        VerifactuRecord.Link link = record.previous();
        if (!fingerprintOf(record).equals(record.fingerprint())) {
            return false;
        }
        if (previous == null) {
            return link == null;
        }
        return link != null && previous.fingerprint().equals(link.fingerprint())
                && previous.invoiceNumber().equals(link.invoiceNumber())
                && previous.issuerNif().equals(link.issuerNif())
                && previous.issueDate().equals(link.issueDate());
    }

    /**
     * The fingerprint of a registro de anulación: the cancelled invoice and the previous record's
     * fingerprint, joined the same way.
     */
    public static String cancellationFingerprint(String issuerNif, String invoiceNumber, LocalDate issueDate,
            String previousFingerprint, OffsetDateTime generatedAt) {
        return sha256("IDEmisorFacturaAnulada=" + issuerNif.trim()
                + "&NumSerieFacturaAnulada=" + invoiceNumber.trim()
                + "&FechaExpedicionFacturaAnulada=" + date(issueDate)
                + "&Huella=" + (previousFingerprint == null ? "" : previousFingerprint)
                + "&FechaHoraHusoGenRegistro=" + timestamp(generatedAt));
    }

    /** The fingerprint a record should have, from its own data. */
    public static String fingerprintOf(VerifactuRecord record) {
        String previous = record.previous() == null ? null : record.previous().fingerprint();
        if (record.cancels()) {
            return cancellationFingerprint(record.issuerNif(), record.invoiceNumber(), record.issueDate(), previous,
                    record.generatedAt());
        }
        return fingerprint(record.issuerNif(), record.invoiceNumber(), record.issueDate(), record.invoiceType(),
                record.taxTotal(), record.amountTotal(), previous, record.generatedAt());
    }

    /**
     * The AEAT error codes (errores.properties of the VERI*FACTU service) that point at the customer
     * named on the invoice: its block, NIF, country, document type or ID. 2001 is the admissible
     * error "NIF del bloque Destinatarios no está identificado"; the rest refuse the record.
     */
    static final java.util.Set<String> RECIPIENT_ERRORS = java.util.Set.of("1101", "1102", "1103", "1111", "1121",
            "1122", "1126", "1131", "1156", "1189", "1191", "1192", "1193", "1232", "1233", "1234", "1239", "1290",
            "2001");

    /**
     * Whether an AEAT answer ("1239: Error en el bloque Destinatario.") is about the customer: a
     * mistake on the invoice itself, corrected with a corrective invoice, not by sending it again.
     */
    public static boolean recipientError(String error) {
        if (error == null) {
            return false;
        }
        int colon = error.indexOf(':');
        return colon > 0 && RECIPIENT_ERRORS.contains(error.substring(0, colon).strip());
    }

    /** The QR address of an invoice: the AEAT page that shows whether it was reported. */
    public static String qrUrl(boolean production, String issuerNif, String invoiceNumber, LocalDate issueDate,
            BigDecimal amountTotal) {
        return (production ? QR_PRODUCTION : QR_TEST)
                + "?nif=" + encode(issuerNif)
                + "&numserie=" + encode(invoiceNumber)
                + "&fecha=" + date(issueDate)
                + "&importe=" + amount(amountTotal);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
