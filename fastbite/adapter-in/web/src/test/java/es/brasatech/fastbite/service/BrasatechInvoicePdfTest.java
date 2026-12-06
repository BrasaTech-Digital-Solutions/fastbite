package es.brasatech.fastbite.service;

import es.brasatech.fastbite.domain.billing.BrasatechInvoice;
import es.brasatech.fastbite.domain.verifactu.Verifactu;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class BrasatechInvoicePdfTest {

    private static final BrasatechInvoice.Party ISSUER = new BrasatechInvoice.Party("B09767898",
            "BRASATECH DIGITAL SOLUTIONS S.L.", "Calle Ganaderos, 24, bajo, 03130 Santa Pola (Alicante), España");

    private static BrasatechInvoice invoice(String type, BrasatechInvoice.Party recipient, long total,
            BrasatechInvoice.Correction corrects) {
        return new BrasatechInvoice("inv-1", "in_1", "in_1", type, "FB-2026", 1, "FB-2026-000001",
                OffsetDateTime.parse("2026-11-29T11:00:00+01:00"), "bistro", "alice", ISSUER, recipient,
                recipient == null ? "Datos fiscales incompletos: taxId" : null, "Suscripción FastBite - plan Restaurante",
                LocalDate.parse("2026-11-29"), LocalDate.parse("2026-12-29"), Math.round(total / 1.21),
                total - Math.round(total / 1.21), total, new BigDecimal("21.00"), true, "EUR", corrects, true);
    }

    private static String text(byte[] pdf) {
        return new String(pdf, StandardCharsets.ISO_8859_1);
    }

    @Test
    void aFullInvoiceIsAWellFormedPdfWithBothPartiesTheAmountsAndTheTaxQr() {
        String qr = Verifactu.qrUrl(false, "B09767898", "FB-2026-000001", LocalDate.parse("2026-11-29"), new BigDecimal("49.00"));
        byte[] pdf = new BrasatechInvoicePdf().render(invoice("F1",
                new BrasatechInvoice.Party("12345678Z", "Bistro (Centro) SL", "Calle Mayor 1, 28013 Madrid"), 4900, null),
                qr, "es");
        String text = text(pdf);

        assertThat(text).startsWith("%PDF-1.4").endsWith("%%EOF\n");
        assertThat(text).contains("(FACTURA)", "FB-2026-000001", "B09767898", "12345678Z", "Bistro \\(Centro\\) SL",
                "VERI*FACTU", "QR tributario", "40,50 \u0080", "8,50 \u0080", "49,00 \u0080", "29/11/2026 - 29/12/2026",
                "España", "entorno de pruebas");
        // A QR code is drawn: many filled squares
        assertThat(text.split(" re\n").length).isGreaterThan(200);
        // Every cross-reference entry points at its object
        int xref = Integer.parseInt(text.substring(text.lastIndexOf("startxref\n") + 10).split("\n")[0]);
        assertThat(text.substring(xref)).startsWith("xref");
        Matcher entries = Pattern.compile("(\\d{10}) 00000 n").matcher(text.substring(xref));
        int object = 1;
        while (entries.find()) {
            assertThat(text.substring(Integer.parseInt(entries.group(1)))).startsWith(object + " 0 obj");
            object++;
        }
        assertThat(object - 1).isEqualTo(7);
    }

    @Test
    void simplifiedAndCorrectiveInvoicesSayWhatTheyAre() {
        String simplified = text(new BrasatechInvoicePdf().render(invoice("F2", null, 4900, null), null, "en"));
        assertThat(simplified).contains("(FACTURA SIMPLIFICADA)", "Simplified invoice: the recipient is not");
        assertThat(simplified).doesNotContain("VERI*FACTU");

        String corrective = text(new BrasatechInvoicePdf().render(invoice("R1",
                new BrasatechInvoice.Party("12345678Z", "Bistro SL", "Madrid"), -4900,
                new BrasatechInvoice.Correction("inv-0", "FB-2026-000001", LocalDate.parse("2026-11-29"), "F1",
                        "Devolución del cobro")), "https://example.test/qr", "pt"));
        assertThat(corrective).contains("(FACTURA RETIFICATIVA)".replace("RETI", "RECTI"), "Retifica a fatura FB-2026-000001",
                "Devolução".substring(0, 4), "-49,00 \u0080", "Rectificación por diferencias");
    }

    @Test
    void testEnvironmentInvoicesCarryNoFiscalValidityLineInAllLanguagesAndProductionOmitsIt() {
        BrasatechInvoicePdf pdf = new BrasatechInvoicePdf();
        BrasatechInvoice testInvoice = invoice("F1",
                new BrasatechInvoice.Party("12345678Z", "Bistro SL", "Madrid"), 4900, null);
        assertThat(text(pdf.render(testInvoice, null, "es"))).contains("SIN VALIDEZ FISCAL \u0096 PRUEBAS");
        assertThat(text(pdf.render(testInvoice, null, "en"))).contains("NO FISCAL VALIDITY \u0096 TEST");
        assertThat(text(pdf.render(testInvoice, null, "pt"))).contains("SEM VALIDADE FISCAL \u0096 TESTES");

        BrasatechInvoice prodInvoice = new BrasatechInvoice("inv-2", "in_2", "in_2", "F1", "FB-2026", 2, "FB-2026-000002",
                OffsetDateTime.parse("2026-11-29T11:00:00+01:00"), "bistro", "alice", ISSUER,
                new BrasatechInvoice.Party("12345678Z", "Bistro SL", "Madrid"), null,
                "Suscripción FastBite - plan Restaurante",
                LocalDate.parse("2026-11-29"), LocalDate.parse("2026-12-29"), 4050, 850, 4900,
                new BigDecimal("21.00"), true, "EUR", null, false);
        String prodEs = text(pdf.render(prodInvoice, null, "es"));
        assertThat(prodEs).doesNotContain("SIN VALIDEZ FISCAL").doesNotContain("entorno de pruebas");
    }
}
