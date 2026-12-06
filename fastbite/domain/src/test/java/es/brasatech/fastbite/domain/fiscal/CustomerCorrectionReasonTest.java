package es.brasatech.fastbite.domain.fiscal;

import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CustomerCorrectionReasonTest {

    @Test
    void aReasonIsKeptAsReadableSpanishAndReadBack() {
        CustomerCorrectionReason plain = CustomerCorrectionReason.of("WRONG_TAX_ID", " ");
        CustomerCorrectionReason noted = CustomerCorrectionReason.of("wrong_name_or_address", " calle  y número ");

        assertThat(plain.stored()).isEqualTo("NIF erróneo");
        assertThat(noted.stored()).isEqualTo("Nombre o dirección erróneos: calle y número");
        assertThat(CustomerCorrectionReason.of("WRONG_CUSTOMER", null).stored()).isEqualTo("Cliente equivocado");
        assertThat(CustomerCorrectionReason.of("OTHER", "sede equivocada").stored()).isEqualTo("Otro: sede equivocada");
        assertThat(CustomerCorrectionReason.parse(plain.stored())).isEqualTo(plain);
        assertThat(CustomerCorrectionReason.parse(noted.stored())).isEqualTo(noted);
        assertThat(CustomerCorrectionReason.parse("wrong dish")).as("a refund's reason").isNull();
        assertThat(CustomerCorrectionReason.parse(null)).isNull();
    }

    @Test
    void aReasonIsChosenOtherNeedsANoteAndTheTextFitsTheColumn() {
        for (String code : new String[]{null, "", "WRONG"}) {
            assertThatThrownBy(() -> CustomerCorrectionReason.of(code, "note"))
                    .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                    .isEqualTo("ticket.error.correctReason");
        }
        assertThatThrownBy(() -> CustomerCorrectionReason.of("OTHER", null))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.correctReasonNote");
        assertThatThrownBy(() -> CustomerCorrectionReason.of("OTHER", "x".repeat(CustomerCorrectionReason.NOTE_MAX + 1)))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.correctReasonLong");

        String longest = "x".repeat(CustomerCorrectionReason.NOTE_MAX);
        for (CustomerCorrectionReason.Code code : CustomerCorrectionReason.Code.values()) {
            assertThat(CustomerCorrectionReason.of(code.name(), longest).stored())
                    .as("fiscal_tickets.correction_reason is VARCHAR(200)").hasSizeLessThanOrEqualTo(200);
        }
    }

    @Test
    void aCorrectionNamesItsReasonAndTheInvoiceItReplaces() {
        FiscalTicket invoice = DayReportTest.ticket("f", TicketKind.FULL, "KH-F26", 1, PaymentMethod.CARD, "11.00", "0.00",
                "10", null);
        FiscalTicket refund = DayReportTest.ticket("r", TicketKind.RECTIFYING, "KH-R26", 1, PaymentMethod.CARD, "-11.00",
                "0.00", "10", "a");
        FiscalTicket correction = new FiscalTicket("c", TicketKind.CUSTOMER_CORRECTION, "KH-R26", 2, "KH-R26-000002", false,
                invoice.issuedAt(), "ana", null, null, List.of(), BigDecimal.ZERO, invoice.total(), invoice.vat(),
                BigDecimal.ZERO, PaymentMethod.CARD, null, null,
                new FiscalTicket.Correction("f", "KH-F26-000001", LocalDate.of(2026, 10, 13), "NIF erróneo: faltaba una cifra"),
                List.of(), "12", null, null);

        assertThat(correction.customerCorrectionReason())
                .isEqualTo(new CustomerCorrectionReason(CustomerCorrectionReason.Code.WRONG_TAX_ID, "faltaba una cifra"));
        assertThat(refund.customerCorrectionReason()).as("a refund's reason is not a customer correction's").isNull();
        assertThat(FiscalTicket.substitutions(List.of(invoice, refund, correction)))
                .containsExactly(java.util.Map.entry("f", correction));
    }
}
