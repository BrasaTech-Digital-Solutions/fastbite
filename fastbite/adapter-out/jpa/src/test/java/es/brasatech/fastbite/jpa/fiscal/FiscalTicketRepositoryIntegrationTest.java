package es.brasatech.fastbite.jpa.fiscal;

import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.fiscal.FiscalTicketRepository;
import es.brasatech.fastbite.application.fiscal.FiscalTicketService;
import es.brasatech.fastbite.application.order.OrderService;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.table.TableService;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationGate;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService;
import es.brasatech.fastbite.application.verifactu.VerifactuService;
import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.fiscal.FiscalTicket;
import es.brasatech.fastbite.domain.fiscal.PaymentMethod;
import es.brasatech.fastbite.domain.fiscal.TicketKind;
import es.brasatech.fastbite.domain.fiscal.TicketLine;
import es.brasatech.fastbite.domain.fiscal.RecipientIdType;
import es.brasatech.fastbite.domain.fiscal.TicketRecipient;
import es.brasatech.fastbite.domain.fiscal.VatBreakdown;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import es.brasatech.fastbite.jpa.TestConfig;
import es.brasatech.fastbite.jpa.tenant.TenantProvisionerAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = TestConfig.class)
class FiscalTicketRepositoryIntegrationTest {

    @Autowired FiscalTicketRepository tickets;
    @Autowired TenantProvisionerAdapter provisioner;
    @Autowired TransactionTemplate transactions;
    @Autowired javax.sql.DataSource dataSource;

    @AfterEach void clear() { TenantContext.clear(); }

    private String tenant() {
        String tenant = "tickets" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        provisioner.provisionTenant(tenant);
        return tenant;
    }

    private <T> T in(String tenant, Supplier<T> work) {
        TenantContext.setCurrentTenant(tenant);
        try { return transactions.execute(status -> work.get()); } finally { TenantContext.clear(); }
    }

    private static FiscalTicket ticket(TicketKind kind, int number, String orderId, FiscalTicket.Correction corrects) {
        var line = new TicketLine("Kebab", 2, new BigDecimal("7.00"), new BigDecimal("14.00"), new BigDecimal("10.00"),
                List.of(new TicketLine.Option("Garlic sauce", new BigDecimal("0.50"), 1)));
        var vat = VatBreakdown.of(List.of(new VatBreakdown.Amount(line.total(), line.vatRate())));
        String series = "KH-" + kind.seriesLetter() + "26";
        return new FiscalTicket(UUID.randomUUID().toString(), kind, series, number, series + "-" + String.format("%06d", number),
                false, OffsetDateTime.parse("2026-10-09T23:30:00+02:00"), "carla",
                new FiscalTicket.Issuer("Ana García", "Kebab House", "12345678Z", "Calle Mayor 12", "28013", "Madrid",
                        "Madrid", "+34 600 000 000"),
                kind == TicketKind.FULL ? new TicketRecipient("B12345674", "ES", "Acme SL", "Calle Real 1") : null,
                List.of(line), BigDecimal.ZERO, line.total(), vat, new BigDecimal("1.40"), PaymentMethod.CASH,
                new BigDecimal("20.00"), new BigDecimal("4.60"), corrects, List.of(orderId), "12", "Terrace 4", null);
    }

    @Test
    void numbersFollowEachOtherPerSeriesAndLocation() {
        String centre = tenant();
        String airport = tenant();

        assertThat(in(centre, () -> tickets.nextNumber("KH-T26"))).isEqualTo(1);
        assertThat(in(centre, () -> tickets.nextNumber("KH-T26"))).isEqualTo(2);
        assertThat(in(centre, () -> tickets.nextNumber("KH-F26"))).isEqualTo(1);
        assertThat(in(airport, () -> tickets.nextNumber("KH-T26"))).isEqualTo(1);
    }

    @Test
    void aNumberTakenInATransactionThatFailsIsGivenOutAgain() {
        String tenant = tenant();
        TenantContext.setCurrentTenant(tenant);
        try {
            assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
                tickets.nextNumber("KH-T26");
                throw new IllegalStateException("payment failed");
            })).isInstanceOf(IllegalStateException.class);
        } finally {
            TenantContext.clear();
        }

        assertThat(in(tenant, () -> tickets.nextNumber("KH-T26"))).isEqualTo(1);
    }

    @Test
    void concurrentTicketsNeverShareANumber() throws Exception {
        String tenant = tenant();
        in(tenant, () -> tickets.nextNumber("KH-T26")); // the series exists, as after the first ticket
        Callable<Integer> take = () -> in(tenant, () -> tickets.nextNumber("KH-T26"));
        try (var pool = Executors.newFixedThreadPool(4)) {
            var futures = pool.invokeAll(java.util.Collections.nCopies(12, take));
            List<Integer> numbers = new java.util.ArrayList<>();
            for (var future : futures) numbers.add(future.get());
            assertThat(numbers).doesNotHaveDuplicates().hasSize(12).allMatch(n -> n >= 2 && n <= 13);
        }
    }

    @Test
    void aTicketReadsBackExactlyAsIssued() {
        String tenant = tenant();
        FiscalTicket issued = ticket(TicketKind.FULL, 1, "order-1", null);
        in(tenant, () -> tickets.add(issued));

        FiscalTicket read = in(tenant, () -> tickets.findById(issued.id())).orElseThrow();

        assertThat(read).usingRecursiveComparison().ignoringFieldsOfTypes(BigDecimal.class).isEqualTo(issued);
        assertThat(read.total()).isEqualByComparingTo("14.00");
        assertThat(read.vat().vat()).isEqualByComparingTo("1.27");
        assertThat(read.issuedOn()).isEqualTo(java.time.LocalDate.of(2026, 10, 9));
        assertThat(in(tenant, () -> tickets.findSaleByOrderId("order-1"))).map(FiscalTicket::id).hasValue(issued.id());
        assertThat(in(tenant, tickets::anyRealTicket)).isTrue();
    }

    private static FiscalTicket invoiceTo(TicketRecipient recipient, int number, String orderId) {
        FiscalTicket t = ticket(TicketKind.FULL, number, orderId, null);
        return new FiscalTicket(t.id(), t.kind(), t.series(), t.number(), t.fullNumber(), t.training(), t.issuedAt(),
                t.issuedBy(), t.issuer(), recipient, t.lines(), t.discount(), t.total(), t.vat(), t.tip(),
                t.paymentMethod(), t.cashReceived(), t.change(), t.corrects(), t.orderIds(), t.orderNumbers(),
                t.tableName(), t.paymentReference());
    }

    private String storedIdType(String tenant, String ticketId) {
        return new org.springframework.jdbc.core.JdbcTemplate(dataSource).queryForObject(
                "SELECT recipient_id_type FROM tenant_" + tenant + ".fiscal_tickets WHERE id = ?", String.class, ticketId);
    }

    @Test
    void aForeignCustomersDocumentTypeIsStoredAndReadBack() {
        String tenant = tenant();
        FiscalTicket passport = invoiceTo(new TicketRecipient("X1234567", "US", "John Smith", null,
                RecipientIdType.PASSPORT), 1, "order-1");
        FiscalTicket eu = invoiceTo(new TicketRecipient("FR12345678901", "FR", "Café de Paris SARL", null), 2, "order-2");
        FiscalTicket spanish = invoiceTo(new TicketRecipient("B12345674", "ES", "Acme SL", null), 3, "order-3");
        // As a ticket from before V56 reads: a non-EU customer without a type
        FiscalTicket legacy = invoiceTo(new TicketRecipient("A9876543", "CH", "Hans Muster", null), 4, "order-4");
        for (FiscalTicket ticket : List.of(passport, eu, spanish, legacy)) {
            in(tenant, () -> tickets.add(ticket));
        }

        assertThat(storedIdType(tenant, passport.id())).isEqualTo("03");
        assertThat(storedIdType(tenant, eu.id())).isEqualTo("02");
        assertThat(storedIdType(tenant, spanish.id())).isNull();
        assertThat(storedIdType(tenant, legacy.id())).isNull();
        assertThat(in(tenant, () -> tickets.findById(passport.id())).orElseThrow().recipient())
                .isEqualTo(passport.recipient());
        assertThat(in(tenant, () -> tickets.findById(eu.id())).orElseThrow().recipient().idType())
                .isEqualTo(RecipientIdType.VAT_NUMBER);
        assertThat(in(tenant, () -> tickets.findById(spanish.id())).orElseThrow().recipient().idType()).isNull();
        TicketRecipient old = in(tenant, () -> tickets.findById(legacy.id())).orElseThrow().recipient();
        assertThat(old.idType()).isNull();
        assertThat(old.idTypeCode()).as("sent again as it always was").isEqualTo("04");
    }

    @Test
    void anOrderIsChargedByOneTicketOnly() {
        String tenant = tenant();
        in(tenant, () -> tickets.add(ticket(TicketKind.SIMPLIFIED, 1, "order-1", null)));

        assertThatThrownBy(() -> in(tenant, () -> tickets.add(ticket(TicketKind.SIMPLIFIED, 2, "order-1", null))))
                .isInstanceOf(RuntimeException.class);
        assertThat(in(tenant, () -> tickets.findIssuedBetween(OffsetDateTime.parse("2026-10-09T00:00:00+02:00"),
                OffsetDateTime.parse("2026-10-10T00:00:00+02:00")))).hasSize(1);
    }

    @Test
    void lockingOriginalSerializesConcurrentReplacementChecks() throws Exception {
        String tenant = tenant();
        FiscalTicket sale = ticket(TicketKind.SIMPLIFIED, 1, "locked-order", null);
        in(tenant, () -> tickets.add(sale));
        var correction = new FiscalTicket.Correction(sale.id(), sale.fullNumber(), sale.issuedOn(), null);
        Callable<Boolean> replace = () -> in(tenant, () -> {
            tickets.lock(sale.id());
            if (tickets.findCorrection(sale.id(), TicketKind.REPLACEMENT).isPresent()) return false;
            tickets.add(ticket(TicketKind.REPLACEMENT, tickets.nextNumber("KH-F26"), "locked-order", correction));
            return true;
        });
        try (var pool = Executors.newFixedThreadPool(4)) {
            var futures = pool.invokeAll(java.util.Collections.nCopies(4, replace));
            int issued = 0;
            for (var result : futures) if (result.get()) issued++;
            assertThat(issued).isEqualTo(1);
        }
    }

    @Test
    void correctionsAreFoundFromTheTicketTheyCorrect() {
        String tenant = tenant();
        FiscalTicket sale = ticket(TicketKind.SIMPLIFIED, 1, "order-1", null);
        in(tenant, () -> tickets.add(sale));
        FiscalTicket refund = ticket(TicketKind.RECTIFYING, 1, "order-1",
                new FiscalTicket.Correction(sale.id(), sale.fullNumber(), sale.issuedOn(), "Wrong dish"));
        in(tenant, () -> tickets.add(refund));

        assertThat(in(tenant, () -> tickets.findCorrection(sale.id(), TicketKind.RECTIFYING)))
                .map(FiscalTicket::fullNumber).hasValue(refund.fullNumber());
        assertThat(in(tenant, () -> tickets.findCorrection(sale.id(), TicketKind.REPLACEMENT))).isEmpty();
        // A refund is not a sale: the order still points at the ticket that charged it
        assertThat(in(tenant, () -> tickets.findSaleByOrderId("order-1"))).map(FiscalTicket::id).hasValue(sale.id());
    }

    @Test
    void aCustomerCorrectionIsStoredInTheCorrectiveSeriesAndFoundFromTheInvoiceItCorrects() {
        String tenant = tenant();
        FiscalTicket full = ticket(TicketKind.FULL, 1, "order-1", null);
        in(tenant, () -> tickets.add(full));
        FiscalTicket base = ticket(TicketKind.CUSTOMER_CORRECTION, 1, "order-1",
                new FiscalTicket.Correction(full.id(), full.fullNumber(), full.issuedOn(), null));
        TicketRecipient right = new TicketRecipient("B09767898", "ES", "Acme Hostelería SL", "Calle Real 1");
        FiscalTicket correction = new FiscalTicket(base.id(), base.kind(), base.series(), base.number(), base.fullNumber(),
                false, base.issuedAt(), base.issuedBy(), base.issuer(), right, base.lines(), base.discount(), base.total(),
                base.vat(), base.tip(), base.paymentMethod(), null, null, base.corrects(), base.orderIds(),
                base.orderNumbers(), base.tableName(), null);
        in(tenant, () -> tickets.add(correction));

        FiscalTicket read = in(tenant, () -> tickets.findCorrection(full.id(), TicketKind.CUSTOMER_CORRECTION)).orElseThrow();
        assertThat(read.fullNumber()).isEqualTo("KH-R26-000001");
        assertThat(read.kind()).isEqualTo(TicketKind.CUSTOMER_CORRECTION);
        assertThat(read.recipient()).isEqualTo(right);
        assertThat(read.corrects().ticketId()).isEqualTo(full.id());
        assertThat(in(tenant, () -> tickets.findById(full.id())).orElseThrow().recipient())
                .as("the corrected invoice reads as issued").isEqualTo(full.recipient());
        // Not a sale: the order still points at the invoice that charged it
        assertThat(in(tenant, () -> tickets.findSaleByOrderId("order-1"))).map(FiscalTicket::id).hasValue(full.id());
    }

    @Test
    void aCancelledTicketStaysAndFreesItsOrdersToBeChargedAgain() {
        String tenant = tenant();
        var sale = in(tenant, () -> tickets.add(ticket(TicketKind.SIMPLIFIED, 1, "order-1", null)));
        var cancellation = new es.brasatech.fastbite.domain.fiscal.TicketCancellation(sale.id(),
                OffsetDateTime.parse("2026-10-09T23:40:00+02:00"), "maria", "Wrong table");

        in(tenant, () -> { tickets.cancel(cancellation); return null; });

        assertThat(in(tenant, () -> tickets.findCancellation(sale.id()))).hasValue(cancellation);
        assertThat(in(tenant, () -> tickets.findById(sale.id()))).as("the ticket itself never changes").isPresent();
        assertThat(in(tenant, () -> tickets.findSaleByOrderId("order-1"))).isEmpty();
        var again = in(tenant, () -> tickets.add(ticket(TicketKind.SIMPLIFIED, 2, "order-1", null)));
        assertThat(in(tenant, () -> tickets.findSaleByOrderId("order-1"))).map(FiscalTicket::id).hasValue(again.id());
        assertThatThrownBy(() -> in(tenant, () -> { tickets.cancel(cancellation); return null; }))
                .as("cancelled once only").isInstanceOf(RuntimeException.class);
    }

    private FiscalTicketService ticketService() {
        FiscalProfileService profiles = mock(FiscalProfileService.class);
        when(profiles.get()).thenReturn(new FiscalProfile("Ana García López", "Kebab House", "12345678Z",
                "Calle Mayor 12", "28013", "Madrid", "Madrid", null, null, "KH", new BigDecimal("10")));
        PlatformEnvironment sandbox = new PlatformEnvironment("sandbox");
        VerifactuAuthorizationGate gate = new VerifactuAuthorizationGate(sandbox, profiles,
                mock(VerifactuAuthorizationService.class));
        return new FiscalTicketService(mock(OrderService.class), tickets, profiles, sandbox, mock(TableService.class),
                mock(VerifactuService.class), gate,
                Clock.fixed(Instant.parse("2026-10-09T11:00:00Z"), ZoneId.of("Europe/Madrid")));
    }

    @Test
    void concurrentRefundAndRecipientCorrectionNeverRefundSupersededVersionOrDoubleRefund() throws Exception {
        String tenant = tenant();
        FiscalTicketService service = ticketService();
        FiscalTicket full = in(tenant, () -> tickets.add(ticket(TicketKind.FULL, 1, "race-order", null)));
        FiscalTicket first = in(tenant, () -> service.correctRecipient(full.id(),
                new TicketRecipient("B09767898", "ES", "Halfway SL", "Calle Real 1"), "WRONG_TAX_ID", null, "manager"));
        TicketRecipient finalCustomer = new TicketRecipient("B09767898", "ES", "Final SL", "Calle Real 1");

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<FiscalTicket> refundFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return in(tenant, () -> service.refund(full.id(), "Wrong dish", "manager"));
            });
            Future<Object> correctFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                try {
                    return in(tenant, () -> service.correctRecipient(first.id(), finalCustomer,
                            "WRONG_CUSTOMER", null, "manager"));
                } catch (LocalizedRejection rejection) {
                    return rejection;
                }
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            FiscalTicket refund = refundFuture.get(15, TimeUnit.SECONDS);
            Object correctionOutcome = correctFuture.get(15, TimeUnit.SECONDS);

            if (correctionOutcome instanceof FiscalTicket second) {
                assertThat(refund.corrects().ticketId())
                        .as("if correction won first, refund must target the new latest correction")
                        .isEqualTo(second.id());
                assertThat(refund.recipient()).isEqualTo(finalCustomer);
            } else {
                assertThat(correctionOutcome).isInstanceOf(LocalizedRejection.class);
                assertThat(((LocalizedRejection) correctionOutcome).key()).isEqualTo("ticket.error.alreadyRefunded");
                assertThat(refund.corrects().ticketId()).isEqualTo(first.id());
            }

            List<FiscalTicket> all = in(tenant, tickets::findAll);
            assertThat(all).filteredOn(t -> t.kind() == TicketKind.RECTIFYING).hasSize(1);
            assertThat(in(tenant, () -> tickets.findCorrection(refund.corrects().ticketId(),
                    TicketKind.CUSTOMER_CORRECTION)))
                    .as("the refunded ticket is never superseded by a later correction")
                    .isEmpty();
        }
    }

    @Test
    void concurrentRecipientCorrectionsNeverForkTheChain() throws Exception {
        String tenant = tenant();
        FiscalTicketService service = ticketService();
        FiscalTicket full = in(tenant, () -> tickets.add(ticket(TicketKind.FULL, 1, "fork-order", null)));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Object> correctA = () -> {
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            try {
                return in(tenant, () -> service.correctRecipient(full.id(),
                        new TicketRecipient("B09767898", "ES", "Branch A SL", "Calle Real 1"),
                        "WRONG_CUSTOMER", null, "manager"));
            } catch (LocalizedRejection rejection) {
                return rejection;
            }
        };
        Callable<Object> correctB = () -> {
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            try {
                return in(tenant, () -> service.correctRecipient(full.id(),
                        new TicketRecipient("B09767898", "ES", "Branch B SL", "Calle Real 2"),
                        "WRONG_CUSTOMER", null, "manager"));
            } catch (LocalizedRejection rejection) {
                return rejection;
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Object> f1 = pool.submit(correctA);
            Future<Object> f2 = pool.submit(correctB);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Object> outcomes = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
            assertThat(outcomes).filteredOn(FiscalTicket.class::isInstance).hasSize(1);
            assertThat(outcomes).filteredOn(LocalizedRejection.class::isInstance)
                    .extracting(o -> ((LocalizedRejection) o).key())
                    .containsExactly("ticket.error.alreadyCorrected");
            List<FiscalTicket> all = in(tenant, tickets::findAll);
            assertThat(all).filteredOn(t -> t.kind() == TicketKind.CUSTOMER_CORRECTION).hasSize(1);
        }
    }
}
