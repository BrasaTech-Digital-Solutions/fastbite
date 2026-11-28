package es.brasatech.fastbite;

import com.sun.net.httpserver.HttpServer;
import es.brasatech.fastbite.application.office.ProductService;
import es.brasatech.fastbite.application.platform.LinkSignature;
import es.brasatech.fastbite.application.platform.LinkedLocationService;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxSignInLink;
import es.brasatech.fastbite.application.tenant.LocalSandboxArchiveStorage;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.application.tenant.SubscriptionGateway;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.controller.LinkController;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end live-mode flow tests for pruning sandboxes of live production restaurants
 * (live-allowed=true in test profile only), using the real {@code HttpSandboxLink} calling the
 * real production-configured {@link LinkController} over real HTTP:
 * <ol>
 *   <li>Verifies real {@link LinkController#productionSetupBundle} owner/location/version-409 guards,
 *       drops idle unchanged sandbox, modifies a product in production, opens sandbox -> rebuilt with NEW product.</li>
 *   <li>Archives idle sandbox with unpromoted changes, verifies anonymous guest GET returns 404 sleeping page
 *       without waking or resetting idle time, then owner opens -> restored with one-time banner.</li>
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
    private static HttpServer productionHttpBridge;
    private static int productionPort;
    private static final AtomicReference<LinkController> PRODUCTION_CONTROLLER = new AtomicReference<>();

    @BeforeAll
    static void startProductionHttpBridge() throws Exception {
        productionHttpBridge = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        productionPort = productionHttpBridge.getAddress().getPort();

        // Delegates directly to the real production-side LinkController.locationStatus
        productionHttpBridge.createContext("/internal/link/location-status", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String owner = queryParam(query, "owner");
            String tenant = queryParam(query, "tenant");
            String sig = exchange.getRequestHeaders().getFirst("X-FastBite-Signature");
            String ver = exchange.getRequestHeaders().getFirst("X-FastBite-Version");
            ResponseEntity<?> entity = PRODUCTION_CONTROLLER.get().locationStatus(owner, tenant, sig, ver);
            byte[] respBytes = entity.getBody() == null ? new byte[0] : JSON.writeValueAsBytes(entity.getBody());
            if (respBytes.length > 0) {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(entity.getStatusCode().value(), respBytes.length == 0 ? -1 : respBytes.length);
            if (respBytes.length > 0) {
                exchange.getResponseBody().write(respBytes);
            }
            exchange.close();
        });

        // Delegates directly to the real production-side LinkController.productionSetupBundle
        productionHttpBridge.createContext("/internal/link/production-setup-bundle", exchange -> {
            byte[] content = exchange.getRequestBody().readAllBytes();
            String sig = exchange.getRequestHeaders().getFirst("X-FastBite-Signature");
            String ver = exchange.getRequestHeaders().getFirst("X-FastBite-Version");
            MockHttpServletResponse servletResp = new MockHttpServletResponse();
            ResponseEntity<?> entity = PRODUCTION_CONTROLLER.get().productionSetupBundle(content, sig, ver, servletResp);
            if (entity == null) {
                byte[] zipBytes = servletResp.getContentAsByteArray();
                exchange.getResponseHeaders().add("Content-Type", "application/zip");
                exchange.sendResponseHeaders(servletResp.getStatus(), zipBytes.length);
                exchange.getResponseBody().write(zipBytes);
            } else {
                byte[] errBytes = entity.getBody() == null ? new byte[0] : JSON.writeValueAsBytes(entity.getBody());
                if (errBytes.length > 0) {
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                }
                exchange.sendResponseHeaders(entity.getStatusCode().value(), errBytes.length == 0 ? -1 : errBytes.length);
                if (errBytes.length > 0) {
                    exchange.getResponseBody().write(errBytes);
                }
            }
            exchange.close();
        });

        productionHttpBridge.start();
    }

    @AfterAll
    static void stopProductionHttpBridge() {
        if (productionHttpBridge != null) {
            productionHttpBridge.stop(0);
        }
    }

    @DynamicPropertySource
    static void configureDynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("fastbite.link.url", () -> "http://127.0.0.1:" + productionPort);
        registry.add("fastbite.link.internal-url", () -> "http://127.0.0.1:" + productionPort);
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
                return URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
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
    @Autowired PasswordEncoder passwordEncoder;
    @MockitoBean SubscriptionGateway gateway;

    private void wireRealProductionLinkController(String prodSourceTenant) {
        PlatformEnvironment prodEnv = new PlatformEnvironment("production");
        PlatformLink prodLink = new PlatformLink(prodEnv, "http://localhost:" + port, "http://localhost:" + port, SECRET, false);

        TenantLocationService prodLocations = mock(TenantLocationService.class);
        when(prodLocations.getLocation("liveclean"))
                .thenReturn(Optional.of(new TenantLocation("p-clean", "cleanowner", "liveclean", "RESTAURANT", null)));
        when(prodLocations.isOwnerOf("cleanowner", "liveclean")).thenReturn(true);
        when(prodLocations.getLocation("livedirty"))
                .thenReturn(Optional.of(new TenantLocation("p-dirty", "dirtyowner", "livedirty", "RESTAURANT", null)));
        when(prodLocations.isOwnerOf("dirtyowner", "livedirty")).thenReturn(true);
        when(prodLocations.isClosed(anyString())).thenReturn(false);

        TenantDeletionPort prodDeletion = mock(TenantDeletionPort.class);
        when(prodDeletion.hasFiscalOrPaidActivity(anyString())).thenReturn(true);

        // Real backupRestorePort exporting the production tenant's current database setup!
        TenantBackupRestorePort prodBackup = new TenantBackupRestorePort() {
            @Override public void exportBackup(String tenantId, OutputStream out) { backupRestorePort.exportBackup(prodSourceTenant, out); }
            @Override public void exportProductionBundle(String tenantId, OutputStream out) { backupRestorePort.exportProductionBundle(prodSourceTenant, out); }
            @Override public RestoreResult importRestore(String tenantId, java.io.InputStream in) { throw new UnsupportedOperationException(); }
            @Override public RestoreResult importProductionBundle(String tenantId, java.io.InputStream in) { throw new UnsupportedOperationException(); }
            @Override public RestoreResult restorePromotionSnapshot(String tenantId, java.io.InputStream in) { throw new UnsupportedOperationException(); }
            @Override public RestoreResult importDemoTemplate(String tenantId, java.io.InputStream in) { throw new UnsupportedOperationException(); }
            @Override public RestoreResult importDemoTemplate(String tenantId, String templateId) { throw new UnsupportedOperationException(); }
            @Override public void cleanTenantData(String tenantId) { throw new UnsupportedOperationException(); }
            @Override public BackupPreview previewBackup(String tenantId, java.io.InputStream in) { throw new UnsupportedOperationException(); }
            @Override public PromotionPreview previewPromotion(String tenantId, java.nio.file.Path bundlePath) { throw new UnsupportedOperationException(); }
            @Override public java.util.List<DemoTemplateDescriptor> getAvailableTemplates(java.util.Locale locale) { return java.util.List.of(); }
        };

        PRODUCTION_CONTROLLER.set(new LinkController(
                prodEnv, prodLink, mock(LinkedLocationService.class), passwordEncoder, JSON, "9.9.9",
                prodLocations, mock(ProductService.class), prodBackup, prodDeletion, null, null, null,
                Clock.systemUTC(), "Europe/Madrid"));
    }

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
    void dropThenModifyProductionThenOpenRebuildsViaRealLinkControllerWithNewProduct() throws Exception {
        String tenant = "liveclean";
        String prodSource = "prodsource";
        String owner = "cleanowner";
        provisionLinkedLocation(tenant, owner);
        provisionLinkedLocation(prodSource, owner);
        backupRestorePort.importDemoTemplate(tenant, "kebab");
        backupRestorePort.importDemoTemplate(prodSource, "kebab");
        wireRealProductionLinkController(prodSource);

        // Verify real LinkController.productionSetupBundle guards: 409 version mismatch, 403 wrong owner, 404 unknown tenant
        byte[] validReq = "{\"tenantId\":\"liveclean\",\"ownerUsername\":\"cleanowner\"}".getBytes(StandardCharsets.UTF_8);
        var ver409 = client().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + productionPort + "/internal/link/production-setup-bundle"))
                .header("Content-Type", "application/json")
                .header("X-FastBite-Signature", LinkSignature.header(SECRET, Instant.now(), validReq))
                .header("X-FastBite-Version", "0.0.1")
                .POST(HttpRequest.BodyPublishers.ofByteArray(validReq))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(ver409.statusCode()).isEqualTo(409);

        byte[] wrongOwnerReq = "{\"tenantId\":\"liveclean\",\"ownerUsername\":\"intruder\"}".getBytes(StandardCharsets.UTF_8);
        var owner403 = client().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + productionPort + "/internal/link/production-setup-bundle"))
                .header("Content-Type", "application/json")
                .header("X-FastBite-Signature", LinkSignature.header(SECRET, Instant.now(), wrongOwnerReq))
                .header("X-FastBite-Version", "9.9.9")
                .POST(HttpRequest.BodyPublishers.ofByteArray(wrongOwnerReq))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(owner403.statusCode()).isEqualTo(403);

        byte[] unknownLocReq = "{\"tenantId\":\"unknownloc\",\"ownerUsername\":\"cleanowner\"}".getBytes(StandardCharsets.UTF_8);
        var loc404 = client().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + productionPort + "/internal/link/production-setup-bundle"))
                .header("Content-Type", "application/json")
                .header("X-FastBite-Signature", LinkSignature.header(SECRET, Instant.now(), unknownLocReq))
                .header("X-FastBite-Version", "9.9.9")
                .POST(HttpRequest.BodyPublishers.ofByteArray(unknownLocReq))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(loc404.statusCode()).isEqualTo(404);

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

        // Run pruning (using real HttpSandboxLink -> real production LinkController.locationStatus) -> DROP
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

        // Owner enters sandbox -> real HttpSandboxLink -> real LinkController.productionSetupBundle -> rebuilds!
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
    void archiveThenGuestGets404WithoutWakeThenOwnerRestoresWithOneTimeBanner() throws Exception {
        String tenant = "livedirty";
        String owner = "dirtyowner";
        provisionLinkedLocation(tenant, owner);
        backupRestorePort.importDemoTemplate(tenant, "kebab");
        wireRealProductionLinkController(tenant);
        int initialProducts = productCount(tenant);
        assertThat(initialProducts).isGreaterThan(0);

        enableLivePruningAndBackdate(tenant, 40);

        SandboxPruningService.RunSummary summary = pruningService.runBatch();
        assertThat(summary.dryRun()).isFalse();
        assertThat(summary.archived()).isGreaterThanOrEqualTo(1);
        assertThat(schemaExists(tenant)).isFalse();

        SandboxPruningState archived = pruningStore.findState(tenant).orElseThrow();
        String archivePath = archived.archivePath();
        Instant lastLoginBeforeGuest = archived.lastLoginAt();
        assertThat(archived.lastStage()).isEqualTo(SandboxPruningStage.ARCHIVED);
        assertThat(archived.isArchived()).isTrue();
        assertThat(archiveStorage.verifyArchive(archivePath, archived.archiveSizeBytes(), archived.archiveSha256())).isTrue();

        // Decision J57: anonymous guest hit on sleeping sandbox returns 404, does NOT wake it, does NOT reset idle time!
        var guestHitEs = client().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/" + tenant + "/menu"))
                .header("Accept-Language", "es")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(guestHitEs.statusCode()).isEqualTo(404);
        assertThat(guestHitEs.body()).contains("Este sandbox está en reposo");
        assertThat(schemaExists(tenant)).isFalse();
        assertThat(pruningStore.findState(tenant).orElseThrow().lastLoginAt()).isEqualTo(lastLoginBeforeGuest);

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
