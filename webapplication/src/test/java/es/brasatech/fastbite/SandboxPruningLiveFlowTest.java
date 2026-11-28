package es.brasatech.fastbite;

import es.brasatech.fastbite.application.platform.LinkSignature;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.application.platform.SandboxSignInLink;
import es.brasatech.fastbite.application.tenant.LocalSandboxArchiveStorage;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.application.tenant.SubscriptionGateway;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * End-to-end live-mode flow tests for pruning sandboxes of live production restaurants
 * (live-allowed=true in test profile only):
 * <ol>
 *   <li>Idle with no unpromoted changes -> DROP -> open -> rebuilt from production bundle.</li>
 *   <li>Idle with unpromoted changes -> ARCHIVE -> open -> restored with one-time banner.</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:sandbox-pruning-live;DB_CLOSE_DELAY=-1",
        "spring.jpa.properties.jakarta.persistence.jdbc.url=jdbc:h2:mem:sandbox-pruning-live;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=", "spring.mail.password=",
        "fastbite.migrations.mode=migrate", "spring.jpa.hibernate.ddl-auto=none", "spring.session.jdbc.initialize-schema=never",
        "stripe.secret.key=", "stripe.webhook.secret=", "stripe.platform.webhook.secret=", "stripe.restaurant-price-id=", "stripe.connected-account=",
        "fastbite.environment=sandbox", "fastbite.version=9.9.9",
        "fastbite.platform.admins=dirtyowner",
        "fastbite.link.url=https://fastbite.example", "fastbite.link.secret=" + SandboxPruningLiveFlowTest.SECRET,
        "fastbite.sandbox.pruning.live-allowed=true",
        "image.upload.directory=${java.io.tmpdir}/fastbite-live-pruning-test/images"
})
class SandboxPruningLiveFlowTest {

    static final String SECRET = "a-secret-of-at-least-thirty-two-characters";

    @DynamicPropertySource
    static void overrideDatasourceForPg16(DynamicPropertyRegistry registry) {
        String pgUrl = System.getProperty("fastbite.pg.test.url");
        if (pgUrl != null && !pgUrl.isBlank()) {
            registry.add("spring.datasource.url", () -> pgUrl);
            registry.add("spring.jpa.properties.jakarta.persistence.jdbc.url", () -> pgUrl);
            registry.add("spring.datasource.username", () -> System.getProperty("fastbite.pg.test.user", "fastbite"));
            registry.add("spring.datasource.password", () -> System.getProperty("fastbite.pg.test.password", "fastbite"));
            registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
            registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        }
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired SandboxPruningService pruningService;
    @Autowired SandboxPruningStore pruningStore;
    @Autowired TenantBackupRestorePort backupRestorePort;
    @Autowired LocalSandboxArchiveStorage archiveStorage;
    @MockitoBean SubscriptionGateway gateway;
    @MockitoBean SandboxLinkPort sandboxLink;

    private HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    private void provisionLinkedLocation(String tenantId, String owner) throws Exception {
        byte[] body = ("{\"tenantId\":\"" + tenantId + "\",\"ownerUsername\":\"" + owner
                + "\",\"ownerName\":\"Owner " + owner + "\",\"plan\":\"RESTAURANT\"}")
                .getBytes(StandardCharsets.UTF_8);
        var resp = client().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/internal/link/locations"))
                .header("Content-Type", "application/json")
                .header("X-FastBite-Signature", LinkSignature.header(SECRET, Instant.now(), body))
                .header("X-FastBite-Version", "9.9.9")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
    }

    private void enableLivePruningAndBackdate(String tenantId, int daysAgo) {
        jdbc.update("UPDATE public.sandbox_pruning_settings SET dry_run = FALSE, live_idle_days = 30, archive_retention_months = 12 WHERE id = 1");
        Instant old = Instant.now().minus(daysAgo, ChronoUnit.DAYS);
        jdbc.update("UPDATE public.tenant_locations SET created_at = ? WHERE tenant_id = ?", Timestamp.from(old), tenantId);
        jdbc.update("UPDATE public.sandbox_pruning_state SET last_login_at = ?, last_evaluated_at = NULL WHERE tenant_id = ?",
                Timestamp.from(old), tenantId);
    }

    private boolean schemaExists(String tenantId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.schemata WHERE LOWER(schema_name) = LOWER(?)",
                Integer.class, "tenant_" + tenantId);
        return count != null && count > 0;
    }

    private int productCount(String tenantId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM tenant_" + tenantId + ".products", Integer.class);
        return count == null ? 0 : count;
    }

    @Test
    void dropThenOpenRebuildsFromProductionBundle() throws Exception {
        String tenant = "liveclean";
        String owner = "cleanowner";
        provisionLinkedLocation(tenant, owner);
        backupRestorePort.importDemoTemplate(tenant, "kebab");
        int initialProducts = productCount(tenant);
        assertThat(initialProducts).isGreaterThan(0);

        ByteArrayOutputStream prodBundleOut = new ByteArrayOutputStream();
        backupRestorePort.exportProductionBundle(tenant, prodBundleOut);
        byte[] prodBundleBytes = prodBundleOut.toByteArray();
        String promotedHash = backupRestorePort.computeProductionBundleHash(new ByteArrayInputStream(prodBundleBytes));
        assertThat(promotedHash).hasSize(64);

        // Record promoted bundle hash via signed link endpoint
        byte[] hashBody = ("{\"tenantId\":\"" + tenant + "\",\"ownerUsername\":\"" + owner
                + "\",\"bundleHash\":\"" + promotedHash + "\"}").getBytes(StandardCharsets.UTF_8);
        var hashResp = client().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/internal/link/promotion-recorded"))
                .header("Content-Type", "application/json")
                .header("X-FastBite-Signature", LinkSignature.header(SECRET, Instant.now(), hashBody))
                .header("X-FastBite-Version", "9.9.9")
                .POST(HttpRequest.BodyPublishers.ofByteArray(hashBody))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(hashResp.statusCode()).isEqualTo(200);

        enableLivePruningAndBackdate(tenant, 40);
        when(sandboxLink.fetchProductionLocationStatusForPruning(tenant, owner))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));
        when(sandboxLink.streamProductionSetupBundle(eq(tenant), eq(owner), anyLong()))
                .thenAnswer(inv -> new ByteArrayInputStream(prodBundleBytes));

        // Run pruning -> should DROP schema while keeping mapping
        SandboxPruningService.RunSummary summary = pruningService.runBatch();
        assertThat(summary.dryRun()).isFalse();
        assertThat(summary.dropped()).isGreaterThanOrEqualTo(1);
        assertThat(schemaExists(tenant)).isFalse();
        SandboxPruningState stateAfterDrop = pruningStore.findState(tenant).orElseThrow();
        assertThat(stateAfterDrop.lastStage()).isEqualTo(SandboxPruningStage.LIVE_IDLE_DROP);
        assertThat(stateAfterDrop.droppedAt()).isNotNull();

        // Owner enters sandbox -> automatically rebuilds from production setup!
        String token = SandboxSignInLink.issue(SECRET, owner, tenant, "9.9.9", Instant.now());
        HttpClient browser = client();
        var opened = browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/link/enter?token=" + token))
                .header("Accept-Language", "es")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(opened.statusCode()).isEqualTo(200);
        assertThat(schemaExists(tenant)).isTrue();
        assertThat(productCount(tenant)).isEqualTo(initialProducts);
        assertThat(opened.body()).doesNotContain("Sandbox en reposo: lo hemos restaurado tal como lo dejaste");
    }

    @Test
    void archiveThenOpenRestoresWithOneTimeBanner() throws Exception {
        String tenant = "livedirty";
        String owner = "dirtyowner";
        provisionLinkedLocation(tenant, owner);
        backupRestorePort.importDemoTemplate(tenant, "kebab");
        int initialProducts = productCount(tenant);
        assertThat(initialProducts).isGreaterThan(0);

        // No promoted hash recorded (or mismatched hash) -> unpromoted changes -> ARCHIVE
        enableLivePruningAndBackdate(tenant, 40);
        when(sandboxLink.fetchProductionLocationStatusForPruning(tenant, owner))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        SandboxPruningService.RunSummary summary = pruningService.runBatch();
        assertThat(summary.dryRun()).isFalse();
        assertThat(summary.archived()).isGreaterThanOrEqualTo(1);
        assertThat(schemaExists(tenant)).isFalse();

        SandboxPruningState archived = pruningStore.findState(tenant).orElseThrow();
        assertThat(archived.lastStage()).isEqualTo(SandboxPruningStage.ARCHIVED);
        assertThat(archived.isArchived()).isTrue();
        assertThat(archiveStorage.verifyArchive(archived.archivePath(), archived.archiveSizeBytes(), archived.archiveSha256())).isTrue();

        String shotsDir = System.getProperty("fastbite.shots.dir");
        if (shotsDir != null && !shotsDir.isBlank()) {
            // Capture admin view showing LIVE_IDLE_DROP + ARCHIVED (expires on ...) and settings BEFORE waking livedirty.
            provisionLinkedLocation("adminhome", owner);
            String adminToken = SandboxSignInLink.issue(SECRET, owner, "adminhome", "9.9.9", Instant.now());
            runNodeCapture(shotsDir, "admin", adminToken);

            // Capture live restored-from-archive banner via real Chromium opening /link/enter for livedirty.
            String bannerToken = SandboxSignInLink.issue(SECRET, owner, tenant, "9.9.9", Instant.now());
            runNodeCapture(shotsDir, "banner", bannerToken);
            assertThat(schemaExists(tenant)).isTrue();
            assertThat(productCount(tenant)).isEqualTo(initialProducts);
            return;
        }

        // Owner opens sandbox -> restored from archive with one-time Spanish banner!
        String token = SandboxSignInLink.issue(SECRET, owner, tenant, "9.9.9", Instant.now());
        HttpClient browser = client();
        var firstOpen = browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/link/enter?token=" + token))
                .header("Accept-Language", "es")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(firstOpen.statusCode()).isEqualTo(200);
        assertThat(schemaExists(tenant)).isTrue();
        assertThat(productCount(tenant)).isEqualTo(initialProducts);
        assertThat(firstOpen.body()).contains("Sandbox en reposo: lo hemos restaurado tal como lo dejaste");

        // Second open -> banner is gone (shown strictly once)
        var secondOpen = browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/owner/console?location=" + tenant))
                .header("Accept-Language", "es")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(secondOpen.statusCode()).isEqualTo(200);
        assertThat(secondOpen.body()).doesNotContain("Sandbox en reposo: lo hemos restaurado tal como lo dejaste");
    }

    private void runNodeCapture(String shotsDir, String mode, String token) throws Exception {
        Process p = new ProcessBuilder(
                "node",
                shotsDir + "/capture-pg.mjs",
                "http://localhost:" + port,
                shotsDir,
                mode,
                token)
                .redirectErrorStream(true)
                .start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = p.waitFor();
        assertThat(exit).as("capture-pg.mjs (" + mode + ") output: " + output).isZero();
    }
}
