package es.brasatech.fastbite.jpa.billing;

import es.brasatech.fastbite.application.billing.BrasatechInvoiceService;
import es.brasatech.fastbite.application.billing.BrasatechInvoiceSettings;
import es.brasatech.fastbite.application.billing.BrasatechInvoiceStore;
import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.verifactu.VerifactuSubmitter;
import es.brasatech.fastbite.application.verifactu.VerifactuSystem;
import es.brasatech.fastbite.domain.billing.BrasatechInvoice;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.domain.verifactu.Verifactu;
import es.brasatech.fastbite.domain.verifactu.VerifactuRecord;
import es.brasatech.fastbite.domain.verifactu.VerifactuStatus;
import es.brasatech.fastbite.jpa.tenant.AccountMailOutboxJdbcAdapter;
import es.brasatech.fastbite.jpa.tenant.TenantMigrationService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Brasatech's own invoices (J52) end to end on the platform schema: the service, the real JDBC
 * store and Brasatech's VERI*FACTU chain, with Stripe events as the webhook hands them over.
 */
class BrasatechInvoiceJdbcTest {

    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");
    private static final FiscalProfile COMPLETE = new FiscalProfile("Casa Pepe SL", "Casa Pepe", "12345678Z",
            "Calle Mayor 1", "28013", "Madrid", "Madrid", null, null, "CP", null);

    private JdbcTemplate jdbc;
    private BrasatechInvoiceJdbcAdapter store;
    private BrasatechInvoiceService service;
    private final Map<String, FiscalProfile> profiles = new ConcurrentHashMap<>();
    private final List<VerifactuSubmitter.Installation> installations = new ArrayList<>();
    private final List<Boolean> sentToProduction = new ArrayList<>();
    private JdbcDataSource ds;
    private FiscalProfileService fiscal;
    private TenantLocationService locations;
    private VerifactuSubmitter submitter;
    private VerifactuSystem system;

    @BeforeEach
    void setUp() {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:brasatech_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
        ds.setUser("sa");
        ds.setPassword("");
        new TenantMigrationService(ds).migrateAll(false);
        jdbc = new JdbcTemplate(ds);
        store = new BrasatechInvoiceJdbcAdapter(ds);
        jdbc.update("INSERT INTO public.users (id, username, password, active, tenant_id, email, email_verified_at, account_language) "
                + "VALUES ('u1', 'pepe', 'hash', TRUE, 'casapepe', 'pepe@example.test', ?, 'es')", NOW.toEpochMilli());

        fiscal = mock(FiscalProfileService.class);
        when(fiscal.get()).thenAnswer(call -> profiles.getOrDefault(TenantContext.getCurrentTenant(), FiscalProfile.EMPTY));
        profiles.put("casapepe", COMPLETE);
        locations = mock(TenantLocationService.class);
        when(locations.getLocation(anyString())).thenAnswer(call -> Optional.of(
                new TenantLocation("l-" + call.getArgument(0), "pepe", call.getArgument(0), "RESTAURANT", null, null)));
        submitter = mock(VerifactuSubmitter.class);
        when(submitter.configured()).thenReturn(true);
        when(submitter.name()).thenReturn("AEAT (test)");
        when(submitter.submit(any(), any(), any(), anyBoolean())).thenAnswer(call -> {
            synchronized (installations) {
                installations.add(call.getArgument(1));
                sentToProduction.add(call.getArgument(3));
            }
            List<VerifactuSubmitter.Submission> batch = call.getArgument(2);
            return batch.stream().map(s -> new VerifactuSubmitter.Result(s.record().id(), VerifactuStatus.ACCEPTED,
                    null, "CSV-TEST")).toList();
        });
        system = new VerifactuSystem("BRASATECH DIGITAL SOLUTIONS S.L.", "B09767898", "FastBite", "FB",
                "1.0", "Servicios de restauración");
        service = service(store, false, false);
    }

    private BrasatechInvoiceService service(BrasatechInvoiceStore with, boolean productionEnabled, boolean liveKey) {
        return new BrasatechInvoiceService(with, fiscal, locations, new PlatformEnvironment("production"), submitter,
                system, Clock.fixed(NOW, ZoneOffset.UTC), new BrasatechInvoiceSettings("B09767898",
                "BRASATECH DIGITAL SOLUTIONS S.L.", "Calle Ganaderos 24, 03130 Santa Pola", "FB", "FBR",
                "Suscripción FastBite - plan Restaurante", "Suscripción al software de restauración FastBite",
                new BigDecimal("21"), 40000, ZoneId.of("Europe/Madrid"), productionEnabled, "FBT", "FBRT", liveKey));
    }

    private static SubscriptionInvoicePaidEvent paid(String invoiceId, String tenant, long total) {
        return new SubscriptionInvoicePaidEvent("evt_" + invoiceId, invoiceId, "sub_" + tenant, "cus_1", tenant, "pepe",
                total, total, 0, "eur", NOW, null, null, "pepe@example.test", "Pepe", null, total,
                "1 x Restaurant", Instant.parse("2026-11-29T00:00:00Z"), Instant.parse("2026-12-29T00:00:00Z"));
    }

    private int invoices() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM public.brasatech_invoices", Integer.class);
    }

    @Test
    void aPaidInvoiceIssuesOneFullInvoiceAndASecondCallIsANoOp() {
        service.onInvoicePaid(paid("in_1", "casapepe", 4900));
        service.onInvoicePaid(paid("in_1", "casapepe", 4900));

        assertThat(invoices()).isEqualTo(1);
        BrasatechInvoice invoice = store.findBySource("in_1").orElseThrow();
        assertThat(invoice.fullNumber()).isEqualTo("FBT-2026-000001");
        assertThat(invoice.invoiceType()).isEqualTo("F1");
        assertThat(invoice.recipient().nif()).isEqualTo("12345678Z");
        assertThat(invoice.recipient().address()).isEqualTo("Calle Mayor 1, 28013 Madrid");
        assertThat(invoice.issuer().nif()).isEqualTo("B09767898");
        assertThat(invoice.totalCents()).isEqualTo(4900);
        assertThat(invoice.baseCents()).isEqualTo(4050);
        assertThat(invoice.vatCents()).isEqualTo(850);
        assertThat(invoice.vatAssumed()).isTrue();
        assertThat(invoice.periodStart()).hasToString("2026-11-29");
        assertThat(invoice.issuedAt().getOffset()).isEqualTo(ZoneOffset.ofHours(1));

        VerifactuRecord record = store.records().findByTicketId(invoice.id()).orElseThrow();
        assertThat(record.invoiceType()).isEqualTo("F1");
        assertThat(record.amountTotal()).isEqualByComparingTo("49.00");
        assertThat(record.taxTotal()).isEqualByComparingTo("8.50");
        assertThat(record.firstOfChain()).isTrue();
        assertThat(record.qrUrl()).startsWith(Verifactu.QR_TEST).contains("numserie=FBT-2026-000001");
        assertThat(Verifactu.chained(record, null)).isTrue();
        // The owner's email with the PDF is queued once
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM public.account_email_outbox WHERE purpose = 'BRASATECH_INVOICE' "
                + "AND subject_id = ?", Integer.class, invoice.id())).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theInvoiceNamesThePlanVersionChargedAndItsVatTreatment() {
        var plans = mock(es.brasatech.fastbite.application.tenant.SubscriptionPlanService.class);
        var plus = new es.brasatech.fastbite.domain.tenant.PlanDefinition("PLUS", "Plus", "Plus", "Plus", "BASE",
                "LOCATION", true, false, 20, 30, java.util.Set.of(), NOW, "admin");
        var restaurant = new es.brasatech.fastbite.domain.tenant.PlanDefinition("RESTAURANT", "Restaurante", "Restaurant",
                "Restaurante", "BASE", "LOCATION", true, false, 10, 30, java.util.Set.of(), NOW, "V57");
        when(plans.priceByStripeId("price_plus_v1")).thenReturn(Optional.of(new es.brasatech.fastbite.domain.tenant.PlanPrice(
                "p1", "PLUS", 1, "eur", 4900, "month", "inclusive", "prod", "price_plus_v1", null, null, "fastbite_plus_v1", true, NOW, "admin")));
        when(plans.priceByStripeId("price_restaurant_v1")).thenReturn(Optional.of(new es.brasatech.fastbite.domain.tenant.PlanPrice(
                "r1", "RESTAURANT", 1, "eur", 4900, "month", "exclusive", "prod", "price_restaurant_v1", null, null, "fastbite_restaurant_v1", true, NOW, "V57")));
        when(plans.plan("PLUS")).thenReturn(Optional.of(plus));
        when(plans.plan("RESTAURANT")).thenReturn(Optional.of(restaurant));
        org.springframework.beans.factory.ObjectProvider<es.brasatech.fastbite.application.tenant.SubscriptionPlanService> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(plans);
        service.setPlans(provider);
        var base = paid("in_plus", "casapepe", 4900);
        service.onInvoicePaid(new SubscriptionInvoicePaidEvent(base.stripeEventId(), base.invoiceId(), base.subscriptionId(),
                base.customerId(), base.tenantId(), base.ownerUsername(), 4900, 4900, 0, "eur", NOW, null, null,
                base.customerEmail(), base.customerName(), null, 4900, base.description(), base.periodStart(), base.periodEnd(),
                "price_plus_v1"));
        BrasatechInvoice plusInvoice = store.findBySource("in_plus").orElseThrow();
        assertThat(plusInvoice.description()).isEqualTo("Suscripción FastBite - plan Plus");
        // A VAT-included version: the amount is read as VAT included by its own terms, not assumed
        assertThat(plusInvoice.baseCents()).isEqualTo(4050);
        assertThat(plusInvoice.vatCents()).isEqualTo(850);
        assertThat(plusInvoice.vatAssumed()).isFalse();

        var restaurantPaid = paid("in_rest", "casapepe", 4900);
        service.onInvoicePaid(new SubscriptionInvoicePaidEvent(restaurantPaid.stripeEventId(), restaurantPaid.invoiceId(),
                restaurantPaid.subscriptionId(), restaurantPaid.customerId(), restaurantPaid.tenantId(), restaurantPaid.ownerUsername(),
                5929, 4900, 1029, "eur", NOW, null, null, restaurantPaid.customerEmail(), restaurantPaid.customerName(), null, 5929,
                restaurantPaid.description(), restaurantPaid.periodStart(), restaurantPaid.periodEnd(), "price_restaurant_v1"));
        BrasatechInvoice restaurantInvoice = store.findBySource("in_rest").orElseThrow();
        // Restaurant is named as before, and Stripe's tax split still wins (J52)
        assertThat(restaurantInvoice.description()).isEqualTo("Suscripción FastBite - plan Restaurante");
        assertThat(restaurantInvoice.baseCents()).isEqualTo(4900);
        assertThat(restaurantInvoice.vatCents()).isEqualTo(1029);
        assertThat(restaurantInvoice.vatAssumed()).isFalse();
    }

    @Test
    void incompleteFiscalDetailsGiveASimplifiedInvoiceAndAboveFourHundredEurosItWaitsForAnAdmin() {
        service.onInvoicePaid(paid("in_f2", "nodata", 4900));
        BrasatechInvoice simplified = store.findBySource("in_f2").orElseThrow();
        assertThat(simplified.invoiceType()).isEqualTo("F2");
        assertThat(simplified.recipient()).isNull();
        assertThat(simplified.simplifiedReason()).contains("taxId").contains("legalName");
        assertThat(store.records().findByTicketId(simplified.id()).orElseThrow().invoiceType()).isEqualTo("F2");

        // 490 € a year: no simplified invoice; kept for an admin
        service.onInvoicePaid(paid("in_big", "nodata", 49000));
        assertThat(store.findBySource("in_big")).isEmpty();
        BrasatechInvoiceStore.Unmatched kept = store.findUnmatched("in_big").orElseThrow();
        assertThat(kept.reason()).isEqualTo(BrasatechInvoiceService.REASON_FISCAL_DATA);
        assertThat(kept.event().totalCents()).isEqualTo(49000);

        // Still incomplete: the admin cannot issue it yet
        assertThatThrownBy(() -> service.assign("in_big", "nodata", "admin")).isInstanceOf(IllegalStateException.class);
        assertThat(store.findUnmatched("in_big").orElseThrow().assigned()).isFalse();
        profiles.put("nodata", COMPLETE);
        BrasatechInvoice issued = service.assign("in_big", "nodata", "admin");
        assertThat(issued.invoiceType()).isEqualTo("F1");
        assertThat(issued.fullNumber()).isEqualTo("FBT-2026-000002");
        assertThat(store.findUnmatched("in_big").orElseThrow().assignedBy()).isEqualTo("admin");
        assertThatThrownBy(() -> service.assign("in_big", "nodata", "admin")).isInstanceOf(IllegalStateException.class);
        assertThat(invoices()).isEqualTo(2);
    }

    @Test
    void anUnmatchedInvoiceKeptByTheWebhookIsIssuedToTheLocationAnAdminAssigns() {
        BrasatechInvoiceJdbcAdapter.insertUnmatched(jdbc, paid("in_orphan", "", 4900), "NO_LOCATION", NOW);
        assertThat(service.unmatched()).singleElement().satisfies(u -> assertThat(u.reason()).isEqualTo("NO_LOCATION"));

        BrasatechInvoice issued = service.assign("in_orphan", "casapepe", "brasatech");

        assertThat(issued.tenantId()).isEqualTo("casapepe");
        assertThat(issued.sourceId()).isEqualTo("in_orphan");
        assertThat(store.findUnmatched("in_orphan").orElseThrow().invoiceId()).isEqualTo(issued.id());
        assertThatThrownBy(() -> service.assign("in_missing", "casapepe", "brasatech"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void numbersStayGapFreeAndTheChainUnbrokenWhenDeliveriesRaceOnThreeInstances() throws Exception {
        int unique = 8;
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> runs = new ArrayList<>();
        for (int copy = 0; copy < 3; copy++) {
            for (int i = 0; i < unique; i++) {
                String id = "in_race_" + i;
                runs.add(pool.submit(() -> {
                    start.await();
                    service.onInvoicePaid(paid(id, "casapepe", 4900));
                    return null;
                }));
            }
        }
        start.countDown();
        for (Future<?> run : runs) {
            run.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(invoices()).isEqualTo(unique);
        assertThat(jdbc.queryForList("SELECT seq_number FROM public.brasatech_invoices WHERE series = 'FBT-2026' "
                + "ORDER BY seq_number", Integer.class)).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(jdbc.queryForObject("SELECT last_number FROM public.brasatech_invoice_series WHERE series = 'FBT-2026'",
                Integer.class)).isEqualTo(unique);
        List<VerifactuRecord> chain = store.records().findAll(VerifactuRecord.TRAINING_CHAIN);
        assertThat(chain).hasSize(unique);
        for (int i = 0; i < chain.size(); i++) {
            assertThat(chain.get(i).sequence()).isEqualTo(i + 1);
            assertThat(Verifactu.chained(chain.get(i), i == 0 ? null : chain.get(i - 1))).as("record %d", i + 1).isTrue();
        }
    }

    @Test
    void aFailedIssueGivesItsNumberBack() {
        service.onInvoicePaid(paid("in_a", "casapepe", 4900));
        // The issue fails inside its transaction, after its number and record were taken
        java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        BrasatechInvoiceJdbcAdapter failing = new BrasatechInvoiceJdbcAdapter(ds) {
            @Override
            public void enqueueMail(BrasatechInvoice invoice, Instant now) {
                if (fail.get()) {
                    throw new IllegalStateException("mail outbox down");
                }
                super.enqueueMail(invoice, now);
            }
        };
        BrasatechInvoiceService flaky = service(failing, false, false);
        assertThatThrownBy(() -> flaky.onInvoicePaid(paid("in_b", "casapepe", 4900))).isInstanceOf(IllegalStateException.class);
        assertThat(store.findBySource("in_b")).isEmpty();
        assertThat(store.records().findAll(VerifactuRecord.TRAINING_CHAIN)).hasSize(1);

        fail.set(false);
        flaky.onInvoicePaid(paid("in_b", "casapepe", 4900));
        assertThat(store.findBySource("in_b").orElseThrow().fullNumber()).isEqualTo("FBT-2026-000002");
    }

    @Test
    void aFiscalProfileThatCannotBeReadFailsTheCallBeforeAnyNumberIsTaken() {
        org.mockito.Mockito.doThrow(new IllegalStateException("connection pool timeout")).when(fiscal).get();
        assertThatThrownBy(() -> service.onInvoicePaid(paid("in_pool", "casapepe", 4900)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(invoices()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM public.brasatech_invoice_series", Integer.class)).isZero();
        assertThat(store.findUnmatched("in_pool")).isEmpty();
    }

    @Test
    void aDuplicateNumberIsAFaultNotASecondDelivery() {
        service.onInvoicePaid(paid("in_n1", "casapepe", 4900));
        BrasatechInvoice first = store.findBySource("in_n1").orElseThrow();
        BrasatechInvoice clash = new BrasatechInvoice(UUID.randomUUID().toString(), "in_other", "in_other", "F1",
                first.series(), first.number(), first.fullNumber(), first.issuedAt(), "casapepe", "pepe", first.issuer(),
                first.recipient(), null, "x", null, null, 4050, 850, 4900, first.vatRate(), true, "EUR", null, true);
        assertThatThrownBy(() -> store.transactions().executeWithoutResult(status -> store.insert(clash, NOW)))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class)
                .isNotInstanceOf(BrasatechInvoiceStore.AlreadyIssuedException.class);
        BrasatechInvoice again = new BrasatechInvoice(UUID.randomUUID().toString(), "in_n1", "in_n1", "F1", "FBT-2026",
                99, "FBT-2026-000099", first.issuedAt(), "casapepe", "pepe", first.issuer(), first.recipient(), null, "x",
                null, null, 4050, 850, 4900, first.vatRate(), true, "EUR", null, true);
        assertThatThrownBy(() -> store.transactions().executeWithoutResult(status -> store.insert(again, NOW)))
                .isInstanceOf(BrasatechInvoiceStore.AlreadyIssuedException.class);
    }

    @Test
    void productionSendingUsesTheRealSeriesAndACorrectiveStaysInItsOriginalsFamily() {
        service.onInvoicePaid(paid("in_t", "casapepe", 4900));
        BrasatechInvoiceService production = service(store, true, false);
        production.onInvoicePaid(paid("in_p1", "casapepe", 4900));
        BrasatechInvoice real = store.findBySource("in_p1").orElseThrow();
        assertThat(real.fullNumber()).isEqualTo("FB-2026-000001");
        assertThat(real.testEnvironment()).isFalse();
        assertThat(store.records().findByTicketId(real.id()).orElseThrow().chain()).isEqualTo(VerifactuRecord.REAL_CHAIN);
        // The test-environment invoice is corrected in the test family even after production was enabled
        BrasatechInvoice testCorrective = production.correctRefund("in_t", "ch_t", 4900).orElseThrow();
        assertThat(testCorrective.fullNumber()).isEqualTo("FBRT-2026-000001");
        assertThat(testCorrective.testEnvironment()).isTrue();
        BrasatechInvoice realCorrective = production.correctRefund("in_p1", "ch_p1", 4900).orElseThrow();
        assertThat(realCorrective.fullNumber()).isEqualTo("FBR-2026-000001");
        assertThat(store.records().findByTicketId(realCorrective.id()).orElseThrow().chain()).isEqualTo(VerifactuRecord.REAL_CHAIN);
    }

    @Test
    void aLiveStripeKeyWhileTheAeatTestEnvironmentIsInUseHoldsEveryInvoiceForAnAdmin() {
        BrasatechInvoiceService held = service(store, false, true);
        assertThat(held.holdReason()).isEqualTo(BrasatechInvoiceService.HOLD_LIVE_KEY);
        held.onInvoicePaid(paid("in_live", "casapepe", 4900));
        assertThat(invoices()).isZero();
        assertThat(store.findUnmatched("in_live").orElseThrow().reason()).isEqualTo(BrasatechInvoiceService.HOLD_LIVE_KEY);
        assertThatThrownBy(() -> held.assign("in_live", "casapepe", "admin")).isInstanceOf(IllegalStateException.class);
        // With production sending on, the live key is fine and the admin issues it
        assertThat(service(store, true, true).holdReason()).isNull();
        assertThat(service(store, true, true).assign("in_live", "casapepe", "admin").fullNumber()).isEqualTo("FB-2026-000001");
    }

    @Test
    void anIssuerNifOtherThanTheProducersStopsTheStart() {
        VerifactuSystem other = new VerifactuSystem("Otra SL", "B12345674", "FastBite", "FB", "1.0", "x");
        assertThatThrownBy(() -> new BrasatechInvoiceService(store, fiscal, locations, new PlatformEnvironment("production"),
                submitter, other, Clock.systemUTC(), new BrasatechInvoiceSettings("B09767898", "BRASATECH", "Santa Pola",
                "FB", "FBR", "x", "y", new BigDecimal("21"), 40000, ZoneId.of("Europe/Madrid"), false)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("VERIFACTU_PRODUCER_NIF");
        // Without an address Brasatech's invoices are held, never issued incomplete
        assertThat(new BrasatechInvoiceService(store, fiscal, locations, new PlatformEnvironment("production"), submitter,
                system, Clock.systemUTC(), new BrasatechInvoiceSettings("B09767898", "BRASATECH", " ", "FB", "FBR", "x",
                "y", new BigDecimal("21"), 40000, ZoneId.of("Europe/Madrid"), false)).holdReason())
                .isEqualTo(BrasatechInvoiceService.HOLD_ISSUER);
    }

    @Test
    void aRefundOfAnInvoiceWaitingForAnAdminIsCorrectedWhenItIsAssigned() {
        service.onInvoicePaid(paid("in_wait", "nodata", 49000));
        assertThat(store.findUnmatched("in_wait")).isPresent();
        // A partial card refund and then a credit note, both before the admin assigns the invoice
        assertThat(service.correctRefund("in_wait", "ch_w", 9000)).isEmpty();
        assertThat(service.correctRefund("in_wait", "ch_w", 9000)).isEmpty();
        assertThat(service.correctCreditNote("in_wait", "cn_w", 10000, 0)).isEmpty();
        assertThat(store.pendingCorrections("in_wait")).hasSize(2);
        assertThat(invoices()).isZero();

        profiles.put("nodata", COMPLETE);
        BrasatechInvoice issued = service.assign("in_wait", "nodata", "admin");

        List<BrasatechInvoice> corrections = store.correctionsOf(issued.id());
        assertThat(corrections).extracting(BrasatechInvoice::totalCents).containsExactly(-9000L, -10000L);
        assertThat(corrections).extracting(BrasatechInvoice::fullNumber)
                .containsExactly("FBRT-2026-000001", "FBRT-2026-000002");
        assertThat(store.pendingCorrections("in_wait")).isEmpty();
        // Redeliveries after the assignment change nothing
        assertThat(service.correctRefund("in_wait", "ch_w", 9000)).isEmpty();
        assertThat(service.correctCreditNote("in_wait", "cn_w", 10000, 0)).isEmpty();
        assertThat(store.correctionsOf(issued.id())).hasSize(2);
    }

    @Test
    void aRefundDuringTheAssignmentWaitsForItAndIsRetriedInsteadOfKeptForever() throws Exception {
        service.onInvoicePaid(paid("in_race", "nodata", 49000));
        profiles.put("nodata", COMPLETE);
        CountDownLatch assignReadPending = new CountDownLatch(1);
        CountDownLatch letAssignCommit = new CountDownLatch(1);
        // The assignment pauses right after reading the kept refunds, before it commits
        BrasatechInvoiceJdbcAdapter pausing = new BrasatechInvoiceJdbcAdapter(ds) {
            @Override
            public List<BrasatechInvoiceStore.PendingCorrection> pendingCorrections(String stripeInvoiceId) {
                List<BrasatechInvoiceStore.PendingCorrection> read = super.pendingCorrections(stripeInvoiceId);
                assignReadPending.countDown();
                try {
                    letAssignCommit.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return read;
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<BrasatechInvoice> assigned = pool.submit(() -> service(pausing, false, false).assign("in_race", "nodata", "admin"));
        assertThat(assignReadPending.await(10, TimeUnit.SECONDS)).isTrue();
        Future<Optional<BrasatechInvoice>> refund = pool.submit(() -> service.correctRefund("in_race", "ch_race", 49000));
        Thread.sleep(500);
        assertThat(refund.isDone()).as("the refund waits for the assignment's row lock").isFalse();
        letAssignCommit.countDown();
        BrasatechInvoice issued = assigned.get(20, TimeUnit.SECONDS);
        assertThatThrownBy(() -> refund.get(20, TimeUnit.SECONDS))
                .hasCauseInstanceOf(BrasatechInvoiceService.NotInvoicedYetException.class);
        pool.shutdown();
        assertThat(store.pendingCorrections("in_race")).isEmpty();
        // Stripe's retry finds the issued invoice and corrects it
        assertThat(service.correctRefund("in_race", "ch_race", 49000)).get()
                .satisfies(c -> assertThat(c.corrects().fullNumber()).isEqualTo(issued.fullNumber()));
    }

    @Test
    void aRefundOfAStripeInvoiceBrasatechHasNotSeenYetFailsSoStripeRetries() {
        assertThatThrownBy(() -> service.correctRefund("in_not_yet", "ch_x", 4900))
                .isInstanceOf(BrasatechInvoiceService.NotInvoicedYetException.class);
        assertThatThrownBy(() -> service.correctCreditNote("in_not_yet", "cn_x", 4900, 4900))
                .isInstanceOf(BrasatechInvoiceService.NotInvoicedYetException.class);
        assertThat(store.pendingCorrections("in_not_yet")).isEmpty();
        // Once invoice.paid is handled, the retried event corrects it
        service.onInvoicePaid(paid("in_not_yet", "casapepe", 4900));
        assertThat(service.correctRefund("in_not_yet", "ch_x", 4900)).get()
                .satisfies(c -> assertThat(c.totalCents()).isEqualTo(-4900));
    }

    @Test
    void aRefundWithItsCreditNoteGivesOneCorrectiveInvoiceWhicheverEventComesFirst() {
        service.onInvoicePaid(paid("in_r1", "casapepe", 4900));
        BrasatechInvoice original = store.findBySource("in_r1").orElseThrow();

        // charge.refunded first, then credit_note.created for the same refund, then redeliveries
        BrasatechInvoice corrective = service.correctRefund("in_r1", "ch_1", 4900).orElseThrow();
        assertThat(service.correctCreditNote("in_r1", "cn_1", 4900, 4900)).isEmpty();
        assertThat(service.correctCreditNote("in_r1", "cn_1", 4900, 4900)).isEmpty();
        assertThat(service.correctRefund("in_r1", "ch_1", 4900)).isEmpty();

        assertThat(corrective.invoiceType()).isEqualTo("R1");
        assertThat(corrective.fullNumber()).isEqualTo("FBRT-2026-000001");
        assertThat(corrective.totalCents()).isEqualTo(-4900);
        assertThat(corrective.baseCents()).isEqualTo(-4050);
        assertThat(corrective.vatCents()).isEqualTo(-850);
        assertThat(corrective.corrects().fullNumber()).isEqualTo(original.fullNumber());
        assertThat(corrective.recipient()).isEqualTo(original.recipient());
        VerifactuRecord record = store.records().findByTicketId(corrective.id()).orElseThrow();
        assertThat(record.invoiceType()).isEqualTo("R1");
        assertThat(record.corrected().invoiceNumber()).isEqualTo("FBT-2026-000001");
        assertThat(record.amountTotal()).isEqualByComparingTo("-49.00");

        // credit note first, then the refund it made
        service.onInvoicePaid(paid("in_r2", "nodata", 4900));
        assertThat(service.correctCreditNote("in_r2", "cn_2", 4900, 4900)).get()
                .satisfies(r -> assertThat(r.invoiceType()).isEqualTo("R5"));
        assertThat(service.correctRefund("in_r2", "ch_2", 4900)).isEmpty();
        assertThat(store.correctionsOf(store.findBySource("in_r2").orElseThrow().id())).hasSize(1);
    }

    @Test
    void partialRefundsAddUpExactlyToTheInvoice() {
        service.onInvoicePaid(paid("in_p", "casapepe", 4900));
        BrasatechInvoice first = service.correctRefund("in_p", "ch_p", 1000).orElseThrow();
        BrasatechInvoice rest = service.correctRefund("in_p", "ch_p", 4900).orElseThrow();
        assertThat(first.totalCents()).isEqualTo(-1000);
        assertThat(rest.totalCents()).isEqualTo(-3900);
        assertThat(first.baseCents() + rest.baseCents()).isEqualTo(-4050);
        assertThat(first.vatCents() + rest.vatCents()).isEqualTo(-850);
        assertThat(rest.fullNumber()).isEqualTo("FBRT-2026-000002");
        // Nothing more can be corrected
        assertThat(service.correctCreditNote("in_p", "cn_extra", 500, 0)).isEmpty();
    }

    @Test
    void brasatechsChainIsItsOwnInstallationAndIsSentToTheAeatTestEnvironment() {
        service.onInvoicePaid(paid("in_s1", "casapepe", 4900));
        service.correctRefund("in_s1", "ch_s1", 4900);

        assertThat(service.submitPending()).isEqualTo(2);

        assertThat(installations).isNotEmpty().allSatisfy(i -> assertThat(i.number()).startsWith("brasatech-T-"));
        assertThat(sentToProduction).containsOnly(false);
        assertThat(store.records().countByStatus(VerifactuRecord.TRAINING_CHAIN)).containsEntry(VerifactuStatus.ACCEPTED, 2L);
        // Only Brasatech's own tables hold its records; no restaurant chain was touched
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM public.brasatech_verifactu_records", Integer.class)).isEqualTo(2);
        assertThat(store.records().findAll(VerifactuRecord.TRAINING_CHAIN))
                .allSatisfy(r -> assertThat(r.issuerNif()).isEqualTo("B09767898"))
                .allSatisfy(r -> assertThat(r.previous() == null || r.previous().invoiceNumber().startsWith("FBT")).isTrue());
        assertThat(jdbc.queryForObject("SELECT installation_number FROM public.brasatech_verifactu_installations "
                + "WHERE chain = 'TRAINING'", String.class)).startsWith("brasatech-T-");
        assertThat(TenantContext.getCurrentTenant()).isNull();
        // The admin list shows the AEAT's answer
        assertThat(service.list(0, 25)).allSatisfy(row -> assertThat(row.status()).isEqualTo(VerifactuStatus.ACCEPTED));
    }

    @Test
    void theInvoiceEmailGoesToTheOwnerAtTheirVerifiedAddress() {
        service.onInvoicePaid(paid("in_m", "casapepe", 4900));
        BrasatechInvoice invoice = store.findBySource("in_m").orElseThrow();
        var outbox = new AccountMailOutboxJdbcAdapter(ds);
        var claim = outbox.claimForSubject(invoice.id(), NOW.plusSeconds(5)).orElseThrow();
        assertThat(claim.purpose()).isEqualTo("BRASATECH_INVOICE");
        assertThat(outbox.issue(claim, "unused", NOW.plusSeconds(5))).get()
                .satisfies(r -> assertThat(r.email()).isEqualTo("pepe@example.test"));
        // The owner of a location only sees its own invoices
        assertThat(service.forOwner("casapepe", "pepe")).hasSize(1);
        assertThat(service.forOwner("casapepe", "intruder")).isEmpty();
        assertThat(service.ownerDocument("casapepe", "intruder", invoice.id(), "es")).isEmpty();
        assertThat(service.ownerDocument("othertenant", "pepe", invoice.id(), "es")).isEmpty();
    }
}
