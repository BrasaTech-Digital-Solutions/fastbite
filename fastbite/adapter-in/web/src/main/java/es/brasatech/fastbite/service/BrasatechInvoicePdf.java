package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.billing.BrasatechInvoicePdfRenderer;
import es.brasatech.fastbite.domain.billing.BrasatechInvoice;
import io.nayuki.qrcodegen.QrCode;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Brasatech's invoices as a one-page A4 PDF, written directly (PDF 1.4, the standard Helvetica fonts
 * in WinAnsi encoding, the QR code drawn as vector squares), so it needs no library and works the
 * same in the native image. The legal terms stay Spanish; the labels follow the owner's language.
 */
@Component
public class BrasatechInvoicePdf implements BrasatechInvoicePdfRenderer {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final float WIDTH = 595.28f;
    private static final float HEIGHT = 841.89f;
    private static final float MARGIN = 50f;

    private static final Map<String, Map<String, String>> LABELS = Map.of(
            "es", Map.ofEntries(
                    Map.entry("number", "Número"), Map.entry("date", "Fecha de expedición"),
                    Map.entry("issuer", "Emisor"), Map.entry("recipient", "Destinatario"),
                    Map.entry("location", "Local"), Map.entry("concept", "Concepto"),
                    Map.entry("period", "Periodo"), Map.entry("base", "Base imponible"),
                    Map.entry("vat", "IVA"), Map.entry("total", "Total"),
                    Map.entry("simplified", "Factura simplificada: el destinatario no está identificado."),
                    Map.entry("corrects", "Rectifica la factura"), Map.entry("reason", "Motivo"),
                    Map.entry("paid", "Pagado con tarjeta a través de Stripe. Referencia"),
                    Map.entry("qr", "QR tributario"),
                    Map.entry("verifiable", "Factura verificable en la sede electrónica de la AEAT"),
                    Map.entry("test", "Registro enviado al entorno de pruebas de la AEAT"),
                    Map.entry("noFiscal", "SIN VALIDEZ FISCAL – PRUEBAS")),
            "en", Map.ofEntries(
                    Map.entry("number", "Number"), Map.entry("date", "Issue date"),
                    Map.entry("issuer", "Issuer"), Map.entry("recipient", "Recipient"),
                    Map.entry("location", "Location"), Map.entry("concept", "Description"),
                    Map.entry("period", "Period"), Map.entry("base", "Taxable base"),
                    Map.entry("vat", "VAT"), Map.entry("total", "Total"),
                    Map.entry("simplified", "Simplified invoice: the recipient is not identified."),
                    Map.entry("corrects", "Corrects invoice"), Map.entry("reason", "Reason"),
                    Map.entry("paid", "Paid by card through Stripe. Reference"),
                    Map.entry("qr", "Tax QR code"),
                    Map.entry("verifiable", "Factura verificable en la sede electrónica de la AEAT"),
                    Map.entry("test", "Record sent to the AEAT test environment"),
                    Map.entry("noFiscal", "NO FISCAL VALIDITY – TEST")),
            "pt", Map.ofEntries(
                    Map.entry("number", "Número"), Map.entry("date", "Data de emissão"),
                    Map.entry("issuer", "Emitente"), Map.entry("recipient", "Destinatário"),
                    Map.entry("location", "Espaço"), Map.entry("concept", "Descrição"),
                    Map.entry("period", "Período"), Map.entry("base", "Base tributável"),
                    Map.entry("vat", "IVA"), Map.entry("total", "Total"),
                    Map.entry("simplified", "Fatura simplificada: o destinatário não está identificado."),
                    Map.entry("corrects", "Retifica a fatura"), Map.entry("reason", "Motivo"),
                    Map.entry("paid", "Pago com cartão através da Stripe. Referência"),
                    Map.entry("qr", "QR tributário"),
                    Map.entry("verifiable", "Factura verificable en la sede electrónica de la AEAT"),
                    Map.entry("test", "Registo enviado para o ambiente de testes da AEAT"),
                    Map.entry("noFiscal", "SEM VALIDADE FISCAL – TESTES")));

    @Override
    public byte[] render(BrasatechInvoice invoice, String qrUrl, String language) {
        Map<String, String> l = LABELS.getOrDefault(language == null ? "es" : language, LABELS.get("es"));
        Page page = new Page();
        float y = HEIGHT - MARGIN;

        if (invoice.testEnvironment()) {
            page.text(MARGIN, y, 11, true, l.get("noFiscal"));
            y -= 18;
        }

        String title = switch (invoice.invoiceType()) {
            case BrasatechInvoice.SIMPLIFIED -> "FACTURA SIMPLIFICADA";
            case BrasatechInvoice.CORRECTS_FULL, BrasatechInvoice.CORRECTS_SIMPLIFIED -> "FACTURA RECTIFICATIVA";
            default -> "FACTURA";
        };
        page.text(MARGIN, y, 20, true, title);
        page.text(WIDTH - MARGIN - 200, y, 10, true, l.get("number") + ": " + invoice.fullNumber());
        y -= 14;
        page.text(WIDTH - MARGIN - 200, y, 10, false, l.get("date") + ": " + DATE.format(invoice.issuedAt()));
        y -= 10;
        page.text(MARGIN, y, 9, false, "Tipo " + invoice.invoiceType());
        y -= 28;

        float top = y;
        page.text(MARGIN, y, 9, true, l.get("issuer").toUpperCase(Locale.ROOT));
        y -= 14;
        y = party(page, MARGIN, y, invoice.issuer());
        float left = y;
        y = top;
        page.text(WIDTH / 2, y, 9, true, l.get("recipient").toUpperCase(Locale.ROOT));
        y -= 14;
        if (invoice.recipient() != null) {
            y = party(page, WIDTH / 2, y, invoice.recipient());
        } else {
            for (String line : wrap(l.get("simplified"), 48)) {
                page.text(WIDTH / 2, y, 9, false, line);
                y -= 12;
            }
        }
        page.text(WIDTH / 2, y, 9, false, l.get("location") + ": " + invoice.tenantId());
        y = Math.min(left, y - 12) - 18;

        if (invoice.corrects() != null) {
            page.text(MARGIN, y, 10, true, l.get("corrects") + " " + invoice.corrects().fullNumber() + " ("
                    + DATE.format(invoice.corrects().issuedOn()) + ")");
            y -= 13;
            if (invoice.corrects().reason() != null) {
                page.text(MARGIN, y, 9, false, l.get("reason") + ": " + invoice.corrects().reason());
                y -= 13;
            }
            page.text(MARGIN, y, 9, false, "Rectificación por diferencias (art. 80 LIVA, art. 15 RD 1619/2012)");
            y -= 22;
        }

        // The line
        float[] cols = {MARGIN, 300, 390, 445, 505};
        page.rule(MARGIN, y + 4, WIDTH - MARGIN);
        page.text(cols[0], y - 10, 9, true, l.get("concept"));
        page.right(cols[2], y - 10, 9, true, l.get("base"));
        page.right(cols[3], y - 10, 9, true, l.get("vat") + " %");
        page.right(cols[4], y - 10, 9, true, l.get("vat"));
        page.right(WIDTH - MARGIN, y - 10, 9, true, l.get("total"));
        y -= 16;
        page.rule(MARGIN, y, WIDTH - MARGIN);
        y -= 14;
        List<String> concept = wrap(invoice.description(), 45);
        page.text(cols[0], y, 9, false, concept.getFirst());
        page.right(cols[2], y, 9, false, money(invoice.base(), language));
        page.right(cols[3], y, 9, false, rate(invoice.vatRate()));
        page.right(cols[4], y, 9, false, money(invoice.vat(), language));
        page.right(WIDTH - MARGIN, y, 9, false, money(invoice.total(), language));
        for (String more : concept.subList(1, concept.size())) {
            y -= 12;
            page.text(cols[0], y, 9, false, more);
        }
        if (invoice.periodStart() != null && invoice.periodEnd() != null) {
            y -= 12;
            page.text(cols[0], y, 8, false, l.get("period") + ": " + DATE.format(invoice.periodStart()) + " - "
                    + DATE.format(invoice.periodEnd()));
        }
        y -= 10;
        page.rule(MARGIN, y, WIDTH - MARGIN);
        y -= 18;
        page.right(cols[4], y, 10, false, l.get("base"));
        page.right(WIDTH - MARGIN, y, 10, false, money(invoice.base(), language));
        y -= 14;
        page.right(cols[4], y, 10, false, l.get("vat") + " " + rate(invoice.vatRate()) + " %");
        page.right(WIDTH - MARGIN, y, 10, false, money(invoice.vat(), language));
        y -= 16;
        page.right(cols[4], y, 12, true, l.get("total"));
        page.right(WIDTH - MARGIN, y, 12, true, money(invoice.total(), language));
        y -= 30;
        for (String line : wrap(l.get("paid") + ": " + invoice.stripeInvoiceId(), 100)) {
            page.text(MARGIN, y, 8, false, line);
            y -= 11;
        }

        // The tax QR code with its legend (Orden HAC/1177/2024, art. 21)
        if (qrUrl != null && !qrUrl.isBlank()) {
            float size = 110;
            float qrTop = Math.min(y - 20, 250);
            page.text(MARGIN, qrTop + 6, 9, true, l.get("qr"));
            page.qr(qrUrl, MARGIN, qrTop - size, size);
            page.text(MARGIN + size + 14, qrTop - 30, 14, true, "VERI*FACTU");
            page.text(MARGIN + size + 14, qrTop - 46, 8, false, l.get("verifiable"));
            if (invoice.testEnvironment()) {
                page.text(MARGIN + size + 14, qrTop - 60, 8, false, l.get("test"));
            }
        }
        page.text(MARGIN, 30, 7, false, invoice.issuer().name() + " - NIF " + invoice.issuer().nif());
        return page.pdf();
    }

    private static float party(Page page, float x, float y, BrasatechInvoice.Party party) {
        page.text(x, y, 10, true, nz(party.name()));
        y -= 13;
        page.text(x, y, 9, false, "NIF: " + nz(party.nif()));
        y -= 12;
        for (String line : wrap(nz(party.address()), 48)) {
            page.text(x, y, 9, false, line);
            y -= 12;
        }
        return y;
    }

    private static String money(BigDecimal amount, String language) {
        Locale locale = "en".equals(language) ? Locale.UK : Locale.forLanguageTag("es-ES");
        NumberFormat format = NumberFormat.getNumberInstance(locale);
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(2);
        format.setGroupingUsed(true);
        return format.format(amount) + " €";
    }

    private static String rate(BigDecimal rate) {
        return rate.stripTrailingZeros().toPlainString();
    }

    static List<String> wrap(String text, int width) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : nz(text).split("\\s+")) {
            if (line.length() > 0 && line.length() + 1 + word.length() > width) {
                lines.add(line.toString());
                line.setLength(0);
            }
            if (line.length() > 0) line.append(' ');
            line.append(word);
        }
        lines.add(line.toString());
        return lines;
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** One page of drawing operators, and the file around it. */
    private static final class Page {
        private final ByteArrayOutputStream content = new ByteArrayOutputStream();

        void text(float x, float y, float size, boolean bold, String text) {
            ascii("BT /" + (bold ? "F2 " : "F1 ") + num(size) + " Tf " + num(x) + " " + num(y) + " Td (");
            literal(text);
            ascii(") Tj ET\n");
        }

        /** Right-aligned at x, using the Helvetica widths. */
        void right(float x, float y, float size, boolean bold, String text) {
            text(x - Helvetica.width(text, bold) * size / 1000f, y, size, bold, text);
        }

        void rule(float x1, float y, float x2) {
            ascii("0.6 w 0.75 G " + num(x1) + " " + num(y) + " m " + num(x2) + " " + num(y) + " l S 0 G\n");
        }

        void qr(String text, float x, float y, float size) {
            QrCode qr = QrCode.encodeText(text, QrCode.Ecc.MEDIUM);
            float module = size / (qr.size + 4);
            StringBuilder squares = new StringBuilder("0 g\n");
            for (int row = 0; row < qr.size; row++) {
                for (int col = 0; col < qr.size; col++) {
                    if (qr.getModule(col, row)) {
                        float left = x + (col + 2) * module;
                        float bottom = y + size - (row + 3) * module;
                        squares.append(num(left)).append(' ').append(num(bottom)).append(' ')
                                .append(num(module)).append(' ').append(num(module)).append(" re\n");
                    }
                }
            }
            ascii(squares.append("f\n").toString());
        }

        private void ascii(String operators) {
            content.writeBytes(operators.getBytes(StandardCharsets.US_ASCII));
        }

        /** A PDF string in WinAnsi encoding: Latin-1 plus the euro sign and typographic marks. */
        private void literal(String text) {
            for (char c : nz(text).toCharArray()) {
                int b = switch (c) {
                    case '€' -> 0x80;
                    case '–' -> 0x96;
                    case '—' -> 0x97;
                    case '‘' -> 0x91;
                    case '’' -> 0x92;
                    case '“' -> 0x93;
                    case '”' -> 0x94;
                    case '•' -> 0x95;
                    case '×' -> 0xD7;
                    default -> c < 0x20 || (c >= 0x7F && c < 0xA0) || c > 0xFF ? '?' : c;
                };
                if (b == '(' || b == ')' || b == '\\') {
                    content.write('\\');
                }
                content.write(b);
            }
        }

        byte[] pdf() {
            byte[] stream = content.toByteArray();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            List<Integer> offsets = new ArrayList<>();
            write(out, "%PDF-1.4\n%âãÏÓ\n");
            String[] objects = {
                    "<< /Type /Catalog /Pages 2 0 R >>",
                    "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 " + num(WIDTH) + " " + num(HEIGHT) + "] "
                            + "/Resources << /Font << /F1 5 0 R /F2 6 0 R >> >> /Contents 4 0 R >>",
                    null,
                    "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                    "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>",
                    "<< /Producer (FastBite) /Title (Factura Brasatech) >>"};
            for (int i = 0; i < objects.length; i++) {
                offsets.add(out.size());
                write(out, (i + 1) + " 0 obj\n");
                if (objects[i] == null) {
                    write(out, "<< /Length " + stream.length + " >>\nstream\n");
                    out.writeBytes(stream);
                    write(out, "\nendstream");
                } else {
                    write(out, objects[i]);
                }
                write(out, "\nendobj\n");
            }
            int xref = out.size();
            write(out, "xref\n0 " + (objects.length + 1) + "\n0000000000 65535 f \n");
            for (int offset : offsets) {
                write(out, String.format("%010d 00000 n \n", offset));
            }
            write(out, "trailer\n<< /Size " + (objects.length + 1) + " /Root 1 0 R /Info 7 0 R >>\nstartxref\n" + xref
                    + "\n%%EOF\n");
            return out.toByteArray();
        }

        private static void write(ByteArrayOutputStream out, String text) {
            out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
        }

        private static String num(float value) {
            String text = String.format(Locale.ROOT, "%.2f", value);
            return text.endsWith(".00") ? text.substring(0, text.length() - 3) : text;
        }
    }

    /** Glyph widths of Helvetica and Helvetica-Bold (per 1000 em) for right-aligned numbers and labels. */
    static final class Helvetica {
        private static final String DIGITS = "0123456789";

        static float width(String text, boolean bold) {
            float total = 0;
            for (char c : nz(text).toCharArray()) {
                total += glyph(c, bold);
            }
            return total;
        }

        private static float glyph(char c, boolean bold) {
            if (DIGITS.indexOf(c) >= 0 || c == '€' || c == '?') return 556;
            if (c == ' ' || c == ',' || c == '.') return 278;
            if (c == '%') return 889;
            if (c == '-') return 333;
            if (Character.isUpperCase(c)) return bold ? 722 : 667;
            return bold ? 611 : 556;
        }
    }
}
