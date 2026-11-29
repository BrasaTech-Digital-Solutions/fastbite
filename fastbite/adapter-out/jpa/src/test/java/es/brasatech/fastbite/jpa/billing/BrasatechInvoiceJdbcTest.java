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

        FiscalProfileService fiscal = mock(FiscalProfileService.class);
        when(fiscal.get()).thenAnswer(call -> profiles.getOrDefault(TenantContext.getCurrentTenant(), FiscalProfile.EMPTY));
        profiles.put("casapepe", COMPLETE);
        TenantLocationService locations = mock(TenantLocationService.class);
        when(locations.getLocation(anyString())).thenAnswer(call -> Optional.of(
                new TenantLocation("l-" + call.getArgument(0), "pepe", call.getArgument(0), "RESTAURANT", null, null)));
        VerifactuSubmitter submitter = mock(VerifactuSubmitter.class);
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
        VerifactuSystem system = new VerifactuSystem("BRASATECH DIGITAL SOLUTIONS S.L.", "B09767898", "FastBite", "FB",
                "1.0", "Servicios de restauración");
        service = new BrasatechInvoiceService(store, fiscal, locations, new PlatformEnvironment("production"), submitter,
                system, Clock.fixed(NOW, ZoneOffset.UTC), new BrasatechInvoiceSettings("B09767898",
                "BRASATECH DIGITAL SOLUTIONS S.L.", "Calle Ganaderos 24, 03130 Santa Pola", "FB", "FBR",
                "Suscripción FastBite - plan Restaurante", "Suscripción al software de restauración FastBite",
                new BigDecimal("21"), 40000, ZoneId.of("Europe/Madrid"), false));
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
        assertThat(invoice.fullNumber()).isEqualTo("FB-2026-000001");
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
        assertThat(record.qrUrl()).startsWith(Verifactu.QR_TEST).contains("numserie=FB-2026-000001");
        assertThat(Verifactu.chained(record, null)).isTrue();
        // The owner's email with the PDF is queued once
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM public.account_email_outbox WHERE purpose = 'BRASATECH_INVOICE' "
                + "AND subject_id = ?", Integer.class, invoice.id())).isEqualTo(1);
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
        assertThat(issued.fullNumber()).isEqualTo("FB-2026-000002");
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
        assertThat(jdbc.queryForList("SELECT seq_number FROM public.brasatech_invoices WHERE series = 'FB-2026' "
                + "ORDER BY seq_number", Integer.class)).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(jdbc.queryForObject("SELECT last_number FROM public.brasatech_invoice_series WHERE series = 'FB-2026'",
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
        // The same Stripe invoice id under another source would collide on full_number only if a number leaked
        assertThatThrownBy(() -> store.transactions().executeWithoutResult(status -> {
            store.nextNumber("FB-2026");
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
        service.onInvoicePaid(paid("in_b", "casapepe", 4900));
        assertThat(store.findBySource("in_b").orElseThrow().fullNumber()).isEqualTo("FB-2026-000002");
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
        assertThat(corrective.fullNumber()).isEqualTo("FBR-2026-000001");
        assertThat(corrective.totalCents()).isEqualTo(-4900);
        assertThat(corrective.baseCents()).isEqualTo(-4050);
        assertThat(corrective.vatCents()).isEqualTo(-850);
        assertThat(corrective.corrects().fullNumber()).isEqualTo(original.fullNumber());
        assertThat(corrective.recipient()).isEqualTo(original.recipient());
        VerifactuRecord record = store.records().findByTicketId(corrective.id()).orElseThrow();
        assertThat(record.invoiceType()).isEqualTo("R1");
        assertThat(record.corrected().invoiceNumber()).isEqualTo("FB-2026-000001");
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
        assertThat(rest.fullNumber()).isEqualTo("FBR-2026-000002");
        // Nothing more can be corrected
        assertThat(service.correctCreditNote("in_p", "cn_extra", 500, 0)).isEmpty();
        // Unknown Stripe invoices are ignored
        assertThat(service.correctRefund("in_unknown", "ch_x", 100)).isEmpty();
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
                .allSatisfy(r -> assertThat(r.previous() == null || r.previous().invoiceNumber().startsWith("FB")).isTrue());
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
