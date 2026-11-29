package es.brasatech.fastbite;

import es.brasatech.fastbite.application.billing.BrasatechInvoiceService;
import es.brasatech.fastbite.application.billing.BrasatechInvoiceSettings;
import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.verifactu.VerifactuSubmitter;
import es.brasatech.fastbite.application.verifactu.VerifactuSystem;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;
import es.brasatech.fastbite.domain.verifactu.Verifactu;
import es.brasatech.fastbite.domain.verifactu.VerifactuRecord;
import es.brasatech.fastbite.jpa.billing.BrasatechInvoiceJdbcAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * J52 review: the gap-free numbering and the chain under racing deliveries, against a real
 * PostgreSQL 16 (the local compose database, already migrated). Skipped unless a URL is given:
 *
 * <pre>
 * ./mvnw -pl webapplication test -Dtest=BrasatechInvoicePostgresConcurrencyTest \
 *   -Dbrasatech.pg.url=jdbc:postgresql://localhost:5634/fastbite_production -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 *
 * Each run uses its own series (PG + time), so it never touches the FB/FBT numbering of the stack.
 */
@EnabledIfSystemProperty(named = "brasatech.pg.url", matches = "jdbc:postgresql://(localhost|127\\.0\\.0\\.1):.*")
class BrasatechInvoicePostgresConcurrencyTest {

    @Test
    void numbersStayGapFreeAndTheChainUnbrokenOnPostgres() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(System.getProperty("brasatech.pg.url"),
                System.getProperty("brasatech.pg.user", "fastbite"), System.getProperty("brasatech.pg.password", "fastbite"));
        BrasatechInvoiceJdbcAdapter store = new BrasatechInvoiceJdbcAdapter(ds);
        String run = "PG" + (System.currentTimeMillis() % 100000000L);
        FiscalProfileService fiscal = mock(FiscalProfileService.class);
        when(fiscal.get()).thenReturn(new FiscalProfile("Casa Pepe SL", null, "12345678Z", "Calle Mayor 1", "28013",
                "Madrid", "Madrid", null, null, "CP", null));
        VerifactuSubmitter submitter = mock(VerifactuSubmitter.class);
        BrasatechInvoiceService service = new BrasatechInvoiceService(store, fiscal, mock(TenantLocationService.class),
                new PlatformEnvironment("production"), submitter,
                new VerifactuSystem("BRASATECH", "B09767898", "FastBite", "FB", "1.0", "x"), Clock.systemUTC(),
                new BrasatechInvoiceSettings("B09767898", "BRASATECH", "Santa Pola", run, run + "R", "Suscripción", "x",
                        new BigDecimal("21"), 40000, ZoneId.of("Europe/Madrid"), false, run, run + "R", false));

        int unique = 12;
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> runs = new ArrayList<>();
        for (int copy = 0; copy < 3; copy++) {
            for (int i = 0; i < unique; i++) {
                String id = "in_" + run + "_" + i;
                runs.add(pool.submit(() -> {
                    start.await();
                    service.onInvoicePaid(new SubscriptionInvoicePaidEvent("evt_" + id, id, "sub", "cus", "pgtest", null,
                            4900, 4900, 0, "eur", Instant.now(), null, null, null, null, null, 4900, null, null, null));
                    return null;
                }));
            }
        }
        start.countDown();
        for (Future<?> future : runs) {
            future.get(120, TimeUnit.SECONDS);
        }
        pool.shutdown();

        JdbcTemplate jdbc = new JdbcTemplate(ds);
        String series = run + "-" + java.time.LocalDate.now(ZoneId.of("Europe/Madrid")).getYear();
        List<Integer> numbers = jdbc.queryForList("SELECT seq_number FROM public.brasatech_invoices WHERE series = ? "
                + "ORDER BY seq_number", Integer.class, series);
        assertThat(numbers).containsExactlyElementsOf(IntStream.rangeClosed(1, unique).boxed().toList());
        List<VerifactuRecord> chain = store.records().findAll(VerifactuRecord.TRAINING_CHAIN);
        for (int i = 0; i < chain.size(); i++) {
            assertThat(chain.get(i).sequence()).isEqualTo(i + 1);
            assertThat(Verifactu.chained(chain.get(i), i == 0 ? null : chain.get(i - 1))).as("record %d", i + 1).isTrue();
        }
        System.out.println("PG16 concurrency: " + runs.size() + " racing deliveries of " + unique + " invoices -> numbers "
                + numbers + ", Brasatech chain " + chain.size() + " records, all chained");
    }
}
