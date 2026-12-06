package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.PendingSandboxExceptionSyncPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.SubscriptionGateway;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminExceptionJdbcAndNifTrialTest {

    private static JdbcDataSource freshDb(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static void migratePlatform(JdbcDataSource ds) {
        String[] locations = {"classpath:db/migration/platform"};
        Flyway.configure()
                .dataSource(ds)
                .defaultSchema("PUBLIC")
                .schemas("PUBLIC")
                .locations(locations)
                .resourceProvider(new MigrationResourceProvider(locations))
                .javaMigrationClassProvider(List::of)
                .javaMigrations(new V22__Platform_users_and_drop_restaurant_tables())
                .load()
                .migrate();
    }

    @Test
    void v44PersistsActiveExpiredAndRemovedExceptionsWithFullHistory() {
        JdbcDataSource ds = freshDb("v44_exceptions");
        migratePlatform(ds);

        var adapter = new AdminExceptionJdbcAdapter(ds);
        Instant now = Instant.parse("2026-11-27T12:00:00Z");

        AdminException active = new AdminException(
                UUID.randomUUID(), AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.LOCATION,
                "bistro", null, "Court order #123", "admin@fastbite.es", now, now.plus(10, ChronoUnit.DAYS), null, null);
        AdminException expired = new AdminException(
                UUID.randomUUID(), AdminExceptionType.UNDO_WINDOW_DAYS, AdminExceptionTargetType.LOCATION,
                "bistro", 30, "Old pilot", "admin@fastbite.es", now.minus(20, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS), null, null);
        adapter.save(active);
        adapter.save(expired);

        assertThat(adapter.findActive(now)).extracting(AdminException::id).containsExactly(active.id());
        assertThat(adapter.findActiveForTarget(AdminExceptionTargetType.LOCATION, "BISTRO", now))
                .extracting(AdminException::id).containsExactly(active.id());

        assertThat(adapter.markRemoved(active.id(), "admin2@fastbite.es", now.plus(1, ChronoUnit.HOURS))).isTrue();
        assertThat(adapter.findActive(now.plus(2, ChronoUnit.HOURS))).isEmpty();
        // Full history preserved
        assertThat(adapter.findAll()).hasSize(2);
        AdminException reloaded = adapter.findById(active.id()).orElseThrow();
        assertThat(reloaded.removedBy()).isEqualTo("admin2@fastbite.es");
        assertThat(reloaded.removedAt()).isEqualTo(now.plus(1, ChronoUnit.HOURS));
    }

    @Test
    void nifTrialResetAndGrantUpdateAllSiblingLocationsAndStripeCheckoutTrialEnd() throws Exception {
        JdbcDataSource ds = freshDb("nif_reset_grant");
        migratePlatform(ds);

        Instant day0 = Instant.parse("2026-10-01T10:00:00Z");
        Instant day40 = day0.plus(40, ChronoUnit.DAYS);

        var billingAdapter = new BillingJdbcAdapter(ds);
        var nifAdapter = new NifTrialJdbcAdapter(ds);
        var exAdapter = new AdminExceptionJdbcAdapter(ds);
        var env = new PlatformEnvironment("production");
        var admins = new PlatformAdmins("admin@fastbite.es");
        var gateway = mock(SubscriptionGateway.class);
        when(gateway.configured()).thenReturn(true);
        when(gateway.createCheckout(any(BillingAccount.class), any(), anyString()))
                .thenReturn(new SubscriptionGateway.Checkout("cs_1", "https://checkout.stripe.test/cs_1",
                        day40.plus(1, ChronoUnit.DAYS).getEpochSecond(), "shop2", null, false, null, null));

        var subsDay0 = new SubscriptionService(billingAdapter, gateway, env, admins, nifAdapter, Clock.fixed(day0, ZoneOffset.UTC));
        var subsDay40 = new SubscriptionService(billingAdapter, gateway, env, admins, nifAdapter, Clock.fixed(day40, ZoneOffset.UTC));
        var exServiceDay40 = new AdminExceptionService(exAdapter, admins, env, null, subsDay40, Clock.fixed(day40, ZoneOffset.UTC));

        try (var c = ds.getConnection()) {
            try (var ps = c.prepareStatement(
                    "INSERT INTO public.tenant_locations (id, owner_username, tenant_id, plan) VALUES (?, ?, ?, 'PRO')")) {
                ps.setString(1, "id1"); ps.setString(2, "owner1@example.com"); ps.setString(3, "shop1"); ps.executeUpdate();
                ps.setString(1, "id2"); ps.setString(2, "owner2@example.com"); ps.setString(3, "shop2"); ps.executeUpdate();
            }
            BillingJdbcAdapter.createTrial(c, "shop1", "LOCAL_TRIAL", null);
            BillingJdbcAdapter.createTrial(c, "shop2", "LOCAL_TRIAL", null);
            try (var ps = c.prepareStatement(
                    "INSERT INTO public.fiscal_issuers (tax_id, tenant_id, first_seen_at) VALUES (?, ?, ?)")) {
                ps.setString(1, "B12345674"); ps.setString(2, "shop1"); ps.setTimestamp(3, Timestamp.from(day0)); ps.executeUpdate();
                ps.setString(1, "B12345674"); ps.setString(2, "shop2"); ps.setTimestamp(3, Timestamp.from(day0)); ps.executeUpdate();
            }
        }

        subsDay0.startTrialIfNeeded("shop1", "B12345674", day0);
        subsDay0.startTrialIfNeeded("shop2", "B12345674", day0);
        assertThat(subsDay40.canTakeOrders("shop1")).isFalse();
        assertThat(subsDay40.canTakeOrders("shop2")).isFalse();

        // 1. Reset NIF trial on day 40 -> fresh 30 days from day40 on both locations!
        var reset = exServiceDay40.resetNifTrial("b12345674", "New franchise owner", "admin@fastbite.es");
        assertThat(reset.trialStartedAt()).isEqualTo(day40);
        assertThat(reset.trialEndsAt()).isEqualTo(day40.plus(30, ChronoUnit.DAYS));
        assertThat(subsDay40.account("shop1", "owner1@example.com").trialEndsAt()).isEqualTo(day40.plus(30, ChronoUnit.DAYS));
        assertThat(subsDay40.account("shop2", "owner2@example.com").trialEndsAt()).isEqualTo(day40.plus(30, ChronoUnit.DAYS));
        assertThat(subsDay40.canTakeOrders("shop1")).isTrue();

        // 2. Grant 15 extra days -> day40 + 45 days on both locations + Stripe checkout sees it!
        var granted = exServiceDay40.grantNifTrialDays("B12345674", 15, "Commercial pilot", "admin@fastbite.es");
        assertThat(granted.trialEndsAt()).isEqualTo(day40.plus(45, ChronoUnit.DAYS));
        assertThat(subsDay40.account("shop1", "owner1@example.com").trialEndsAt()).isEqualTo(day40.plus(45, ChronoUnit.DAYS));
        assertThat(subsDay40.account("shop2", "owner2@example.com").trialEndsAt()).isEqualTo(day40.plus(45, ChronoUnit.DAYS));

        subsDay40.checkout("shop2", "owner2@example.com");
        ArgumentCaptor<BillingAccount> captor = ArgumentCaptor.forClass(BillingAccount.class);
        verify(gateway).createCheckout(captor.capture(), any(), anyString());
        assertThat(captor.getValue().trialEndsAt()).isEqualTo(day40.plus(45, ChronoUnit.DAYS));

        // 3. Both actions are recorded in admin_exceptions audit trail
        assertThat(exAdapter.findAll()).extracting(AdminException::type)
                .containsExactlyInAnyOrder(AdminExceptionType.NIF_TRIAL_GRANT_DAYS, AdminExceptionType.NIF_TRIAL_RESET);
    }

    @Test
    void v45PendingSandboxExceptionSyncQueueAndIdempotentUpsert() {
        JdbcDataSource ds = freshDb("v45_sync_queue");
        migratePlatform(ds);

        var exAdapter = new AdminExceptionJdbcAdapter(ds);
        var queue = new PendingSandboxExceptionSyncJdbcAdapter(ds);
        Instant now = Instant.parse("2026-11-27T12:00:00Z");

        UUID id = UUID.randomUUID();
        AdminException ownerHold = new AdminException(
                id, AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.OWNER,
                "ana", null, "Dispute", "admin", now, null, null, null);
        // Upsert is idempotent by UUID
        exAdapter.upsertMirrored(ownerHold);
        exAdapter.upsertMirrored(ownerHold);
        assertThat(exAdapter.findAll()).hasSize(1);

        // Retry queue enqueue, claim, reschedule, markDone
        queue.enqueue(id, PendingSandboxExceptionSyncPort.Action.UPSERT, "timeout", now, now.minusSeconds(1));
        assertThat(queue.due(now, 10)).hasSize(1);
        assertThat(queue.claim(id, now, now.minusSeconds(60))).isTrue();
        assertThat(queue.claim(id, now, now.minusSeconds(60))).isFalse();
        queue.reschedule(id, 1, now.plusSeconds(60), "still down", now);
        assertThat(queue.due(now, 10)).isEmpty();
        assertThat(queue.due(now.plusSeconds(61), 10)).hasSize(1);
        queue.markDone(id);
        assertThat(queue.due(now.plusSeconds(120), 10)).isEmpty();
    }
}
