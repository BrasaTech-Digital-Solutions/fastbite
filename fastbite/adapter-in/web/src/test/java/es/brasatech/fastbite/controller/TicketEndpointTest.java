package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.fiscal.FiscalTicketService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.config.WebConfig;
import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import es.brasatech.fastbite.domain.fiscal.FiscalTicket;
import es.brasatech.fastbite.domain.fiscal.PaymentMethod;
import es.brasatech.fastbite.domain.fiscal.RecipientIdType;
import es.brasatech.fastbite.domain.fiscal.TicketKind;
import es.brasatech.fastbite.domain.fiscal.TicketLine;
import es.brasatech.fastbite.domain.fiscal.TicketRecipient;
import es.brasatech.fastbite.domain.fiscal.VatBreakdown;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.security.TenantUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = TicketController.class, properties = "spring.messages.basename=i18n/messages")
@ContextConfiguration(classes = {TestConfig.class, TicketController.class, BadRequestAdvice.class, SecurityConfig.class,
        TenantRoutingResolver.class, WebConfig.class})
class TicketEndpointTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private FiscalTicketService tickets;
    @MockitoBean private FiscalProfileService fiscalProfiles;
    @MockitoBean private es.brasatech.fastbite.application.verifactu.VerifactuService verifactu;
    @MockitoBean private TenantLocationService tenantLocationService;

    private static final FiscalTicket SALE = new FiscalTicket("t1", TicketKind.SIMPLIFIED, "KH-T26", 7, "KH-T26-000007",
            false, OffsetDateTime.parse("2026-10-09T13:45:00+02:00"), "carla",
            new FiscalTicket.Issuer("Ana García López", "Kebab House", "12345678Z", "Calle Mayor 12", "28013", "Madrid",
                    "Madrid", null),
            null,
            List.of(new TicketLine("Kebab", 2, new BigDecimal("7.00"), new BigDecimal("14.00"), new BigDecimal("10.00"),
                    List.of(new TicketLine.Option("Garlic sauce", new BigDecimal("0.50"), 1)))),
            BigDecimal.ZERO, new BigDecimal("14.00"),
            VatBreakdown.of(List.of(new VatBreakdown.Amount(new BigDecimal("14.00"), new BigDecimal("10.00")))),
            BigDecimal.ZERO, PaymentMethod.CASH, new BigDecimal("20.00"), new BigDecimal("6.00"), null,
            List.of("o1"), "12", "Terrace 4", null);

    @BeforeEach
    void setUp() {
        es.brasatech.fastbite.config.RegisteredTenants.all(tenantLocationService);
        when(tenantLocationService.getLocationByCustomDomain(anyString())).thenReturn(Optional.empty());
        when(tickets.findById("t1")).thenReturn(Optional.of(SALE));
        when(tickets.today()).thenReturn(LocalDate.of(2026, 10, 9));
        when(tickets.issuedOn(any())).thenReturn(List.of(SALE));
        // The day's totals, worked out as the service does from the same tickets
        when(tickets.dayReport(any())).thenAnswer(call -> es.brasatech.fastbite.domain.fiscal.DayReport.of(
                call.getArgument(0), List.of(SALE), tickets.cancellation("t1").map(List::of).orElse(List.of())));
    }

    private static MockHttpServletRequestBuilder as(String role, MockHttpServletRequestBuilder request) {
        var authorities = AuthorityUtils.createAuthorityList(role);
        var user = new TenantUser("carla", "hash", true, authorities, "kebab");
        var session = new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT",
                new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, null, authorities)));
        return request.session(session).with(csrf()).header("Referer", "http://localhost/kebab/counter")
                .contentType(MediaType.APPLICATION_JSON);
    }

    @Test
    void onlineSaleAppearsOnTheTicketsListWithOnlinePaymentLabel() throws Exception {
        FiscalTicket online = new FiscalTicket("online", SALE.kind(), SALE.series(), SALE.number(), SALE.fullNumber(),
                SALE.training(), SALE.issuedAt(), "online", SALE.issuer(), SALE.recipient(), SALE.lines(), SALE.discount(),
                SALE.total(), SALE.vat(), SALE.tip(), PaymentMethod.ONLINE, null, null, null, SALE.orderIds(),
                SALE.orderNumbers(), SALE.tableName(), "pi_online");
        when(tickets.issuedOn(any())).thenReturn(List.of(online));
        mockMvc.perform(as("ROLE_CASHIER", get("/kebab/counter/tickets")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("KH-T26-000007"), containsString("Pagado online"))));
    }

    @Test
    void onlineGuestReplacementIsIdentifiedOnTheTicketsList() throws Exception {
        FiscalTicket online = new FiscalTicket("online", TicketKind.REPLACEMENT, SALE.series(), SALE.number(), SALE.fullNumber(),
                SALE.training(), SALE.issuedAt(), "cliente online", SALE.issuer(), SALE.recipient(), SALE.lines(), SALE.discount(),
                SALE.total(), SALE.vat(), SALE.tip(), PaymentMethod.ONLINE, null, null, null, SALE.orderIds(),
                SALE.orderNumbers(), SALE.tableName(), "pi_online");
        when(tickets.issuedOn(any())).thenReturn(List.of(online));
        mockMvc.perform(as("ROLE_CASHIER", get("/kebab/counter/tickets")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk()).andExpect(content().string(containsString("Solicitada por el cliente online")));
    }

    @Test
    void thePrintedTicketCarriesTheLegalDetails() throws Exception {
        mockMvc.perform(as("ROLE_CASHIER", get("/kebab/counter/tickets/t1")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("Factura simplificada"),
                        containsString("KH-T26-000007"),
                        containsString("NIF 12345678Z"),
                        containsString("Ana García López"),
                        containsString("09/10/2026 13:45"),
                        containsString("Garlic sauce"),
                        containsString("12,73"),  // VAT base at 10%
                        containsString("1,27"),   // VAT
                        containsString("Cambio"),
                        containsString("6,00"))));
    }

    @Test
    void thePrintedTicketCarriesItsTaxQrCode() throws Exception {
        var record = new es.brasatech.fastbite.domain.verifactu.VerifactuRecord("rec1", "t1", "REAL", 1, "F2",
                "12345678Z", "Ana García López", "KH-T26-000007", SALE.issuedOn(), SALE.issuedAt(), new BigDecimal("1.27"),
                new BigDecimal("14.00"), null, "ABC", es.brasatech.fastbite.domain.verifactu.Verifactu.qrUrl(true,
                "12345678Z", "KH-T26-000007", SALE.issuedOn(), new BigDecimal("14.00")), null, null, false,
                es.brasatech.fastbite.domain.verifactu.VerifactuRecord.Submission.PENDING);
        when(verifactu.findForTicket("t1")).thenReturn(Optional.of(record));

        mockMvc.perform(as("ROLE_CASHIER", get("/kebab/counter/tickets/t1")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("QR tributario:"),
                        containsString("<svg"),
                        containsString("VERI*FACTU"),
                        containsString("Factura verificable en la sede electrónica de la AEAT"))));
    }

    @Test
    void theDayListShowsTicketsAndWhatCanBeDoneWithThem() throws Exception {
        mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets")).locale(Locale.ENGLISH))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("KH-T26-000007"), containsString("Full invoice"),
                        containsString("data-action=\"refund\""))));
    }

    @Test
    void cashiersCannotRefund() throws Exception {
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/tickets/t1/refund")).content("{\"reason\":\"Wrong dish\"}")
                        .locale(Locale.forLanguageTag("es")))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Solo un encargado puede hacer devoluciones."));
        verify(tickets, never()).refund(any(), any(), any());
    }

    @Test
    void managersRefundAndGetTheCorrectiveInvoice() throws Exception {
        FiscalTicket refund = new FiscalTicket("r1", TicketKind.RECTIFYING, "KH-R26", 1, "KH-R26-000001", false,
                SALE.issuedAt(), "maria", SALE.issuer(), null, SALE.lines(), BigDecimal.ZERO, new BigDecimal("-14.00"),
                SALE.vat(), BigDecimal.ZERO, PaymentMethod.CASH, null, null,
                new FiscalTicket.Correction("t1", "KH-T26-000007", SALE.issuedOn(), "Wrong dish"), List.of("o1"), "12", null, null);
        when(tickets.refund("t1", "Wrong dish", "carla")).thenReturn(refund);

        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/t1/refund")).content("{\"reason\":\"Wrong dish\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fullNumber").value("KH-R26-000001"))
                .andExpect(jsonPath("$.kind").value("RECTIFYING"));
    }

    @Test
    void refusalsAreExplainedInTheCashiersLanguage() throws Exception {
        when(tickets.settle(any(), any(), any(), eq("carla"))).thenThrow(new LocalizedRejection("ticket.error.orderPaid",
                "Order #12 is already paid", 12));

        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/settle"))
                        .content("{\"orderIds\":[\"o1\"],\"paymentMethod\":\"CARD\"}").locale(Locale.forLanguageTag("es")))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("El pedido n.º 12 ya está pagado."));
    }

    @Test
    void anUnknownPaymentMethodIsRefusedBeforeAnythingIsCharged() throws Exception {
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/settle"))
                        .content("{\"orderIds\":[\"o1\"],\"paymentMethod\":\"GOLD\"}"))
                .andExpect(status().isBadRequest());
        verify(tickets, never()).settle(any(), any(), any(), any());
    }

    @Test
    void aCounterInvoiceForAForeignCustomerCarriesTheirDocumentType() throws Exception {
        when(tickets.settle(any(), any(), any(), eq("carla"))).thenReturn(SALE);

        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/settle")).content("""
                        {"orderIds":["o1"],"paymentMethod":"CARD","invoice":{"taxId":"X1234567","country":"US",
                         "name":"John Smith","address":"Main St 1","idType":"03"}}"""))
                .andExpect(status().isOk());
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/settle")).content("""
                        {"orderIds":["o1"],"paymentMethod":"CARD","invoice":{"taxId":"B12345674","country":"ES",
                         "name":"Acme SL","idType":"03"}}"""))
                .andExpect(status().isOk());

        var recipients = ArgumentCaptor.forClass(TicketRecipient.class);
        verify(tickets, org.mockito.Mockito.times(2)).settle(any(), any(), recipients.capture(), eq("carla"));
        assertThat(recipients.getAllValues().get(0).idType()).isEqualTo(RecipientIdType.PASSPORT);
        assertThat(recipients.getAllValues().get(1).idType()).as("a Spanish NIF has no document type").isNull();
    }

    @Test
    void anUnknownDocumentTypeIsRefusedBeforeAnythingIsCharged() throws Exception {
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/settle")).locale(Locale.forLanguageTag("es")).content("""
                        {"orderIds":["o1"],"paymentMethod":"CARD","invoice":{"taxId":"X1234567","country":"US",
                         "name":"John Smith","idType":"01"}}"""))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("El tipo de documento del cliente no es válido."));
        verify(tickets, never()).settle(any(), any(), any(), any());
    }

    @Test
    void aWrongEuVatNumberIsRefusedAtTheCounterNamingTheCountryInTheCashiersLanguage() throws Exception {
        String wrongFrench = """
                {"orderIds":["o1"],"paymentMethod":"CARD","invoice":{"taxId":"FR 123 456 789 01","country":"FR",
                 "name":"Café de Paris SARL"}}""";
        // The service checks the customer before it charges anything
        when(tickets.settle(any(), any(), any(), any()))
                .thenAnswer(call -> { ((TicketRecipient) call.getArgument(2)).validated(); return SALE; });
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/settle")).locale(Locale.forLanguageTag("es")).content(wrongFrench))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("El NIF-IVA no es válido para Francia. Revísalo con el cliente."));
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/settle")).locale(Locale.forLanguageTag("pt")).content(wrongFrench))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("O NIF-IVA não é válido para França. Confirme-o com o cliente."));

        when(tickets.correctRecipient(eq("f1"), any(), any(), any(), eq("carla")))
                .thenAnswer(call -> { ((TicketRecipient) call.getArgument(1)).validated(); return SALE; });
        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/f1/correct-recipient")).locale(Locale.ENGLISH)
                        .content("{\"taxId\":\"EL039868211\",\"country\":\"GR\",\"name\":\"Taverna Kriti\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("The EU VAT number is not valid for Greece. Check it with the customer."));
    }

    @Test
    void aFullInvoiceInPlaceOfATicketCarriesTheDocumentTypeOrTheEuDefault() throws Exception {
        when(tickets.replace(eq("t1"), any(), eq("carla"))).thenReturn(SALE);

        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/tickets/t1/invoice")).content("""
                        {"taxId":"FR04409414364","country":"FR","name":"Café de Paris SARL"}"""))
                .andExpect(status().isOk());
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/tickets/t1/invoice")).content("""
                        {"taxId":"A9876543","country":"CH","name":"Hans Muster","idType":"06"}"""))
                .andExpect(status().isOk());

        var recipients = ArgumentCaptor.forClass(TicketRecipient.class);
        verify(tickets, org.mockito.Mockito.times(2)).replace(eq("t1"), recipients.capture(), eq("carla"));
        assertThat(recipients.getAllValues().get(0).idType()).isEqualTo(RecipientIdType.VAT_NUMBER);
        assertThat(recipients.getAllValues().get(1).idType()).isEqualTo(RecipientIdType.OTHER_DOCUMENT);
    }

    @Test
    void foreignNotRegisteredDocumentTypeIsRejectedAndNotOfferedInTheForm() throws Exception {
        when(tickets.replace(eq("t1"), any(), eq("carla")))
                .thenAnswer(call -> { ((TicketRecipient) call.getArgument(1)).validated(); return SALE; });

        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/tickets/t1/invoice")).locale(Locale.ENGLISH)
                        .content("{\"taxId\":\"X1234567\",\"country\":\"US\",\"name\":\"John Smith\",\"idType\":\"07\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Not registered (07) is only valid for Spanish tax IDs. Choose another document type."));
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/tickets/t1/invoice")).locale(Locale.forLanguageTag("es"))
                        .content("{\"taxId\":\"X1234567\",\"country\":\"US\",\"name\":\"John Smith\",\"idType\":\"07\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("No censado (07) solo es válido para NIF españoles. Elige otro tipo de documento."));

        String html = mockMvc.perform(as("ROLE_CASHIER", get("/kebab/counter/tickets")).locale(Locale.ENGLISH))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("value=\"02\"", "value=\"03\"", "value=\"04\"", "value=\"05\"", "value=\"06\"");
        assertThat(html).doesNotContain("value=\"07\"");
    }

    @Test
    void thePrintedInvoiceNamesAForeignCustomersDocument() throws Exception {
        FiscalTicket invoice = new FiscalTicket("t2", TicketKind.FULL, "KH-F26", 1, "KH-F26-000001", false,
                SALE.issuedAt(), "carla", SALE.issuer(),
                new TicketRecipient("X1234567", "US", "John Smith", null, RecipientIdType.PASSPORT), SALE.lines(),
                SALE.discount(), SALE.total(), SALE.vat(), SALE.tip(), PaymentMethod.CARD, null, null, null,
                SALE.orderIds(), SALE.orderNumbers(), SALE.tableName(), null);
        FiscalTicket legacy = new FiscalTicket("t3", TicketKind.FULL, "KH-F26", 2, "KH-F26-000002", false,
                SALE.issuedAt(), "carla", SALE.issuer(), new TicketRecipient("A9876543", "CH", "Hans Muster", null),
                SALE.lines(), SALE.discount(), SALE.total(), SALE.vat(), SALE.tip(), PaymentMethod.CARD, null, null, null,
                SALE.orderIds(), SALE.orderNumbers(), SALE.tableName(), null);
        when(tickets.findById("t2")).thenReturn(Optional.of(invoice));
        when(tickets.findById("t3")).thenReturn(Optional.of(legacy));

        mockMvc.perform(as("ROLE_CASHIER", get("/kebab/counter/tickets/t2")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Pasaporte US X1234567")));
        mockMvc.perform(as("ROLE_CASHIER", get("/kebab/counter/tickets/t3")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("NIF CH A9876543")));
    }

    private static FiscalTicket full(String id, TicketKind kind, String number, TicketRecipient recipient,
            FiscalTicket.Correction corrects) {
        return new FiscalTicket(id, kind, number.substring(0, 6), 1, number, false, SALE.issuedAt(), "carla",
                SALE.issuer(), recipient, SALE.lines(), SALE.discount(), SALE.total(), SALE.vat(), SALE.tip(),
                PaymentMethod.CARD, null, null, corrects, SALE.orderIds(), SALE.orderNumbers(), SALE.tableName(), null);
    }

    @Test
    void cashiersCannotCorrectACustomer() throws Exception {
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/tickets/f1/correct-recipient"))
                        .content("{\"taxId\":\"B12345674\",\"country\":\"ES\",\"name\":\"Acme SL\"}")
                        .locale(Locale.forLanguageTag("es")))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Solo un encargado puede corregir una factura."));
        verify(tickets, never()).correctRecipient(any(), any(), any(), any(), any());
    }

    @Test
    void managersCorrectTheCustomerOfAFullInvoiceAndPrintTheCorrectiveInvoice() throws Exception {
        FiscalTicket wrong = full("f1", TicketKind.FULL, "KH-F26-000001",
                new TicketRecipient("12345678Z", "ES", "Wrong SL", null), null);
        FiscalTicket corrective = full("c1", TicketKind.CUSTOMER_CORRECTION, "KH-R26-000001",
                new TicketRecipient("B12345674", "ES", "Acme SL", "Calle Real 1"),
                new FiscalTicket.Correction("f1", "KH-F26-000001", SALE.issuedOn(), "NIF erróneo: faltaba una cifra"));
        when(tickets.correctRecipient(eq("f1"), any(), eq("WRONG_TAX_ID"), eq("faltaba una cifra"), eq("carla")))
                .thenReturn(corrective);
        when(tickets.findById("c1")).thenReturn(Optional.of(corrective));

        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/f1/correct-recipient")).content("""
                        {"taxId":"b12345674","country":"ES","name":"Acme SL","address":"Calle Real 1",
                         "reason":"WRONG_TAX_ID","note":"faltaba una cifra"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fullNumber").value("KH-R26-000001"))
                .andExpect(jsonPath("$.kind").value("CUSTOMER_CORRECTION"));
        var recipient = ArgumentCaptor.forClass(TicketRecipient.class);
        verify(tickets).correctRecipient(eq("f1"), recipient.capture(), eq("WRONG_TAX_ID"), eq("faltaba una cifra"),
                eq("carla"));
        assertThat(recipient.getValue().taxId()).isEqualTo("B12345674");

        mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets/c1")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(containsString("Factura rectificativa"), containsString("KH-R26-000001"),
                        containsString("Rectifica y sustituye a la factura KH-F26-000001 del 09/10/2026"),
                        containsString("Motivo: NIF erróneo — faltaba una cifra"),
                        containsString("Emitida por carla el 09/10/2026 13:45"),
                        not(containsString("corrección de los datos del cliente")), containsString("Acme SL"),
                        containsString("NIF B12345674"))));
        mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets/c1")).locale(Locale.ENGLISH))
                .andExpect(content().string(allOf(containsString("Reason: Wrong tax ID — faltaba una cifra"),
                        containsString("Issued by carla on 09/10/2026 13:45"))));
    }

    @Test
    void aCustomerCorrectionWithoutAReasonIsRefusedAndOtherNeedsANote() throws Exception {
        // The service checks the reason as the domain does
        when(tickets.correctRecipient(eq("f1"), any(), any(), any(), eq("carla"))).thenAnswer(call -> {
            es.brasatech.fastbite.domain.fiscal.CustomerCorrectionReason.of(call.getArgument(2), call.getArgument(3));
            return SALE;
        });

        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/f1/correct-recipient")).locale(Locale.forLanguageTag("es"))
                        .content("{\"taxId\":\"B12345674\",\"country\":\"ES\",\"name\":\"Acme SL\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Elige el motivo de la corrección."));
        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/f1/correct-recipient")).locale(Locale.ENGLISH)
                        .content("{\"taxId\":\"B12345674\",\"country\":\"ES\",\"name\":\"Acme SL\",\"reason\":\"OTHER\",\"note\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("With “Other”, add a note saying what was wrong."));
        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/f1/correct-recipient")).locale(Locale.forLanguageTag("pt"))
                        .content("{\"taxId\":\"B12345674\",\"country\":\"ES\",\"name\":\"Acme SL\",\"reason\":\"OTHER\",\"note\":\"%s\"}"
                                .formatted("x".repeat(171))))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("A nota admite até 170 caracteres."));
        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/f1/correct-recipient"))
                        .content("{\"taxId\":\"B12345674\",\"country\":\"ES\",\"name\":\"Acme SL\",\"reason\":\"OTHER\",\"note\":\"otra sede\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void theDayListOffersTheCorrectionOnFullInvoicesToManagersAndOpensItFromTheOwnerConsole() throws Exception {
        FiscalTicket wrong = full("f1", TicketKind.FULL, "KH-F26-000001",
                new TicketRecipient("FR04409414364", "FR", "Café de Paris SARL", "Rue X"), null);
        when(tickets.issuedOn(any())).thenReturn(List.of(SALE, wrong));

        String html = mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets").param("correct", "f1"))
                        .locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("data-action=\"correct\"", "data-ticket=\"f1\"", "data-tax-id=\"FR04409414364\"",
                "data-country=\"FR\"", "data-id-type=\"02\"", "Corregir cliente", "data-correct-ticket=\"f1\"",
                "id=\"cor-idType\"");
        assertThat(html.split("data-action=\"correct\"", -1)).as("only the full invoice").hasSize(2);

        mockMvc.perform(as("ROLE_CASHIER", get("/kebab/counter/tickets").param("correct", "f1")))
                .andExpect(content().string(allOf(not(containsString("data-action=\"correct\"")),
                        not(containsString("data-correct-ticket")))));
    }

    @Test
    void aCorrectedInvoiceIsNoLongerCorrectedOrRefundedButItsCorrectionIs() throws Exception {
        FiscalTicket wrong = full("f1", TicketKind.FULL, "KH-F26-000001",
                new TicketRecipient("12345678Z", "ES", "Wrong SL", null), null);
        FiscalTicket corrective = full("c1", TicketKind.CUSTOMER_CORRECTION, "KH-R26-000001",
                new TicketRecipient("B12345674", "ES", "Acme SL", null),
                new FiscalTicket.Correction("f1", "KH-F26-000001", SALE.issuedOn(), null));
        when(tickets.issuedOn(any())).thenReturn(List.of(wrong, corrective));

        String html = mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Sustituida por KH-R26-000001").doesNotContain("Corregido por KH-R26-000001");
        assertThat(html.split("data-action=\"correct\"", -1)).hasSize(2);
        assertThat(html).contains("data-tax-id=\"B12345674\"").doesNotContain("data-tax-id=\"12345678Z\"");
        assertThat(html.split("data-action=\"refund\"", -1)).as("refund only the correction").hasSize(2);
    }

    @Test
    void theDayListLabelsTheReplacedInvoiceAndItsCorrectionWithTheReasonAndLeavesTheCorrectionOutOfTheTotals()
            throws Exception {
        FiscalTicket wrong = full("f1", TicketKind.FULL, "KH-F26-000001",
                new TicketRecipient("12345678Z", "ES", "Wrong SL", null), null);
        FiscalTicket corrective = full("c1", TicketKind.CUSTOMER_CORRECTION, "KH-R26-000001",
                new TicketRecipient("B12345674", "ES", "Acme SL", null),
                new FiscalTicket.Correction("f1", "KH-F26-000001", SALE.issuedOn(), "Otro: sede equivocada"));
        when(tickets.issuedOn(any())).thenReturn(List.of(wrong, corrective));
        org.mockito.Mockito.doAnswer(call -> es.brasatech.fastbite.domain.fiscal.DayReport.of(
                call.getArgument(0), List.of(wrong, corrective), List.of())).when(tickets).dayReport(any());

        String html = mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets")).locale(Locale.forLanguageTag("es")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("Sustituida por KH-R26-000001", "Sustituye KH-F26-000001 · 0 € neto",
                "Motivo: Otro — sede equivocada · ", "Emitida por carla el 09/10/2026 13:45", "tickets-substituted-row");
        assertThat(html.split("Motivo: Otro — sede equivocada", -1)).as("on both invoices").hasSize(3);
        assertThat(html).as("the correction form offers the reasons")
                .contains("id=\"correctReason\"", "value=\"WRONG_TAX_ID\"", ">NIF erróneo<", ">Cliente equivocado<",
                        ">Nombre o dirección erróneos<", "value=\"OTHER\"", ">Otro<", "id=\"correctNote\"", "maxlength=\"170\"");
        assertThat(html).as("net sales count the sale once: the correction takes no money")
                .contains("<span>Ventas netas</span>")
                .containsPattern("Ventas netas</span>\\s*<strong>14,00 €</strong>");

        String english = mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets")).locale(Locale.ENGLISH))
                .andReturn().getResponse().getContentAsString();
        assertThat(english).contains("Replaced by KH-R26-000001", "Replaces KH-F26-000001 · 0 € net",
                "Reason: Other — sede equivocada", "Issued by carla on 09/10/2026 13:45");
        String portuguese = mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets")).locale(Locale.forLanguageTag("pt")))
                .andReturn().getResponse().getContentAsString();
        assertThat(portuguese).contains("Substituída por KH-R26-000001", "Substitui KH-F26-000001 · 0 € líquido",
                "Motivo: Outro — sede equivocada", "Emitida por carla em 09/10/2026 13:45");
    }

    @Test
    void cashiersCannotCancel() throws Exception {
        mockMvc.perform(as("ROLE_CASHIER", post("/counter/api/tickets/t1/cancel")).content("{\"reason\":\"Wrong table\"}")
                        .locale(Locale.forLanguageTag("es")))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Solo un encargado puede anular tickets."));
        verify(tickets, never()).cancel(any(), any(), any());
    }

    @Test
    void managersCancelATicketIssuedByMistake() throws Exception {
        when(tickets.cancel("t1", "Wrong table", "carla")).thenReturn(new es.brasatech.fastbite.application.fiscal.FiscalTicketService.CancellationResult(
                new es.brasatech.fastbite.domain.fiscal.TicketCancellation("t1", SALE.issuedAt().plusMinutes(2), "carla", "Wrong table"), false));

        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/t1/cancel")).content("{\"reason\":\"Wrong table\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticketId").value("t1"))
                .andExpect(jsonPath("$.fullNumber").value("KH-T26-000007"));
    }

    @Test
    void cancellingTicketWithMissingOrdersReturnsNotice() throws Exception {
        when(tickets.cancel("t1", "Wrong table", "carla")).thenReturn(new es.brasatech.fastbite.application.fiscal.FiscalTicketService.CancellationResult(
                new es.brasatech.fastbite.domain.fiscal.TicketCancellation("t1", SALE.issuedAt().plusMinutes(2), "carla", "Wrong table"), true));
        when(tickets.findById("t1")).thenReturn(Optional.of(SALE));

        mockMvc.perform(as("ROLE_MANAGER", post("/counter/api/tickets/t1/cancel")).content("{\"reason\":\"Wrong table\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticketId").value("t1"))
                .andExpect(jsonPath("$.ordersMissing").value(true))
                .andExpect(jsonPath("$.notice").value("Ticket KH-T26-000007 cancelled. Its orders no longer exist, so there is nothing to charge again."));
    }

    @Test
    void aCancelledTicketIsMarkedLeftOutOfTheTotalsAndPrintedAsCancelled() throws Exception {
        mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets")).locale(Locale.ENGLISH))
                .andExpect(content().string(containsString("data-action=\"cancel\"")));

        when(tickets.cancellation("t1")).thenReturn(Optional.of(new es.brasatech.fastbite.domain.fiscal.TicketCancellation(
                "t1", OffsetDateTime.parse("2026-10-09T13:47:00+02:00"), "carla", "Wrong table")));

        mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets")).locale(Locale.ENGLISH))
                .andExpect(content().string(allOf(containsString("Cancelled"), containsString("Wrong table"),
                        not(containsString("data-action=\"cancel\"")), not(containsString("data-action=\"refund\"")))));
        mockMvc.perform(as("ROLE_MANAGER", get("/kebab/counter/tickets/t1")).locale(Locale.forLanguageTag("es")))
                .andExpect(content().string(containsString("ANULADO el 09/10/2026 13:47: Wrong table")));
    }
}
