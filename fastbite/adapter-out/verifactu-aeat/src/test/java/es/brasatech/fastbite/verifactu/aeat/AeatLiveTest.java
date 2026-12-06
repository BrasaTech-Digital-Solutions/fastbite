package es.brasatech.fastbite.verifactu.aeat;

import es.brasatech.fastbite.application.verifactu.VerifactuSubmitter;
import es.brasatech.fastbite.application.verifactu.VerifactuSystem;
import es.brasatech.fastbite.domain.fiscal.FiscalTicket;
import es.brasatech.fastbite.domain.fiscal.SpanishTaxId;
import es.brasatech.fastbite.domain.fiscal.TicketKind;
import es.brasatech.fastbite.domain.verifactu.Verifactu;
import es.brasatech.fastbite.domain.verifactu.VerifactuRecord;
import es.brasatech.fastbite.domain.verifactu.VerifactuStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sends simplified invoices to the AEAT's test environment, with the producer's own NIF as the
 * issuer, so no representation is needed. Never runs in a normal build:
 *
 * <pre>
 * VERIFACTU_CERTIFICATE_PATH=... VERIFACTU_CERTIFICATE_PASSWORD=... VERIFACTU_LIVE_NIF=B... VERIFACTU_LIVE_NAME="..." \
 *   ./mvnw -pl fastbite/adapter-out/verifactu-aeat test -Dtest=AeatLiveTest -Dverifactu.live=true
 * </pre>
 *
 * The NIF and name must be the certificate holder's, exactly as the AEAT knows them.
 */
@EnabledIfSystemProperty(named = "verifactu.live", matches = "true")
class AeatLiveTest {

    @Test
    void theAeatTestEnvironmentAnswersForOneRecord() {
        String nif = env("VERIFACTU_LIVE_NIF");
        String name = env("VERIFACTU_LIVE_NAME");
        assertThat(SpanishTaxId.parse(nif).map(SpanishTaxId::value))
                .as("VERIFACTU_LIVE_NIF \"%s\" must be a valid NIF, written as nine characters without spaces", nif)
                .contains(nif);
        VerifactuSystem system = new VerifactuSystem(name, nif, "FastBite", "FB", "1.0", "Servicios de restauración");
        var submitter = new AeatVerifactuSubmitter(env("VERIFACTU_CERTIFICATE_PATH"),
                env("VERIFACTU_CERTIFICATE_PASSWORD"), false, false, "", system, (issuer, at) -> false);
        assertThat(submitter.configured()).as("certificate loads").isTrue();

        // A new series and installation each run, so the AEAT sees a new invoice in a new chain
        String series = "FBTEST" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMddHHmmss"));
        var installation = new VerifactuSubmitter.Installation("live-" + series, false);
        OffsetDateTime now = OffsetDateTime.now(ZoneId.of("Europe/Madrid")).truncatedTo(ChronoUnit.SECONDS);
        FiscalTicket ticket = AeatFixtures.ticket(now,
                new FiscalTicket.Issuer(name, null, nif, "Calle de prueba 1", "28013", "Madrid", "Madrid", null),
                TicketKind.SIMPLIFIED, series + "-000001", null, null, "12.10", "10");
        VerifactuSubmitter.Submission submission = AeatFixtures.submission(ticket, "F2", null, now);

        List<VerifactuSubmitter.Result> results = submitter.submit(system, installation, List.of(submission), false);

        System.out.println("AEAT test environment answered: " + results);
        assertThat(results).singleElement().satisfies(result ->
                assertThat(result.recordId()).isEqualTo(submission.record().id()));
    }

    /**
     * Sends, in one message, two full invoices to foreign customers: an EU customer by VAT number (IDType
     * 02) and a non-EU customer by passport (IDType 03). The AEAT checks an NIF-IVA: a made-up one is
     * refused with error 1239, so set VERIFACTU_LIVE_EU_VAT (country prefix included) to a registered
     * number to see the 02 record accepted too.
     */
    @Test
    void theAeatTestEnvironmentTakesForeignCustomersDocumentTypes() {
        String nif = env("VERIFACTU_LIVE_NIF");
        String name = env("VERIFACTU_LIVE_NAME");
        VerifactuSystem system = new VerifactuSystem(name, nif, "FastBite", "FB", "1.0", "Servicios de restauración");
        var submitter = new AeatVerifactuSubmitter(env("VERIFACTU_CERTIFICATE_PATH"),
                env("VERIFACTU_CERTIFICATE_PASSWORD"), false, false, "", system, (issuer, at) -> false);
        String euVat = System.getenv().getOrDefault("VERIFACTU_LIVE_EU_VAT", "FR12345678901");
        String series = "FBIDT" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMddHHmmss"));
        var installation = new VerifactuSubmitter.Installation("live-" + series, false);
        OffsetDateTime now = OffsetDateTime.now(ZoneId.of("Europe/Madrid")).truncatedTo(ChronoUnit.SECONDS);
        var issuer = new FiscalTicket.Issuer(name, null, nif, "Calle de prueba 1", "28013", "Madrid", "Madrid", null);
        FiscalTicket eu = AeatFixtures.ticket(now, issuer, TicketKind.FULL, series + "-000001",
                new es.brasatech.fastbite.domain.fiscal.TicketRecipient(euVat, euVat.substring(0, 2), "Cliente de prueba UE", null),
                null, "12.10", "10");
        FiscalTicket passport = AeatFixtures.ticket(now, issuer, TicketKind.FULL, series + "-000002",
                new es.brasatech.fastbite.domain.fiscal.TicketRecipient("X1234567", "US", "Cliente de prueba EEUU", null,
                        es.brasatech.fastbite.domain.fiscal.RecipientIdType.PASSPORT),
                null, "12.10", "10");
        VerifactuSubmitter.Submission first = AeatFixtures.submission(eu, "F1", null, now);
        VerifactuSubmitter.Submission second = AeatFixtures.submission(passport, "F1", first.record(), now);

        List<VerifactuSubmitter.Result> results = submitter.submit(system, installation, List.of(first, second), false);

        System.out.println("AEAT test environment answered the foreign customers (02, 03): " + results);
        assertThat(results).hasSize(2);
        assertThat(results.get(1).status()).as("IDType 03, passport")
                .isIn(VerifactuStatus.ACCEPTED, VerifactuStatus.ACCEPTED_WITH_ERRORS);
        if (System.getenv("VERIFACTU_LIVE_EU_VAT") != null) {
            assertThat(results.get(0).status()).as("IDType 02, a registered EU VAT number")
                    .isIn(VerifactuStatus.ACCEPTED, VerifactuStatus.ACCEPTED_WITH_ERRORS);
        }
    }

    /**
     * Sends a record under a wrong issuer name, then amends it with the right one (subsanación),
     * flagged as the AEAT's first answer requires. Waits a minute between the two, as the AEAT asks.
     */
    @Test
    void theAeatTestEnvironmentTakesASubsanacion() throws InterruptedException {
        String nif = env("VERIFACTU_LIVE_NIF");
        String name = env("VERIFACTU_LIVE_NAME");
        VerifactuSystem system = new VerifactuSystem(name, nif, "FastBite", "FB", "1.0", "Servicios de restauración");
        var submitter = new AeatVerifactuSubmitter(env("VERIFACTU_CERTIFICATE_PATH"),
                env("VERIFACTU_CERTIFICATE_PASSWORD"), false, false, "", system, (issuer, at) -> false);

        String series = "FBSUB" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMddHHmmss"));
        var installation = new VerifactuSubmitter.Installation("live-" + series, false);
        OffsetDateTime now = OffsetDateTime.now(ZoneId.of("Europe/Madrid")).truncatedTo(ChronoUnit.SECONDS);
        FiscalTicket ticket = AeatFixtures.ticket(now,
                new FiscalTicket.Issuer("NOMBRE EQUIVOCADO DE PRUEBA SL", null, nif, "Calle de prueba 1", "28013",
                        "Madrid", "Madrid", null),
                TicketKind.SIMPLIFIED, series + "-000001", null, null, "12.10", "10");
        VerifactuSubmitter.Submission wrong = AeatFixtures.submission(ticket, "F2", null, now);
        var first = submitter.submit(system, installation, List.of(wrong), false);
        System.out.println("AEAT answered the record with the wrong name: " + first);
        // The test environment does not check the name, so this may well be accepted: a wrong detail
        // found later is amended the same way (Subsanacion without RechazoPrevio)
        assertThat(first).singleElement();

        Thread.sleep(61_000);
        boolean afterRejection = first.getFirst().status() == VerifactuStatus.REJECTED;
        VerifactuSubmitter.Submission amendment = AeatFixtures.amendment(wrong, afterRejection, name,
                OffsetDateTime.now(ZoneId.of("Europe/Madrid")).truncatedTo(ChronoUnit.SECONDS));
        var second = submitter.submit(system, installation, List.of(amendment), false);

        System.out.println("AEAT answered the subsanación (RechazoPrevio " + (afterRejection ? "X" : "N") + "): " + second);
        assertThat(second).singleElement().satisfies(result ->
                assertThat(result.status()).isIn(VerifactuStatus.ACCEPTED, VerifactuStatus.ACCEPTED_WITH_ERRORS));
    }

    /**
     * Sends a full invoice to a customer with a well-formed NIF the AEAT does not know (99999999R), then,
     * a minute later, the corrective invoice by substitution (R4, TipoRectificativa S) that names the
     * right customer: the certificate holder itself, so no third party's data is used. The first is
     * expected to be refused or accepted with errors; the corrective, which refers to it, accepted.
     */
    @Test
    void theAeatTestEnvironmentTakesACustomerCorrection() throws InterruptedException {
        String nif = env("VERIFACTU_LIVE_NIF");
        String name = env("VERIFACTU_LIVE_NAME");
        VerifactuSystem system = new VerifactuSystem(name, nif, "FastBite", "FB", "1.0", "Servicios de restauración");
        var submitter = new AeatVerifactuSubmitter(env("VERIFACTU_CERTIFICATE_PATH"),
                env("VERIFACTU_CERTIFICATE_PASSWORD"), false, false, "", system, (issuer, at) -> false);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMddHHmmss"));
        var installation = new VerifactuSubmitter.Installation("live-FBCOR" + stamp, false);
        OffsetDateTime now = OffsetDateTime.now(ZoneId.of("Europe/Madrid")).truncatedTo(ChronoUnit.SECONDS);
        var issuer = new FiscalTicket.Issuer(name, null, nif, "Calle de prueba 1", "28013", "Madrid", "Madrid", null);
        FiscalTicket wrong = AeatFixtures.ticket(now, issuer, TicketKind.FULL, "FBCOR" + stamp + "-F-000001",
                new es.brasatech.fastbite.domain.fiscal.TicketRecipient("99999999R", "ES", "Cliente equivocado", null),
                null, "12.10", "10");
        VerifactuSubmitter.Submission sale = AeatFixtures.submission(wrong, "F1", null, now);
        var first = submitter.submit(system, installation, List.of(sale), false);
        System.out.println("AEAT answered the invoice to the wrong customer: " + first);
        assertThat(first).singleElement();

        Thread.sleep(61_000);
        OffsetDateTime later = OffsetDateTime.now(ZoneId.of("Europe/Madrid")).truncatedTo(ChronoUnit.SECONDS);
        FiscalTicket corrective = AeatFixtures.ticket(later, issuer, TicketKind.CUSTOMER_CORRECTION,
                "FBCOR" + stamp + "-R-000001", new es.brasatech.fastbite.domain.fiscal.TicketRecipient(nif, "ES", name, null),
                new FiscalTicket.Correction(wrong.id(), wrong.fullNumber(), wrong.issuedOn(), null), "12.10", "10");
        VerifactuSubmitter.Submission correction = AeatFixtures.submission(corrective, "R4", sale.record(), later);
        var second = submitter.submit(system, installation, List.of(correction), false);

        System.out.println("AEAT answered the corrective invoice (R4, S): " + second);
        assertThat(second).singleElement().satisfies(result ->
                assertThat(result.status()).isIn(VerifactuStatus.ACCEPTED, VerifactuStatus.ACCEPTED_WITH_ERRORS));
    }

    /** Sends an invoice, then its registro de anulación, a minute apart as the AEAT asks. */
    @Test
    void theAeatTestEnvironmentTakesACancellation() throws InterruptedException {
        String nif = env("VERIFACTU_LIVE_NIF");
        String name = env("VERIFACTU_LIVE_NAME");
        VerifactuSystem system = new VerifactuSystem(name, nif, "FastBite", "FB", "1.0", "Servicios de restauración");
        var submitter = new AeatVerifactuSubmitter(env("VERIFACTU_CERTIFICATE_PATH"),
                env("VERIFACTU_CERTIFICATE_PASSWORD"), false, false, "", system, (issuer, at) -> false);
        String series = "FBANU" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMddHHmmss"));
        var installation = new VerifactuSubmitter.Installation("live-" + series, false);
        OffsetDateTime now = OffsetDateTime.now(ZoneId.of("Europe/Madrid")).truncatedTo(ChronoUnit.SECONDS);
        FiscalTicket ticket = AeatFixtures.ticket(now,
                new FiscalTicket.Issuer(name, null, nif, "Calle de prueba 1", "28013", "Madrid", "Madrid", null),
                TicketKind.SIMPLIFIED, series + "-000001", null, null, "12.10", "10");
        VerifactuSubmitter.Submission sale = AeatFixtures.submission(ticket, "F2", null, now);
        var first = submitter.submit(system, installation, List.of(sale), false);
        System.out.println("AEAT answered the invoice: " + first);

        Thread.sleep(61_000);
        OffsetDateTime later = OffsetDateTime.now(ZoneId.of("Europe/Madrid")).truncatedTo(ChronoUnit.SECONDS);
        VerifactuRecord r = sale.record();
        VerifactuRecord cancellation = new VerifactuRecord("cancels-" + r.id(), r.ticketId(), r.chain(), 2,
                r.invoiceType(), nif, name, r.invoiceNumber(), r.issueDate(), later, r.taxTotal(), r.amountTotal(),
                new VerifactuRecord.Link(nif, r.invoiceNumber(), r.issueDate(), r.fingerprint()),
                Verifactu.cancellationFingerprint(nif, r.invoiceNumber(), r.issueDate(), r.fingerprint(), later),
                r.qrUrl(), null, null, new VerifactuRecord.Cancellation(false), false, VerifactuRecord.Submission.PENDING);
        var second = submitter.submit(system, installation, List.of(new VerifactuSubmitter.Submission(cancellation, ticket)),
                false);

        System.out.println("AEAT answered the registro de anulación: " + second);
        assertThat(second).singleElement().satisfies(result -> assertThat(result.status()).isEqualTo(VerifactuStatus.ACCEPTED));
    }

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Set " + name + " to run the live test");
        }
        return value;
    }
}
