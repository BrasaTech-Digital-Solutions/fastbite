package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.SandboxProvisioningPort;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SyncAuditJdbcTest {

    private static JdbcDataSource freshDb(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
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
        return ds;
    }

    @Test
    void syncOwnerContactResolvesEmailConflictByClearingStaleOwnerRow() throws Exception {
        JdbcDataSource ds = freshDb("owner_email_conflict");
        Instant t0 = Instant.parse("2026-07-01T12:00:00Z");

        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO public.users (id, username, password, full_name, active, tenant_id, email, email_verified_at) "
                            + "VALUES ('u1', 'staleowner', 'h', 'Stale', TRUE, 'oldloc', 'shared@example.test', ?)")) {
                ps.setLong(1, t0.minusSeconds(100).toEpochMilli());
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO public.user_roles (user_id, role) VALUES ('u1', 'OWNER')")) {
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO public.users (id, username, password, full_name, active, tenant_id) "
                            + "VALUES ('u2', 'newowner', 'h', 'New', TRUE, 'newloc')")) {
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO public.user_roles (user_id, role) VALUES ('u2', 'OWNER')")) {
                ps.executeUpdate();
            }
        }

        TenantRegistrationJdbcAdapter adapter = new TenantRegistrationJdbcAdapter(ds);
        adapter.syncOwnerContact("newowner", "New Owner", "SHARED@example.test", t0, "es");

        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT email, email_verified_at FROM public.users WHERE username = 'staleowner'");
                 ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isNull();
                assertThat(rs.getObject(2)).isNull();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT email, email_verified_at, account_language FROM public.users WHERE username = 'newowner'");
                 ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("shared@example.test");
                assertThat(rs.getLong(2)).isEqualTo(t0.toEpochMilli());
                assertThat(rs.getString(3)).isEqualTo("es");
            }
        }
    }

    @Test
    void resetToPendingAndPendingSessionInvalidationsUpsertCleanly() {
        JdbcDataSource ds = freshDb("upsert_queues");
        Instant t0 = Instant.parse("2026-07-01T12:00:00Z");

        SandboxProvisioningJdbcAdapter prov = new SandboxProvisioningJdbcAdapter(ds);
        prov.resetToPending("bistro", "ana", t0);
        assertThat(prov.find("bistro").orElseThrow().state()).isEqualTo(SandboxProvisioningPort.State.PENDING);
        prov.done("bistro", t0.plusSeconds(10));
        assertThat(prov.find("bistro").orElseThrow().state()).isEqualTo(SandboxProvisioningPort.State.DONE);
        prov.resetToPending("bistro", "ana", t0.plusSeconds(20));
        assertThat(prov.find("bistro").orElseThrow().state()).isEqualTo(SandboxProvisioningPort.State.PENDING);

        PendingSandboxSessionInvalidationJdbcAdapter sess = new PendingSandboxSessionInvalidationJdbcAdapter(ds);
        sess.enqueue("ana", "down", t0, t0);
        assertThat(sess.due(t0, 10)).hasSize(1);
        assertThat(sess.claim("ana", t0, t0.minusSeconds(60))).isTrue();
        // Claimed row is excluded from due() so it cannot starve other rows
        assertThat(sess.due(t0, 10)).isEmpty();
        sess.markDone("ana");
        assertThat(sess.due(t0.plusSeconds(1000), 10)).isEmpty();
    }
}
