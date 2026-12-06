package es.brasatech.fastbite.application.fiscal;

import es.brasatech.fastbite.application.order.OrderService;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.table.TableService;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationGate;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationRequiredException;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService;
import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.fiscal.CustomerCorrectionReason;
import es.brasatech.fastbite.domain.fiscal.FiscalTicket;
import es.brasatech.fastbite.domain.fiscal.PaymentMethod;
import es.brasatech.fastbite.domain.fiscal.TicketCancellation;
import es.brasatech.fastbite.domain.fiscal.TicketKind;
import es.brasatech.fastbite.domain.fiscal.RecipientIdType;
import es.brasatech.fastbite.domain.fiscal.TicketRecipient;
import es.brasatech.fastbite.domain.order.CartItem;
import es.brasatech.fastbite.domain.order.Order;
import es.brasatech.fastbite.domain.order.OrderChannel;
import es.brasatech.fastbite.domain.order.OrderPaymentStatus;
import es.brasatech.fastbite.domain.product.ProductCustomizer;
import es.brasatech.fastbite.domain.table.Table;
import es.brasatech.fastbite.domain.table.TableStatus;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FiscalTicketServiceTest {

    /** Tickets kept in memory, numbered like the database does. */
    static class MemoryTickets implements FiscalTicketRepository {
        final Map<String, Integer> series = new HashMap<>();
        final List<FiscalTicket> issued = new ArrayList<>();
        final Map<String, TicketCancellation> cancelled = new HashMap<>();
        Consumer<String> onLock = id -> { };

        @Override public void lock(String id) { onLock.accept(id); }

        public int nextNumber(String name) { return series.merge(name, 1, Integer::sum); }
        public FiscalTicket add(FiscalTicket ticket) { issued.add(ticket); return ticket; }
        public Optional<FiscalTicket> findById(String id) { return issued.stream().filter(t -> t.id().equals(id)).findFirst(); }
        public Optional<FiscalTicket> findSaleByOrderId(String orderId) {
            return issued.stream().filter(t -> (t.kind() == TicketKind.SIMPLIFIED || t.kind() == TicketKind.FULL)
                    && t.orderIds().contains(orderId) && !cancelled.containsKey(t.id())).findFirst();
        }
        public void cancel(TicketCancellation cancellation) { cancelled.put(cancellation.ticketId(), cancellation); }
        public Optional<TicketCancellation> findCancellation(String ticketId) {
            return Optional.ofNullable(cancelled.get(ticketId));
        }
        public List<TicketCancellation> findCancellationsBetween(OffsetDateTime from, OffsetDateTime to) {
            return cancelled.values().stream().filter(c -> !c.at().isBefore(from) && c.at().isBefore(to)).toList();
        }
        public Optional<FiscalTicket> findCorrection(String ticketId, TicketKind kind) {
            return issued.stream().filter(t -> t.kind() == kind && t.corrects() != null
                    && t.corrects().ticketId().equals(ticketId)).findFirst();
        }
        public List<FiscalTicket> findIssuedBetween(OffsetDateTime from, OffsetDateTime to) {
            return issued.stream().filter(t -> !t.issuedAt().isBefore(from) && t.issuedAt().isBefore(to)).toList();
        }
        public boolean anyRealTicket() { return issued.stream().anyMatch(t -> !t.training()); }
    }

    static final FiscalProfile ANA = new FiscalProfile("Ana García López", "Kebab House", "12345678Z", "Calle Mayor 12",
            "28013", "Madrid", "Madrid", null, null, "KH", new BigDecimal("10"));
    static final Clock NOON = Clock.fixed(Instant.parse("2026-10-09T11:00:00Z"), ZoneId.of("Europe/Madrid"));

    OrderService orders = mock(OrderService.class);
    FiscalProfileService profiles = mock(FiscalProfileService.class);
    TableService tables = mock(TableService.class);
    MemoryTickets tickets = new MemoryTickets();
    es.brasatech.fastbite.application.verifactu.VerifactuService verifactu =
            mock(es.brasatech.fastbite.application.verifactu.VerifactuService.class);
    VerifactuAuthorizationService authorizations = mock(VerifactuAuthorizationService.class);
    VerifactuAuthorizationGate productionGate = new VerifactuAuthorizationGate(
            new PlatformEnvironment("production"), profiles, authorizations);
    VerifactuAuthorizationGate sandboxGate = new VerifactuAuthorizationGate(
            new PlatformEnvironment("sandbox"), profiles, authorizations);
    FiscalTicketService production = new FiscalTicketService(orders, tickets, profiles,
            new PlatformEnvironment("production"), tables, verifactu, productionGate, NOON);
    FiscalTicketService sandbox = new FiscalTicketService(orders, tickets, profiles,
            new PlatformEnvironment("sandbox"), tables, verifactu, sandboxGate, NOON);

    Order kebab;
    Order beer;

    @BeforeEach
    void setUp() {
        TenantContext.setCurrentTenant("bistro");
        when(profiles.get()).thenReturn(ANA);
        when(authorizations.isCollaborationActive()).thenReturn(true);
        when(authorizations.hasValidAuthorization("12345678Z")).thenReturn(true);
        kebab = order(12, new CartItem("l1", "kebab", "Kebab", null, null, 2,
                List.of(new ProductCustomizer("garlic", "Garlic sauce", new BigDecimal("0.50"), 1)), new BigDecimal("6.50"),
                new BigDecimal("10.00")));
        beer = order(13, new CartItem("l2", "beer", "Beer to go", null, null, 1, List.of(), new BigDecimal("3.63"),
                new BigDecimal("21.00")));
        when(tables.findTableByOrderId(kebab.id())).thenReturn(Optional.of(
                new Table("t4", "Terrace 4", 4, TableStatus.OCCUPIED, true, List.of(kebab.id(), beer.id()))));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private Order order(int number, CartItem line) {
        Order order = new Order(List.of(line), number, OrderPaymentStatus.UNPAID, OrderChannel.TABLE, "es");
        when(orders.findById(order.id())).thenReturn(Optional.of(order));
        return order;
    }

    @Test
    void aTableBillIsOneTicketWithItsVatPerRateAndTheChange() {
        FiscalTicket ticket = production.settle(List.of(kebab.id(), beer.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CASH, new BigDecimal("20.00")), null, "carla");

        assertThat(ticket.kind()).isEqualTo(TicketKind.SIMPLIFIED);
        assertThat(ticket.fullNumber()).isEqualTo("KH-T26-000001");
        assertThat(ticket.training()).isFalse();
        assertThat(ticket.issuedOn()).isEqualTo(LocalDate.of(2026, 10, 9));
        assertThat(ticket.issuedAt().getOffset().getId()).isEqualTo("+02:00");
        assertThat(ticket.total()).isEqualByComparingTo("17.63"); // 2 x (6.50 + 0.50) + 3.63
        assertThat(ticket.vat().lines()).hasSize(2);
        assertThat(ticket.vat().lines().get(0).rate()).isEqualByComparingTo("21");
        assertThat(ticket.vat().lines().get(0).vat()).isEqualByComparingTo("0.63");
        assertThat(ticket.vat().lines().get(1).vat()).isEqualByComparingTo("1.27");
        assertThat(ticket.change()).isEqualByComparingTo("2.37");
        assertThat(ticket.issuer().taxId()).isEqualTo("12345678Z");
        assertThat(ticket.tableName()).isEqualTo("Terrace 4");
        assertThat(ticket.orderNumbers()).isEqualTo("12, 13");
        assertThat(ticket.lines().getFirst().options()).extracting(TicketLine -> TicketLine.name()).containsExactly("Garlic sauce");
        verify(orders).markOrderPaid(kebab.id());
        verify(orders).markOrderPaid(beer.id());
        verify(verifactu).record(ticket);
    }

    @Test
    void ticketsAreNumberedOneAfterAnotherAndFullInvoicesHaveTheirOwnSeries() {
        production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null), null, "carla");
        FiscalTicket invoice = production.settle(List.of(beer.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("b12345674", "es", "Acme SL", "Calle Real 1"), "carla");

        assertThat(tickets.issued).extracting(FiscalTicket::fullNumber).containsExactly("KH-T26-000001", "KH-F26-000001");
        assertThat(invoice.kind()).isEqualTo(TicketKind.FULL);
        assertThat(invoice.recipient().taxId()).isEqualTo("B12345674");
        assertThat(invoice.cashReceived()).isNull();
    }

    @Test
    void anOrderIsChargedOnceAndNeverWithoutEnoughCash() {
        production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null), null, "carla");
        when(orders.findById(kebab.id())).thenReturn(Optional.of(kebab.setPaymentStatus(OrderPaymentStatus.PAID)));

        assertThatThrownBy(() -> production.settle(List.of(kebab.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CARD, null), null, "carla"))
                .isInstanceOf(LocalizedRejection.class).hasMessageContaining("already paid");
        assertThatThrownBy(() -> production.settle(List.of(beer.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CASH, new BigDecimal("1.00")), null, "carla"))
                .isInstanceOf(LocalizedRejection.class).hasMessageContaining("cash");
        assertThat(tickets.issued).hasSize(1);
        verify(orders, never()).markOrderPaid(beer.id());
    }

    @Test
    void productionRefusesToChargeWithoutCompleteBusinessDetails() {
        when(profiles.get()).thenReturn(FiscalProfile.EMPTY);

        assertThat(production.ready()).isFalse();
        assertThatThrownBy(() -> production.settle(List.of(kebab.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CARD, null), null, "carla"))
                .isInstanceOf(LocalizedRejection.class);
        verify(orders, never()).markOrderPaid(any());
    }

    @Test
    void theSandboxIssuesTrainingTicketsInTheirOwnSeriesEvenWithoutDetails() {
        when(profiles.get()).thenReturn(FiscalProfile.EMPTY);

        FiscalTicket ticket = sandbox.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                null, "carla");

        assertThat(sandbox.ready()).isTrue();
        assertThat(ticket.training()).isTrue();
        assertThat(ticket.fullNumber()).isEqualTo("TEST-DEMO-T26-000001");
        assertThat(tickets.anyRealTicket()).isFalse();
    }

    @Test
    void anOnlinePaymentIsRecordedOnceWithItsTip() {
        FiscalTicket first = production.settleOnline(kebab.id(), new BigDecimal("1.40"), "pi_123");
        FiscalTicket again = production.settleOnline(kebab.id(), new BigDecimal("1.40"), "pi_123");

        assertThat(again).isSameAs(first);
        assertThat(first.paymentMethod()).isEqualTo(PaymentMethod.ONLINE);
        assertThat(first.tip()).isEqualByComparingTo("1.40");
        assertThat(first.charged()).isEqualByComparingTo("15.40");
        assertThat(first.paymentReference()).isEqualTo("pi_123");
        assertThat(tickets.issued).hasSize(1);
    }

    @Test
    void aRefundReversesTheWholeTicketOnceAndMarksTheOrdersRefunded() {
        FiscalTicket sale = production.settleOnline(kebab.id(), new BigDecimal("1.40"), "pi_123");

        FiscalTicket refund = production.refund(sale.id(), "Wrong dish", "manager");

        assertThat(refund.kind()).isEqualTo(TicketKind.RECTIFYING);
        assertThat(refund.fullNumber()).isEqualTo("KH-R26-000001");
        assertThat(refund.total()).isEqualByComparingTo("-14.00");
        assertThat(refund.tip()).isEqualByComparingTo("-1.40");
        assertThat(refund.vat().vat()).isEqualByComparingTo("-1.27");
        assertThat(refund.corrects().fullNumber()).isEqualTo(sale.fullNumber());
        assertThat(refund.corrects().reason()).isEqualTo("Wrong dish");
        verify(orders).markOrderRefunded(kebab.id());
        assertThatThrownBy(() -> production.refund(sale.id(), "Again", "manager")).isInstanceOf(LocalizedRejection.class);
        assertThatThrownBy(() -> production.refund(refund.id(), "Undo", "manager")).isInstanceOf(LocalizedRejection.class);
        assertThatThrownBy(() -> production.refund(sale.id(), " ", "manager")).isInstanceOf(LocalizedRejection.class);
    }

    @Test
    void aSimplifiedTicketCanBeReplacedByAFullInvoiceOnceWhichIsThenTheOneToRefund() {
        FiscalTicket sale = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                null, "carla");

        FiscalTicket invoice = production.replace(sale.id(), new TicketRecipient("04409414364", "FR", "Dupont SARL", null),
                "carla");

        assertThat(invoice.kind()).isEqualTo(TicketKind.REPLACEMENT);
        assertThat(invoice.fullNumber()).isEqualTo("KH-F26-000001");
        assertThat(invoice.total()).isEqualByComparingTo(sale.total());
        assertThat(invoice.corrects().ticketId()).isEqualTo(sale.id());
        assertThatThrownBy(() -> production.replace(sale.id(), new TicketRecipient("B12345674", "ES", "Acme", null), "carla"))
                .isInstanceOf(LocalizedRejection.class);
        assertThatThrownBy(() -> production.refund(sale.id(), "Wrong", "manager"))
                .isInstanceOf(LocalizedRejection.class).hasMessageContaining(invoice.fullNumber());
        assertThat(production.refund(invoice.id(), "Wrong", "manager").kind()).isEqualTo(TicketKind.RECTIFYING);
    }

    @Test
    void aFullInvoiceNeedsAValidCustomer() {
        assertThatThrownBy(() -> production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678A", "ES", "Ana", null), "carla"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("recipient.error.taxIdInvalid");
        assertThat(tickets.issued).isEmpty();
    }

    @Test
    void anEuVatNumberIsCheckedOfflineAtTheCounterTheReplacementAndTheCorrection() {
        assertThatThrownBy(() -> production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("DE113866164", "DE", "Müller GmbH", null), "carla"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("recipient.error.vatInvalid");
        FiscalTicket sale = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                null, "carla");
        assertThatThrownBy(() -> production.replace(sale.id(), new TicketRecipient("FR12345678901", "FR", "Dupont SARL", null),
                "carla"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("recipient.error.vatInvalid");

        FiscalTicket full = production.settle(List.of(beer.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("113 866 163", "de", "Müller GmbH", null), "carla");
        assertThat(full.recipient().taxId()).as("written with its prefix, as the AEAT takes it").isEqualTo("DE113866163");
        assertThatThrownBy(() -> production.correctRecipient(full.id(),
                new TicketRecipient("EL039868211", "GR", "Taverna Kriti", null), "WRONG_TAX_ID", null, "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("recipient.error.vatInvalid");
        FiscalTicket corrective = production.correctRecipient(full.id(),
                new TicketRecipient("039868210", "GR", "Taverna Kriti", null), "WRONG_TAX_ID", null, "manager");
        assertThat(corrective.recipient().taxId()).isEqualTo("EL039868210");
    }

    @Test
    void aStoredInvoiceWhoseVatNumberWouldNoLongerPassIsStillRefundedAsIssued() {
        FiscalTicket full = production.settle(List.of(beer.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("DE113866163", "DE", "Müller GmbH", null), "carla");
        // As read back from a ticket issued before the offline check: a number without prefix and a wrong check digit
        TicketRecipient old = new TicketRecipient("12345678901", "FR", "Dupont SARL", null, RecipientIdType.VAT_NUMBER);
        FiscalTicket stored = new FiscalTicket(full.id(), full.kind(), full.series(), full.number(), full.fullNumber(),
                full.training(), full.issuedAt(), full.issuedBy(), full.issuer(), old, full.lines(), full.discount(),
                full.total(), full.vat(), full.tip(), full.paymentMethod(), full.cashReceived(), full.change(),
                full.corrects(), full.orderIds(), full.orderNumbers(), full.tableName(), full.paymentReference());
        tickets.issued.set(tickets.issued.indexOf(full), stored);

        FiscalTicket refund = production.refund(full.id(), "Wrong dish", "manager");

        assertThat(refund.recipient()).as("the refund names the customer exactly as the invoice did").isEqualTo(old);
    }

    @Test
    void aCustomerFromOutsideTheEuNeedsADocumentTypeWhichTheReplacementAndItsRefundCarry() {
        assertThatThrownBy(() -> production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("X1234567", "US", "John Smith", null), "carla"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("recipient.error.idType");
        assertThat(tickets.issued).isEmpty();

        FiscalTicket full = production.settle(List.of(beer.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("X1234567", "US", "John Smith", null, RecipientIdType.PASSPORT), "carla");
        FiscalTicket refund = production.refund(full.id(), "Wrong dish", "manager");
        assertThat(full.recipient().idType()).isEqualTo(RecipientIdType.PASSPORT);
        assertThat(refund.kind()).isEqualTo(TicketKind.RECTIFYING);
        assertThat(refund.recipient()).as("R1 names the original customer, document included").isEqualTo(full.recipient());

        FiscalTicket sale = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                null, "carla");
        FiscalTicket replacement = production.replace(sale.id(),
                new TicketRecipient("A9876543", "CH", "Hans Muster", null, RecipientIdType.OTHER_DOCUMENT), "carla");
        FiscalTicket replacementRefund = production.refund(replacement.id(), "Wrong", "manager");
        assertThat(replacement.recipient().idTypeCode()).isEqualTo("06");
        assertThat(replacementRefund.recipient().idType()).isEqualTo(RecipientIdType.OTHER_DOCUMENT);
    }

    @Test
    void aWrongCustomerIsCorrectedWithACorrectiveInvoiceThatReplacesTheInvoiceAndLeavesItAsIssued() {
        FiscalTicket full = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678Z", "ES", "Acme SL", "Calle Real 1"), "carla");

        FiscalTicket corrective = production.correctRecipient(full.id(),
                new TicketRecipient("b12345674", "es", "Acme Hostelería SL", "Calle Real 1"), "WRONG_TAX_ID", null, "manager");

        assertThat(corrective.kind()).isEqualTo(TicketKind.CUSTOMER_CORRECTION);
        assertThat(corrective.fullNumber()).as("the corrective series").isEqualTo("KH-R26-000001");
        assertThat(corrective.recipient()).isEqualTo(new TicketRecipient("B12345674", "ES", "Acme Hostelería SL", "Calle Real 1"));
        assertThat(corrective.corrects().ticketId()).isEqualTo(full.id());
        assertThat(corrective.corrects().fullNumber()).isEqualTo(full.fullNumber());
        assertThat(corrective.lines()).isEqualTo(full.lines());
        assertThat(corrective.total()).isEqualByComparingTo(full.total());
        assertThat(corrective.vat()).isEqualTo(full.vat());
        assertThat(corrective.paymentMethod()).isEqualTo(full.paymentMethod());
        assertThat(corrective.orderIds()).isEqualTo(full.orderIds());
        assertThat(tickets.issued).as("the invoice it corrects stays as it was issued").contains(full);
        verify(verifactu).record(corrective);
        verify(orders, never()).markOrderRefunded(any());
        assertThat(corrective.corrects().reason()).as("kept in Spanish, for an inspector").isEqualTo("NIF erróneo");
        assertThat(corrective.issuedBy()).isEqualTo("manager");
    }

    @Test
    void aCustomerCorrectionNeedsAReasonAndOtherNeedsANote() {
        FiscalTicket full = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678Z", "ES", "Acme SL", null), "carla");
        TicketRecipient right = new TicketRecipient("B12345674", "ES", "Acme SL", null);

        for (String missing : new String[]{null, "", "  ", "TYPO"}) {
            assertThatThrownBy(() -> production.correctRecipient(full.id(), right, missing, "a note", "manager"))
                    .as(String.valueOf(missing))
                    .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                    .isEqualTo("ticket.error.correctReason");
        }
        assertThatThrownBy(() -> production.correctRecipient(full.id(), right, "OTHER", "   ", "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.correctReasonNote");
        assertThatThrownBy(() -> production.correctRecipient(full.id(), right, "WRONG_CUSTOMER", "x".repeat(171), "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.correctReasonLong");
        assertThat(tickets.issued).as("nothing issued without a reason").hasSize(1);
        verify(verifactu, never()).record(org.mockito.ArgumentMatchers.argThat(FiscalTicket::customerCorrection));

        FiscalTicket corrective = production.correctRecipient(full.id(), right, "other", "  invoice  for the other branch ",
                "manager");

        assertThat(corrective.corrects().reason()).isEqualTo("Otro: invoice for the other branch");
        assertThat(corrective.customerCorrectionReason())
                .isEqualTo(new CustomerCorrectionReason(CustomerCorrectionReason.Code.OTHER, "invoice for the other branch"));
    }

    @Test
    void anInvoiceIsCorrectedOnceAndAgainOnlyThroughItsLatestCorrection() {
        FiscalTicket full = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678Z", "ES", "Acme SL", null), "carla");
        FiscalTicket first = production.correctRecipient(full.id(), new TicketRecipient("B12345674", "ES", "Acme SL", null), "WRONG_TAX_ID", null, "manager");

        assertThatThrownBy(() -> production.correctRecipient(full.id(),
                new TicketRecipient("B12345674", "ES", "Acme Hostelería SL", null), "WRONG_TAX_ID", null, "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.alreadyCorrected");
        FiscalTicket second = production.correctRecipient(first.id(),
                new TicketRecipient("B12345674", "ES", "Acme Hostelería SL", null), "WRONG_TAX_ID", null, "manager");

        assertThat(second.corrects().ticketId()).as("a chain: the second corrects the first").isEqualTo(first.id());
        assertThat(second.fullNumber()).isEqualTo("KH-R26-000002");
        assertThat(production.corrections(full.id())).containsExactly(first);
        assertThat(tickets.issued).filteredOn(t -> t.kind() == TicketKind.CUSTOMER_CORRECTION).hasSize(2);
    }

    @Test
    void aRefundAfterACorrectionRefundsTheLatestCorrectionAndNamesTheCorrectedCustomer() {
        FiscalTicket sale = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                null, "carla");
        FiscalTicket replacement = production.replace(sale.id(), new TicketRecipient("12345678Z", "ES", "Wrong SL", null), "carla");
        TicketRecipient right = new TicketRecipient("B12345674", "ES", "Acme SL", null);
        FiscalTicket corrective = production.correctRecipient(replacement.id(), right, "WRONG_TAX_ID", null, "manager");

        FiscalTicket refund = production.refund(replacement.id(), "Wrong dish", "manager");

        assertThat(refund.kind()).isEqualTo(TicketKind.RECTIFYING);
        assertThat(refund.recipient()).isEqualTo(right);
        assertThat(refund.corrects().ticketId()).as("the invoice that stands is refunded").isEqualTo(corrective.id());
        assertThat(refund.total()).isEqualByComparingTo(corrective.total().negate());
        verify(orders).markOrderRefunded(kebab.id());
        assertThatThrownBy(() -> production.refund(corrective.id(), "Again", "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.alreadyRefunded");
        assertThatThrownBy(() -> production.correctRecipient(corrective.id(), new TicketRecipient("B12345674", "ES", "Other SL", null), "WRONG_TAX_ID", null,
                "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.alreadyRefunded");
    }

    @Test
    void aCorrectedInvoiceCanOnlyBeRefundedOnceRegardlessOfWhichVersionIsRefunded() {
        FiscalTicket full = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678Z", "ES", "Wrong SL", null), "carla");
        FiscalTicket first = production.correctRecipient(full.id(),
                new TicketRecipient("B12345674", "ES", "Halfway SL", null), "WRONG_TAX_ID", null, "manager");
        FiscalTicket second = production.correctRecipient(first.id(),
                new TicketRecipient("B12345674", "ES", "Right SL", null), "WRONG_CUSTOMER", null, "manager");

        FiscalTicket refund = production.refund(full.id(), "Wrong dish", "manager");
        assertThat(refund.corrects().ticketId()).isEqualTo(second.id());

        for (FiscalTicket version : List.of(full, first, second)) {
            assertThatThrownBy(() -> production.refund(version.id(), "Again", "manager"))
                    .as("refunding %s after refund", version.fullNumber())
                    .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                    .isEqualTo("ticket.error.alreadyRefunded");
        }

        FiscalTicket full2 = production.settle(List.of(beer.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678Z", "ES", "Wrong 2 SL", null), "carla");
        FiscalTicket corr2 = production.correctRecipient(full2.id(),
                new TicketRecipient("B12345674", "ES", "Right 2 SL", null), "WRONG_TAX_ID", null, "manager");
        production.refund(corr2.id(), "Wrong dish", "manager");

        assertThatThrownBy(() -> production.refund(full2.id(), "Again on original", "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.alreadyRefunded");
    }

    @Test
    void aRefundReResolvesCurrentVersionIfAnotherCorrectionCommitsWhileWaitingForTheLock() {
        FiscalTicket full = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678Z", "ES", "Wrong SL", null), "carla");
        FiscalTicket first = production.correctRecipient(full.id(),
                new TicketRecipient("B12345674", "ES", "Halfway SL", null), "WRONG_TAX_ID", null, "manager");
        TicketRecipient latest = new TicketRecipient("B12345674", "ES", "Final SL", null);

        // Simulate a concurrent correctRecipient(first) committing while refund(full) waits on lock(first)
        List<FiscalTicket> concurrent = new ArrayList<>();
        tickets.onLock = id -> {
            if (id.equals(first.id()) && concurrent.isEmpty()) {
                tickets.onLock = ignored -> { };
                concurrent.add(production.correctRecipient(first.id(), latest, "WRONG_CUSTOMER", null, "manager"));
            }
        };

        FiscalTicket refund = production.refund(full.id(), "Wrong dish", "manager");

        assertThat(concurrent).hasSize(1);
        FiscalTicket second = concurrent.getFirst();
        assertThat(refund.corrects().ticketId()).as("must refund the latest correction, not the superseded one")
                .isEqualTo(second.id());
        assertThat(refund.recipient()).isEqualTo(latest);
        assertThatThrownBy(() -> production.refund(second.id(), "Again", "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.alreadyRefunded");
    }

    @Test
    void onlyAnInvoiceNamingACustomerIsCorrectedWithNewValidDetailsAndACorrectedOneIsNotCancelled() {
        FiscalTicket simplified = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                null, "carla");
        FiscalTicket full = production.settle(List.of(beer.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678Z", "ES", "Acme SL", null), "carla");

        assertThatThrownBy(() -> production.correctRecipient(simplified.id(), new TicketRecipient("B12345674", "ES", "Acme", null), "WRONG_TAX_ID", null, "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.correctKind");
        assertThatThrownBy(() -> production.correctRecipient(full.id(), new TicketRecipient("12345678A", "ES", "Acme SL", null), "WRONG_TAX_ID", null, "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("recipient.error.taxIdInvalid");
        assertThatThrownBy(() -> production.correctRecipient(full.id(), new TicketRecipient("12345678z", "es", "Acme SL", null), "WRONG_TAX_ID", null, "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.correctSame");
        assertThat(tickets.issued).hasSize(2);

        production.correctRecipient(full.id(), new TicketRecipient("B12345674", "ES", "Acme SL", null), "WRONG_TAX_ID", null, "manager");
        assertThatThrownBy(() -> production.cancel(full.id(), "Wrong table", "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.cancelCorrected");
    }

    @Test
    void aCancelledInvoiceIsNotCorrected() {
        FiscalTicket full = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                new TicketRecipient("12345678Z", "ES", "Acme SL", null), "carla");
        production.cancel(full.id(), "Wrong table", "manager");

        assertThatThrownBy(() -> production.correctRecipient(full.id(), new TicketRecipient("B12345674", "ES", "Acme SL", null), "WRONG_TAX_ID", null, "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.cancelled");
    }

    @Test
    void aTicketIssuedByMistakeIsCancelledAndItsOrdersCanBeChargedAgain() {
        FiscalTicket wrong = production.settle(List.of(kebab.id(), beer.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CARD, null), null, "carla");

        var result = production.cancel(wrong.id(), "Settled the wrong table", "manager");
        TicketCancellation cancellation = result.cancellation();

        assertThat(result.ordersMissing()).isFalse();
        assertThat(cancellation.reason()).isEqualTo("Settled the wrong table");
        assertThat(cancellation.by()).isEqualTo("manager");
        assertThat(production.cancellation(wrong.id())).hasValue(cancellation);
        verify(orders).markOrderUnpaid(kebab.id());
        verify(orders).markOrderUnpaid(beer.id());
        verify(verifactu).cancel(wrong);
        assertThat(tickets.issued).as("the ticket stays as it was issued").containsExactly(wrong);

        FiscalTicket right = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                null, "carla");
        assertThat(right.fullNumber()).as("a new number; the cancelled one is never reused").isEqualTo("KH-T26-000002");
    }

    @Test
    void aCancelledTicketIsNeitherCancelledAgainNorRefundedNorReplaced() {
        FiscalTicket wrong = production.settle(List.of(kebab.id()), FiscalTicketService.Payment.of(PaymentMethod.CARD, null),
                null, "carla");
        production.cancel(wrong.id(), "Wrong table", "manager");

        assertThatThrownBy(() -> production.cancel(wrong.id(), "Again", "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.cancelled");
        assertThatThrownBy(() -> production.refund(wrong.id(), "Refund", "manager"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.cancelled");
        assertThatThrownBy(() -> production.replace(wrong.id(), new TicketRecipient("B12345674", "ES", "Acme", null), "carla"))
                .isInstanceOf(LocalizedRejection.class).extracting(e -> ((LocalizedRejection) e).key())
                .isEqualTo("ticket.error.cancelled");
    }

    @Test
    void cancellingTicketWhenOrdersNoLongerExistReportsOrdersMissing() {
        FiscalTicket wrong = production.settle(List.of(kebab.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CARD, null), null, "carla");
        when(orders.findById(kebab.id())).thenReturn(Optional.empty());

        var result = production.cancel(wrong.id(), "Settled the wrong table", "manager");

        assertThat(result.ordersMissing()).isTrue();
        assertThat(result.cancellation().reason()).isEqualTo("Settled the wrong table");
        verify(orders).markOrderUnpaid(kebab.id());
    }

    @Test
    void onlyAnUntouchedCounterSaleOfTodayCanBeCancelled() {
        FiscalTicket online = production.settleOnline(kebab.id(), BigDecimal.ZERO, "pi_123");
        FiscalTicket sale = production.settle(List.of(beer.id()), FiscalTicketService.Payment.of(PaymentMethod.CASH,
                new BigDecimal("5.00")), null, "carla");
        FiscalTicketService tomorrow = new FiscalTicketService(orders, tickets, profiles, new PlatformEnvironment("production"),
                tables, verifactu, productionGate, Clock.offset(NOON, java.time.Duration.ofDays(1)));

        assertThat(key(() -> production.cancel(online.id(), "Mistake", "manager"))).isEqualTo("ticket.error.cancelOnline");
        assertThat(key(() -> production.cancel(sale.id(), " ", "manager"))).isEqualTo("ticket.error.cancelReason");
        assertThat(key(() -> tomorrow.cancel(sale.id(), "Mistake", "manager"))).isEqualTo("ticket.error.cancelLate");
        FiscalTicket refund = production.refund(sale.id(), "Wrong dish", "manager");
        assertThat(key(() -> production.cancel(sale.id(), "Mistake", "manager"))).isEqualTo("ticket.error.cancelCorrected");
        assertThat(key(() -> production.cancel(refund.id(), "Mistake", "manager"))).isEqualTo("ticket.error.cancelKind");
        verify(orders, never()).markOrderUnpaid(any());
    }

    @Test
    void productionBlocksEveryTicketPathWhenVerifactuAuthorisationIsMissingOrRevoked() {
        // First issue a valid ticket so we can also prove post-sale replace/refund/cancel are blocked after hold/revocation
        FiscalTicket existing = production.settle(List.of(beer.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CASH, new BigDecimal("5.00")), null, "carla");

        // Authorisation becomes unavailable (e.g. revoked or missing)
        when(authorizations.hasValidAuthorization("12345678Z")).thenReturn(false);

        assertThat(production.ready()).isFalse();
        assertThatThrownBy(() -> production.settle(List.of(kebab.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CASH, new BigDecimal("20.00")), null, "carla"))
                .isInstanceOf(VerifactuAuthorizationRequiredException.class);
        assertThatThrownBy(() -> production.settleOnline(kebab.id(), BigDecimal.ZERO, "pi_blocked"))
                .isInstanceOf(VerifactuAuthorizationRequiredException.class);
        assertThatThrownBy(() -> production.replace(existing.id(),
                new TicketRecipient("B09767898", "ES", "Cliente SL", "Calle 1"), "carla"))
                .isInstanceOf(VerifactuAuthorizationRequiredException.class);
        assertThatThrownBy(() -> production.refund(existing.id(), "Wrong dish", "manager"))
                .isInstanceOf(VerifactuAuthorizationRequiredException.class);
        assertThatThrownBy(() -> production.cancel(existing.id(), "Mistake", "manager"))
                .isInstanceOf(VerifactuAuthorizationRequiredException.class);

        // Sandbox remains completely unaffected even with no authorisation
        assertThat(sandbox.ready()).isTrue();
        FiscalTicket training = sandbox.settle(List.of(kebab.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CASH, new BigDecimal("20.00")), null, "carla");
        assertThat(training.training()).isTrue();
    }

    @Test
    void productionBlocksTicketIssuanceWhenCollaborationSwitchIsOff() {
        when(authorizations.isCollaborationActive()).thenReturn(false);
        assertThat(production.ready()).isFalse();
        assertThatThrownBy(() -> production.settle(List.of(kebab.id()),
                FiscalTicketService.Payment.of(PaymentMethod.CASH, new BigDecimal("20.00")), null, "carla"))
                .isInstanceOf(VerifactuAuthorizationRequiredException.class)
                .satisfies(ex -> assertThat(((VerifactuAuthorizationRequiredException) ex).reason())
                        .isEqualTo(VerifactuAuthorizationGate.HoldReason.COLLABORATION_INACTIVE));
    }

    private static String key(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        try {
            call.call();
        } catch (LocalizedRejection e) {
            return e.key();
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("Not refused");
    }
}
