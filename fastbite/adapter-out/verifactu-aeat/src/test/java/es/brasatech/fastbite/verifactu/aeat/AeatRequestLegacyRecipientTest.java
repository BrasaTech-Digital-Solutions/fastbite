package es.brasatech.fastbite.verifactu.aeat;

import es.brasatech.fastbite.application.verifactu.VerifactuSubmitter;
import es.brasatech.fastbite.domain.fiscal.FiscalTicket;
import es.brasatech.fastbite.domain.fiscal.TicketKind;
import es.brasatech.fastbite.domain.fiscal.TicketRecipient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static es.brasatech.fastbite.verifactu.aeat.AeatFixtures.INSTALLATION;
import static es.brasatech.fastbite.verifactu.aeat.AeatFixtures.SYSTEM;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tickets issued before the customer's document type was recorded (no recipient_id_type) must be sent
 * again exactly as before: the golden file is the message the code before V56 built for these records.
 */
class AeatRequestLegacyRecipientTest {

    static final String GOLDEN = "/aeat/legacy-foreign-recipients.xml";

    /** Foreign customers read back without a type: an EU invoice, a non-EU invoice, its refund and a replacement. */
    static List<VerifactuSubmitter.Submission> legacyChain() {
        var eu = AeatFixtures.ticket(TicketKind.FULL, "KH-F26-000010",
                new TicketRecipient("FR12345678901", "FR", "Café de Paris SARL", "Rue X"), null, "22.00", "10");
        var s1 = AeatFixtures.submission(eu, "F1", null);
        var nonEu = AeatFixtures.ticket(TicketKind.FULL, "KH-F26-000011",
                new TicketRecipient("X1234567", "US", "John Smith", "Main St 1"), null, "11.00", "10");
        var s2 = AeatFixtures.submission(nonEu, "F1", s1.record());
        var refund = AeatFixtures.ticket(TicketKind.RECTIFYING, "KH-R26-000010", nonEu.recipient(),
                new FiscalTicket.Correction(nonEu.id(), nonEu.fullNumber(), nonEu.issuedOn(), "Wrong dish"), "-11.00", "10");
        var s3 = AeatFixtures.submission(refund, "R1", s2.record());
        var sale = AeatFixtures.ticket(TicketKind.SIMPLIFIED, "KH-T26-000010", null, null, "5.50", "10");
        var s4 = AeatFixtures.submission(sale, "F2", s3.record());
        var replacement = AeatFixtures.ticket(TicketKind.REPLACEMENT, "KH-F26-000012",
                new TicketRecipient("A9876543", "CH", "Hans Muster", null),
                new FiscalTicket.Correction(sale.id(), sale.fullNumber(), sale.issuedOn(), null), "5.50", "10");
        var s5 = AeatFixtures.submission(replacement, "F3", s4.record());
        return List.of(s1, s2, s3, s4, s5);
    }

    @Test
    void recordsOfForeignCustomersWithoutADocumentTypeAreSentByteForByteAsBefore() throws IOException {
        String xml = AeatRequest.envelope(SYSTEM, INSTALLATION, legacyChain());
        String target = System.getProperty("aeat.golden.write");
        if (target != null) {
            // Only to record the golden file from the code before V56
            Files.writeString(Path.of(target), xml, StandardCharsets.UTF_8);
            return;
        }

        String golden;
        try (InputStream in = getClass().getResourceAsStream(GOLDEN)) {
            assertThat(in).as(GOLDEN).isNotNull();
            golden = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(xml).isEqualTo(golden);
        assertThat(xml).contains("<sum1:IDType>02</sum1:IDType>", "<sum1:IDType>04</sum1:IDType>");
    }
}
