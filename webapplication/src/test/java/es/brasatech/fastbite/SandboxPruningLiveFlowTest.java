package es.brasatech.fastbite;

import com.sun.net.httpserver.HttpServer;
import es.brasatech.fastbite.application.platform.LinkSignature;
import es.brasatech.fastbite.application.platform.SandboxSignInLink;
import es.brasatech.fastbite.application.tenant.LocalSandboxArchiveStorage;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.application.tenant.SubscriptionGateway;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end live-mode flow tests for pruning sandboxes of live production restaurants
 * (live-allowed=true in test profile only), using the real {@code HttpSandboxLink} over real HTTP:
 * <ol>
 *   <li>Idle with no unpromoted changes -> DROP -> modify product in production -> open -> rebuilt from
 *       production via real signed {@code /internal/link/production-setup-bundle} with the NEW product!</li>
 *   <li>Idle with unpromoted changes -> ARCHIVE -> open -> restored with one-time banner (and zip kept for 7 days).</li>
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
        "fastbite.link.secret=" + SandboxPruningLiveFlowTest.SECRET,
        "fastbite.sandbox.pruning.live-allowed=true",
        "image.upload.directory=${java.io.tmpdir}/fastbite-live-pruning-test/images"
})
class SandboxPruningLiveFlowTest {

    static final String SECRET = "a-secret-of-at-least-thirty-two-characters";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static HttpServer fakeProductionServer;
    private static int fakeProductionPort;
    private static final AtomicReference<TenantBackupRestorePort> PROD_EXPORTER = new AtomicReference<>();
    private static final AtomicReference<String> PROD_SOURCE_TENANT = new AtomicReference<>();

    @BeforeAll
    static void startProductionLinkPeer() throws Exception {
        fakeProductionServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeProductionPort = fakeProductionServer.getAddress().getPort();

        // Real signed /internal/link/location-status handler (production side)
        fakeProductionServer.createContext("/internal/link/location-status", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String owner = queryParam(query, "owner");
            String tenant = queryParam(query, "tenant");
            String sig = exchange.getRequestHeaders().getFirst("X-FastBite-Signature");
            String ver = exchange.getRequestHeaders().getFirst("X-FastBite-Version");
            byte[] payload = LinkSignature.locationStatusPayload(owner, tenant);
            if (!"9.9.9".equals(ver) || !LinkSignature.verify(SECRET, sig, payload, Instant.now())) {
                byte[] err = "{\"message\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            byte[] ok = "{\"exists\":true,\"closed\":false,\"hasFiscalOrPaidActivity\":true,\"hasOrdersInProgress\":false,\"pendingDelete\":false}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });

        // Real signed /internal/link/production-setup-bundle handler streaming live production setup
        fakeProductionServer.createContext("/internal/link/production-setup-bundle", exchange -> {
            byte[] content = exchange.getRequestBody().readAllBytes();
            String sig = exchange.getRequestHeaders().getFirst("X-FastBite-Signature");
            String ver = exchange.getRequestHeaders().getFirst("X-FastBite-Version");
            if (!"9.9.9".equals(ver) || !LinkSignature.verify(SECRET, sig, content, Instant.now())) {
                byte[] err = "{\"message\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            JsonNode body = JSON.readTree(content);
            String requestedTenant = body.get("tenantId").asString();
            String sourceTenant = PROD_SOURCE_TENANT.get() != null ? PROD_SOURCE_TENANT.get() : requestedTenant;
            ByteArrayOutputStream zipOut = new ByteArrayOutputStream();
            PROD_EXPORTER.get().exportProductionBundle(sourceTenant, zipOut);
            byte[] zipBytes = zipOut.toByteArray();
            exchange.getResponseHeaders().add("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, zipBytes.length);
            exchange.getResponseBody().write(zipBytes);
            exchange.close();
        });

        fakeProductionServer.start();
    }

    @AfterAll
    static void stopProductionLinkPeer() {
        if (fakeProductionServer != null) {
            fakeProductionServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void configureDynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("fastbite.link.url", () -> "http://127.0.0.1:" + fakeProductionPort);
        registry.add("fastbite.link.internal-url", () -> "http://127.0.0.1:" + fakeProductionPort);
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

    private static String queryParam(String query, String key) {
        if (query == null) return "";
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(key)) {
                return java.net.URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired SandboxPruningService pruningService;
    @Autowired SandboxPruningStore pruningStore;
    @Autowired TenantBackupRestorePort backupRestorePort;
    @Autowired LocalSandboxArchiveStorage archiveStorage;
    @MockitoBean SubscriptionGateway gateway;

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
    void dropThenModifyProductionThenOpenRebuildsWithNewProductOverRealHttpLink() throws Exception {
        PROD_EXPORTER.set(backupRestorePort);
        String tenant = "liveclean";
        String prodSource = "prodsource";
        String owner = "cleanowner";
        provisionLinkedLocation(tenant, owner);
        provisionLinkedLocation(prodSource, owner);
        backupRestorePort.importDemoTemplate(tenant, "kebab");
        backupRestorePort.importDemoTemplate(prodSource, "kebab");
        PROD_SOURCE_TENANT.set(prodSource);

        int initialProducts = productCount(tenant);
        assertThat(initialProducts).isGreaterThan(0);

        String promotedHash = backupRestorePort.computeProductionBundleHash(tenant);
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

        // Run pruning (using real HttpSandboxLink -> /internal/link/location-status) -> DROP
        SandboxPruningService.RunSummary summary = pruningService.runBatch();
        assertThat(summary.dryRun()).isFalse();
        assertThat(summary.dropped()).isGreaterThanOrEqualTo(1);
        assertThat(schemaExists(tenant)).isFalse();
        SandboxPruningState stateAfterDrop = pruningStore.findState(tenant).orElseThrow();
        assertThat(stateAfterDrop.lastStage()).isEqualTo(SandboxPruningStage.LIVE_IDLE_DROP);
        assertThat(stateAfterDrop.droppedAt()).isNotNull();

        // Modify a product in production AFTER sandbox was dropped!
        String targetProductId = jdbc.queryForObject(
                "SELECT id FROM tenant_" + prodSource + ".products ORDER BY id FETCH FIRST 1 ROWS ONLY",
                String.class);
        jdbc.update("UPDATE tenant_" + prodSource + ".products SET name = ?, price = ? WHERE id = ?",
                "Rebuilt Production Burger", new BigDecimal("19.99"), targetProductId);

        // Owner enters sandbox -> real HttpSandboxLink streams /internal/link/production-setup-bundle -> rebuilds!
        String token = SandboxSignInLink.issue(SECRET, owner, tenant, "9.9.9", Instant.now());
        HttpClient browser = client();
        var opened = browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/link/enter?token=" + token))
                .header("Accept-Language", "es")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(opened.statusCode()).isEqualTo(200);
        assertThat(schemaExists(tenant)).isTrue();
        assertThat(productCount(tenant)).isEqualTo(initialProducts);
        // Assert rebuilt sandbox has the NEW production product name and price!
        String rebuiltName = jdbc.queryForObject(
                "SELECT name FROM tenant_" + tenant + ".products WHERE id = ?", String.class, targetProductId);
        BigDecimal rebuiltPrice = jdbc.queryForObject(
                "SELECT price FROM tenant_" + tenant + ".products WHERE id = ?", BigDecimal.class, targetProductId);
        assertThat(rebuiltName).isEqualTo("Rebuilt Production Burger");
        assertThat(rebuiltPrice).isEqualByComparingTo("19.99");
        assertThat(opened.body()).doesNotContain("Sandbox en reposo: lo hemos restaurado tal como lo dejaste");
    }

    @Test
    void archiveThenOpenRestoresWithOneTimeBannerAndKeepsZipFor7Days() throws Exception {
        PROD_EXPORTER.set(backupRestorePort);
        String tenant = "livedirty";
        String owner = "dirtyowner";
        provisionLinkedLocation(tenant, owner);
        backupRestorePort.importDemoTemplate(tenant, "kebab");
        int initialProducts = productCount(tenant);
        assertThat(initialProducts).isGreaterThan(0);

        enableLivePruningAndBackdate(tenant, 40);

        SandboxPruningService.RunSummary summary = pruningService.runBatch();
        assertThat(summary.dryRun()).isFalse();
        assertThat(summary.archived()).isGreaterThanOrEqualTo(1);
        assertThat(schemaExists(tenant)).isFalse();

        SandboxPruningState archived = pruningStore.findState(tenant).orElseThrow();
        String archivePath = archived.archivePath();
        assertThat(archived.lastStage()).isEqualTo(SandboxPruningStage.ARCHIVED);
        assertThat(archived.isArchived()).isTrue();
        assertThat(archiveStorage.verifyArchive(archivePath, archived.archiveSizeBytes(), archived.archiveSha256())).isTrue();

        String shotsDir = System.getProperty("fastbite.shots.dir");
        if (shotsDir != null && !shotsDir.isBlank()) {
            provisionLinkedLocation("adminhome", owner);
            String adminTokenEs = SandboxSignInLink.issue(SECRET, owner, "adminhome", "9.9.9", Instant.now());
            String adminTokenEn = SandboxSignInLink.issue(SECRET, owner, "adminhome", "9.9.9", Instant.now().plusSeconds(1));
            runNodeCapture(shotsDir, "admin", adminTokenEs, adminTokenEn);

            String bannerToken = SandboxSignInLink.issue(SECRET, owner, tenant, "9.9.9", Instant.now().plusSeconds(2));
            runNodeCapture(shotsDir, "banner", bannerToken, "");
            assertThat(schemaExists(tenant)).isTrue();
            assertThat(productCount(tenant)).isEqualTo(initialProducts);
            assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isTrue();
            return;
        }

        // Owner opens sandbox -> restored from archive with one-time Spanish banner; zip kept for 7 days!
        String token = SandboxSignInLink.issue(SECRET, owner, tenant, "9.9.9", Instant.now());
        HttpClient browser = client();
        var firstOpen = browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/link/enter?token=" + token))
                .header("Accept-Language", "es")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(firstOpen.statusCode()).isEqualTo(200);
        assertThat(schemaExists(tenant)).isTrue();
        assertThat(productCount(tenant)).isEqualTo(initialProducts);
        assertThat(firstOpen.body()).contains("Sandbox en reposo: lo hemos restaurado tal como lo dejaste");
        assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isTrue();

        // Second open -> banner is gone (shown strictly once)
        var secondOpen = browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/owner/console?location=" + tenant))
                .header("Accept-Language", "es")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(secondOpen.statusCode()).isEqualTo(200);
        assertThat(secondOpen.body()).doesNotContain("Sandbox en reposo: lo hemos restaurado tal como lo dejaste");
    }

    private void runNodeCapture(String shotsDir, String mode, String token1, String token2) throws Exception {
        Process p = new ProcessBuilder(
                "node",
                shotsDir + "/capture-pg.mjs",
                "http://localhost:" + port,
                shotsDir,
                mode,
                token1,
                token2)
                .redirectErrorStream(true)
                .start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = p.waitFor();
        assertThat(exit).as("capture-pg.mjs (" + mode + ") output: " + output).isZero();
    }
}
