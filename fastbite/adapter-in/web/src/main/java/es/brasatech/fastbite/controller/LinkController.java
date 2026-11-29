package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.office.ProductService;
import es.brasatech.fastbite.application.platform.LinkSignature;
import es.brasatech.fastbite.application.platform.LinkedLocationService;
import es.brasatech.fastbite.application.platform.OwnerDeletionPort;
import es.brasatech.fastbite.application.platform.PendingSandboxOwnerDeletionPort;
import es.brasatech.fastbite.application.platform.PlatformAdminQueryPort;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.AdminExceptionStore;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.tenant.TenantRegistrationPort;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.domain.tenant.TenantProvisioningInProgressException;
import es.brasatech.fastbite.security.AccountSessionInvalidator;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The sandbox's side of the link: production sets up here every location it creates. Only a linked
 * sandbox answers, and only calls signed with the shared secret by the same version of FastBite.
 */
@RestController
@Slf4j
public class LinkController {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final PlatformEnvironment environment;
    private final PlatformLink link;
    private final LinkedLocationService locations;
    private final PasswordEncoder passwords;
    private final ObjectMapper json;
    private final String version;
    private final TenantLocationService tenantLocationService;
    private final ProductService productService;
    private final TenantBackupRestorePort backupRestorePort;
    private final TenantDeletionPort deletionPort;
    private final TenantRoutingResolver routingResolver;
    private final AdminExceptionStore adminExceptionStore;
    private final AdminExceptionService adminExceptionService;
    private final TenantRegistrationPort registrationPort;
    private final SandboxPruningService sandboxPruningService;
    private final AccountSessionInvalidator sessionInvalidator;
    private final Clock clock;
    private final ZoneId ordersTimeZone;
    private OwnerDeletionPort ownerDeletionPort;
    private SandboxPruningStore sandboxPruningStore;
    private PlatformAdminQueryPort adminQueryPort;

    @Autowired(required = false)
    public void setOwnerDeletionPort(OwnerDeletionPort ownerDeletionPort) {
        this.ownerDeletionPort = ownerDeletionPort;
    }

    @Autowired(required = false)
    public void setSandboxPruningStore(SandboxPruningStore sandboxPruningStore) {
        this.sandboxPruningStore = sandboxPruningStore;
    }

    @Autowired(required = false)
    public void setAdminQueryPort(PlatformAdminQueryPort adminQueryPort) {
        this.adminQueryPort = adminQueryPort;
    }

    @Autowired
    public LinkController(PlatformEnvironment environment, PlatformLink link, LinkedLocationService locations,
            PasswordEncoder passwords, ObjectMapper json, @Value("${fastbite.version:dev}") String version,
            TenantLocationService tenantLocationService, ProductService productService,
            TenantBackupRestorePort backupRestorePort,
            @Autowired(required = false) TenantDeletionPort deletionPort,
            @Autowired(required = false) TenantRoutingResolver routingResolver,
            @Autowired(required = false) AdminExceptionStore adminExceptionStore,
            @Autowired(required = false) AdminExceptionService adminExceptionService,
            @Autowired(required = false) TenantRegistrationPort registrationPort,
            @Autowired(required = false) SandboxPruningService sandboxPruningService,
            @Autowired(required = false) AccountSessionInvalidator sessionInvalidator,
            @Autowired(required = false) Clock clock,
            @Value("${fastbite.orders.time-zone:Europe/Madrid}") String ordersTimeZone) {
        this.environment = environment;
        this.link = link;
        this.locations = locations;
        this.passwords = passwords;
        this.json = json;
        this.version = version;
        this.tenantLocationService = tenantLocationService;
        this.productService = productService;
        this.backupRestorePort = backupRestorePort;
        this.deletionPort = deletionPort;
        this.routingResolver = routingResolver;
        this.adminExceptionStore = adminExceptionStore;
        this.adminExceptionService = adminExceptionService;
        this.registrationPort = registrationPort;
        this.sandboxPruningService = sandboxPruningService;
        this.sessionInvalidator = sessionInvalidator;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.ordersTimeZone = ZoneId.of(ordersTimeZone == null || ordersTimeZone.isBlank() ? "Europe/Madrid" : ordersTimeZone);
    }

    public LinkController(PlatformEnvironment environment, PlatformLink link, LinkedLocationService locations,
            PasswordEncoder passwords, ObjectMapper json, String version,
            TenantLocationService tenantLocationService, ProductService productService,
            TenantBackupRestorePort backupRestorePort,
            TenantDeletionPort deletionPort,
            TenantRoutingResolver routingResolver,
            AdminExceptionStore adminExceptionStore,
            AdminExceptionService adminExceptionService,
            TenantRegistrationPort registrationPort,
            SandboxPruningService sandboxPruningService,
            Clock clock,
            String ordersTimeZone) {
        this(environment, link, locations, passwords, json, version, tenantLocationService, productService,
                backupRestorePort, deletionPort, routingResolver, adminExceptionStore, adminExceptionService,
                registrationPort, sandboxPruningService, null, clock, ordersTimeZone);
    }

    public LinkController(PlatformEnvironment environment, PlatformLink link, LinkedLocationService locations,
            PasswordEncoder passwords, ObjectMapper json, String version,
            TenantLocationService tenantLocationService, ProductService productService,
            TenantBackupRestorePort backupRestorePort,
            TenantDeletionPort deletionPort,
            TenantRoutingResolver routingResolver,
            AdminExceptionStore adminExceptionStore,
            SandboxPruningService sandboxPruningService,
            Clock clock,
            String ordersTimeZone) {
        this(environment, link, locations, passwords, json, version, tenantLocationService, productService,
                backupRestorePort, deletionPort, routingResolver, adminExceptionStore, null, null,
                sandboxPruningService, clock, ordersTimeZone);
    }

    public LinkController(PlatformEnvironment environment, PlatformLink link, LinkedLocationService locations,
            PasswordEncoder passwords, ObjectMapper json, String version,
            TenantLocationService tenantLocationService, ProductService productService,
            TenantBackupRestorePort backupRestorePort,
            TenantDeletionPort deletionPort,
            TenantRoutingResolver routingResolver,
            AdminExceptionStore adminExceptionStore,
            Clock clock,
            String ordersTimeZone) {
        this(environment, link, locations, passwords, json, version, tenantLocationService, productService,
                backupRestorePort, deletionPort, routingResolver, adminExceptionStore, null, clock, ordersTimeZone);
    }

    public LinkController(PlatformEnvironment environment, PlatformLink link, LinkedLocationService locations,
            PasswordEncoder passwords, ObjectMapper json, String version,
            TenantLocationService tenantLocationService, ProductService productService,
            TenantBackupRestorePort backupRestorePort,
            TenantDeletionPort deletionPort,
            TenantRoutingResolver routingResolver,
            Clock clock,
            String ordersTimeZone) {
        this(environment, link, locations, passwords, json, version, tenantLocationService, productService,
                backupRestorePort, deletionPort, routingResolver, null, null, clock, ordersTimeZone);
    }

    public LinkController(PlatformEnvironment environment, PlatformLink link, LinkedLocationService locations,
            PasswordEncoder passwords, ObjectMapper json, String version,
            TenantLocationService tenantLocationService, ProductService productService,
            TenantBackupRestorePort backupRestorePort) {
        this(environment, link, locations, passwords, json, version, tenantLocationService, productService,
                backupRestorePort, null, null, null, null, Clock.systemUTC(), "Europe/Madrid");
    }

    @PostMapping("/internal/link/locations")
    public ResponseEntity<Map<String, String>> location(@RequestBody byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (!LinkSignature.verify(link.secret(), signature, content, Instant.now())) {
            log.warn("Refused a link call that is not signed with the shared secret, or too old");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            // During a release: production tries again once both run the same version
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String verifiedRaw = text(body, "ownerEmailVerifiedAt");
        Instant verifiedAt = null;
        if (verifiedRaw != null && !verifiedRaw.isBlank()) {
            try {
                verifiedAt = Instant.parse(verifiedRaw);
            } catch (Exception ignored) {
            }
        }
        var location = new SandboxLinkPort.LinkedLocation(text(body, "tenantId"), text(body, "ownerUsername"),
                text(body, "ownerName"), text(body, "plan"), text(body, "ownerEmail"), verifiedAt,
                text(body, "ownerLanguage"));
        try {
            locations.receive(location, unusablePassword());
        } catch (IllegalArgumentException e) {
            log.warn("Refused to set up location {} in the sandbox: {}", location.tenantId(), e.getMessage());
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", e.getMessage()));
        } catch (TenantProvisioningInProgressException e) {
            log.info("Location {} setup is already in progress in the sandbox", location.tenantId());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header("Retry-After", "5")
                    .body(Map.of("status", "in_progress", "message", "Location setup is already in progress"));
        }
        log.info("Location {} of {} is set up in the sandbox", location.tenantId(), location.ownerUsername());
        return ResponseEntity.ok(Map.of("status", "ready"));
    }

    /**
     * Sandbox-only endpoint called by production when an owner verifies or changes their email/profile
     * or enters the sandbox, keeping sandbox owner contact fields aligned for pruning notices.
     */
    @PostMapping("/internal/link/owner-profile")
    public ResponseEntity<Map<String, String>> ownerProfile(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused an owner-profile link call without a valid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String ownerUsername = text(body, "ownerUsername");
        if (ownerUsername == null || ownerUsername.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "ownerUsername is required"));
        }
        Instant verifiedAt = null;
        String verifiedRaw = text(body, "emailVerifiedAt");
        if (verifiedRaw != null && !verifiedRaw.isBlank()) {
            try {
                verifiedAt = Instant.parse(verifiedRaw);
            } catch (Exception ignored) {
            }
        }
        if (registrationPort != null) {
            registrationPort.syncOwnerContact(ownerUsername, text(body, "fullName"),
                    text(body, "email"), verifiedAt, text(body, "language"));
        }
        return ResponseEntity.ok(Map.of("status", "synced"));
    }

    /**
     * Sandbox-only idempotent endpoint called by production when an owner changes or resets their
     * password (J61), signing the owner out of any active sandbox sessions.
     */
    @PostMapping("/internal/link/invalidate-owner-sessions")
    public ResponseEntity<Map<String, String>> invalidateOwnerSessions(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused an invalidate-owner-sessions link call without a valid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String ownerUsername = text(body, "ownerUsername");
        if (ownerUsername == null || ownerUsername.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "ownerUsername is required"));
        }
        if (sessionInvalidator != null) {
            sessionInvalidator.invalidate(ownerUsername.strip(), null, null);
        }
        log.info("Invalidated sandbox sessions for owner {} via production link", ownerUsername.strip());
        return ResponseEntity.ok(Map.of("status", "invalidated"));
    }

    @PostMapping("/internal/link/production-bundle")
    public ResponseEntity<?> bundle(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion,
            HttpServletResponse response) throws IOException {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, Instant.now())) {
            log.warn("Refused a link call that is not signed with the shared secret, or too old");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String tenantId = text(body, "tenantId");
        String ownerUsername = text(body, "ownerUsername");
        if (tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            log.warn("Refused a link bundle call with missing or blank tenantId or ownerUsername");
            return ResponseEntity.badRequest().body(Map.of("message", "tenantId and ownerUsername are required"));
        }
        if (tenantLocationService.getLocation(tenantId).isEmpty()) {
            log.warn("Refused bundle export: location {} not found in the sandbox", tenantId);
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Location " + tenantId + " not found in the sandbox"));
        }
        if (!tenantLocationService.isOwnerOf(ownerUsername, tenantId)) {
            log.warn("Refused bundle export: user {} does not own location {} in the sandbox", ownerUsername, tenantId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "User " + ownerUsername + " does not own location " + tenantId));
        }
        String prev = TenantContext.getCurrentTenant();
        TenantContext.setCurrentTenant(tenantId);
        try {
            if (productService.findAll().isEmpty()) {
                log.info("Refused bundle export: location {} has no products to promote", tenantId);
                return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                        .body(Map.of("message", "Location " + tenantId + " has no products to promote"));
            }
        } finally {
            if (prev == null) TenantContext.clear();
            else TenantContext.setCurrentTenant(prev);
        }

        response.setStatus(HttpStatus.OK.value());
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"bundle-" + tenantId + ".zip\"");
        backupRestorePort.exportProductionBundle(tenantId, response.getOutputStream());
        // Returning null tells Spring MVC that the response body was written directly
        // to HttpServletResponse.getOutputStream() (streaming chunked zip).
        return null;
    }

    /**
     * Production-only endpoint queried by a linked sandbox to rebuild a dropped idle sandbox
     * from production's current setup using the existing production-bundle format.
     */
    @PostMapping("/internal/link/production-setup-bundle")
    public ResponseEntity<?> productionSetupBundle(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion,
            HttpServletResponse response) throws IOException {
        if (!environment.production() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused a production-setup-bundle link call without a valid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by sandbox"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "Production runs FastBite " + version + ", sandbox " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String tenantId = text(body, "tenantId");
        String ownerUsername = text(body, "ownerUsername");
        if (tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "tenantId and ownerUsername are required"));
        }
        if (tenantLocationService.getLocation(tenantId).isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Location " + tenantId + " not found in production"));
        }
        if (!tenantLocationService.isOwnerOf(ownerUsername, tenantId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "User " + ownerUsername + " does not own location " + tenantId));
        }
        response.setStatus(HttpStatus.OK.value());
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"setup-" + tenantId + ".zip\"");
        backupRestorePort.exportProductionBundle(tenantId, response.getOutputStream());
        return null;
    }

    /**
     * Production-only lightweight endpoint returning the deterministic SHA-256 hash of production's
     * current setup bundle so a clean sandbox entry skips downloading the ZIP when unchanged.
     */
    @PostMapping("/internal/link/production-setup-hash")
    public ResponseEntity<Map<String, String>> productionSetupHash(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.production() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused a production-setup-hash link call without a valid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by sandbox"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "Production runs FastBite " + version + ", sandbox " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String tenantId = text(body, "tenantId");
        String ownerUsername = text(body, "ownerUsername");
        if (tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "tenantId and ownerUsername are required"));
        }
        if (tenantLocationService.getLocation(tenantId).isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Location " + tenantId + " not found in production"));
        }
        if (!tenantLocationService.isOwnerOf(ownerUsername, tenantId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "User " + ownerUsername + " does not own location " + tenantId));
        }
        String bundleHash = backupRestorePort.computeProductionBundleHash(tenantId);
        return ResponseEntity.ok(Map.of("bundleHash", bundleHash == null ? "" : bundleHash));
    }

    /**
     * Sandbox-only endpoint called by production after a promotion is applied, recording the
     * deterministic hash of the promoted bundle so idle pruning can detect unpromoted edits.
     */
    @PostMapping("/internal/link/promotion-recorded")
    public ResponseEntity<Map<String, String>> promotionRecorded(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused a promotion-recorded link call without a valid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String tenantId = text(body, "tenantId");
        String ownerUsername = text(body, "ownerUsername");
        String bundleHash = text(body, "bundleHash");
        if (tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "tenantId and ownerUsername are required"));
        }
        if (tenantLocationService.getLocation(tenantId).isEmpty()
                || !tenantLocationService.isOwnerOf(ownerUsername, tenantId)) {
            return ResponseEntity.notFound().build();
        }
        if (sandboxPruningService != null) {
            if (bundleHash == null || bundleHash.isBlank()) {
                sandboxPruningService.clearPromotedBundleHash(tenantId);
            } else {
                sandboxPruningService.recordPromotedBundleHash(tenantId, bundleHash);
            }
        }
        return ResponseEntity.ok(Map.of("status", (bundleHash == null || bundleHash.isBlank()) ? "cleared" : "recorded"));
    }

    /**
     * Production-only read-only status endpoint queried by a linked sandbox before deleting a location.
     * Production never exposes a delete endpoint over the link.
     */
    @GetMapping("/internal/link/location-status")
    public ResponseEntity<?> locationStatus(
            @RequestParam("owner") String owner,
            @RequestParam("tenant") String tenant,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.production() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (owner == null || owner.isBlank() || tenant == null || tenant.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "owner and tenant are required"));
        }
        byte[] payload = LinkSignature.locationStatusPayload(owner, tenant);
        if (!LinkSignature.verify(link.secret(), signature, payload, clock.instant())) {
            log.warn("Refused a location-status link call without a valid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by sandbox"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "Production runs FastBite " + version + ", sandbox " + senderVersion));
        }
        Optional<TenantLocation> location = tenantLocationService.getLocation(tenant);
        if (location.isEmpty()) {
            return ResponseEntity.ok(SandboxLinkPort.ProductionLocationStatus.ABSENT);
        }
        if (!tenantLocationService.isOwnerOf(owner, tenant)) {
            return ResponseEntity.notFound().build();
        }
        boolean closed = tenantLocationService.isClosed(tenant);
        boolean hasActivity = closed || (deletionPort != null && deletionPort.hasFiscalOrPaidActivity(tenant));
        LocalDateTime todayStart = LocalDate.now(clock.withZone(ordersTimeZone)).atStartOfDay();
        boolean hasOrdersInProgress = !closed
                && deletionPort != null
                && deletionPort.hasOrdersInProgressToday(tenant, todayStart, todayStart.plusDays(1));
        TenantLocation loc = location.get();
        boolean legalHold = adminExceptionService != null
                && adminExceptionService.isUnderLegalHold(tenant, loc.ownerUsername());
        boolean pruningExempt = adminExceptionService != null
                && adminExceptionService.isPruningExempt(tenant, loc.ownerUsername());
        return ResponseEntity.ok(new SandboxLinkPort.ProductionLocationStatus(
                true, closed, hasActivity, hasOrdersInProgress, loc.isPendingDelete(), loc.eraseAfter(),
                legalHold, pruningExempt));
    }

    /**
     * Sandbox-only soft-delete (hide) endpoint called by production when production hides a location
     * for its undo window. Signed, owner + location must match, refuses protected tenants, idempotent.
     */
    @PostMapping("/internal/link/hide-location")
    public ResponseEntity<Map<String, String>> hideLocation(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused a hide-location link call that is not signed with the shared secret, or too old");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String tenantId = text(body, "tenantId");
        String ownerUsername = text(body, "ownerUsername");
        String eraseAfterRaw = text(body, "eraseAfter");
        if (tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "tenantId and ownerUsername are required"));
        }
        if (deletionPort != null && deletionPort.isProtectedTenant(tenantId)) {
            log.warn("Refused link hide for protected tenant {}", tenantId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Protected tenant cannot be deleted"));
        }
        Optional<TenantLocation> existing = tenantLocationService.getLocation(tenantId);
        if (existing.isEmpty()) {
            log.info("Sandbox location {} already absent during linked hide for owner {}", tenantId, ownerUsername);
            return ResponseEntity.ok(Map.of("status", "already_deleted"));
        }
        if (!tenantLocationService.isOwnerOf(ownerUsername, tenantId)) {
            log.warn("Refused link hide: owner {} does not own sandbox location {}", ownerUsername, tenantId);
            return ResponseEntity.notFound().build();
        }
        Instant now = clock.instant();
        Instant eraseAfter = now.plus(7, ChronoUnit.DAYS);
        if (eraseAfterRaw != null && !eraseAfterRaw.isBlank()) {
            try {
                eraseAfter = Instant.parse(eraseAfterRaw);
            } catch (Exception ignored) {
            }
        }
        String customDomain = existing.get().customDomain();
        tenantLocationService.markPendingDelete(tenantId, ownerUsername, now, eraseAfter);
        if (routingResolver != null) {
            routingResolver.evictTenant(tenantId);
            if (customDomain != null && !customDomain.isBlank()) {
                routingResolver.evictCache(customDomain);
            }
        }
        log.info("Hidden sandbox location {} for owner {} via production link (erase after {})",
                tenantId, ownerUsername, eraseAfter);
        return ResponseEntity.ok(Map.of("status", "hidden"));
    }

    /**
     * Sandbox-only restore endpoint called by production when the owner undoes a pending deletion.
     * Signed, owner + location must match, idempotent.
     */
    @PostMapping("/internal/link/restore-location")
    public ResponseEntity<Map<String, String>> restoreLocation(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused a restore-location link call that is not signed with the shared secret, or too old");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String tenantId = text(body, "tenantId");
        String ownerUsername = text(body, "ownerUsername");
        if (tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "tenantId and ownerUsername are required"));
        }
        Optional<TenantLocation> existing = tenantLocationService.getLocation(tenantId);
        if (existing.isEmpty()) {
            log.info("Sandbox location {} absent during linked restore for owner {}", tenantId, ownerUsername);
            return ResponseEntity.ok(Map.of("status", "absent"));
        }
        if (!tenantLocationService.isOwnerOf(ownerUsername, tenantId)) {
            log.warn("Refused link restore: owner {} does not own sandbox location {}", ownerUsername, tenantId);
            return ResponseEntity.notFound().build();
        }
        String customDomain = existing.get().customDomain();
        tenantLocationService.clearPendingDelete(tenantId);
        if (routingResolver != null) {
            routingResolver.evictTenant(tenantId);
            if (customDomain != null && !customDomain.isBlank()) {
                routingResolver.evictCache(customDomain);
            }
        }
        log.info("Restored sandbox location {} for owner {} via production link", tenantId, ownerUsername);
        return ResponseEntity.ok(Map.of("status", "restored"));
    }

    /**
     * Sandbox-only cleanup endpoint called by production after production deleted or closed a location.
     * Link-signed only, owner + location must match, refuses protected tenants, idempotent when already gone.
     */
    @PostMapping("/internal/link/delete-location")
    public ResponseEntity<Map<String, String>> deleteLocation(@RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused a delete-location link call that is not signed with the shared secret, or too old");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        JsonNode body = json.readTree(content);
        String tenantId = text(body, "tenantId");
        String ownerUsername = text(body, "ownerUsername");
        if (tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "tenantId and ownerUsername are required"));
        }
        if (deletionPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Sandbox deletion is not available"));
        }
        if (deletionPort.isProtectedTenant(tenantId)) {
            log.warn("Refused link delete for protected tenant {}", tenantId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Protected tenant cannot be deleted"));
        }
        Optional<TenantLocation> existing = tenantLocationService.getLocation(tenantId);
        if (existing.isEmpty()) {
            if (sandboxPruningService != null) {
                sandboxPruningService.deleteState(tenantId);
            }
            log.info("Sandbox location {} already absent during linked delete for owner {}", tenantId, ownerUsername);
            return ResponseEntity.ok(Map.of("status", "already_deleted"));
        }
        if (!tenantLocationService.isOwnerOf(ownerUsername, tenantId)) {
            log.warn("Refused link delete: owner {} does not own sandbox location {}", ownerUsername, tenantId);
            return ResponseEntity.notFound().build();
        }
        String customDomain = existing.get().customDomain();
        deletionPort.deleteTenantCompletely(tenantId);
        if (sandboxPruningService != null) {
            sandboxPruningService.deleteState(tenantId);
        }
        if (routingResolver != null) {
            routingResolver.evictTenant(tenantId);
            if (customDomain != null && !customDomain.isBlank()) {
                routingResolver.evictCache(customDomain);
            }
        }
        log.info("Deleted sandbox location {} for owner {} via production link", tenantId, ownerUsername);
        return ResponseEntity.ok(Map.of("status", "deleted"));
    }

    /**
     * Sandbox-only receiver for mirrored production admin exceptions (OWNER or shared LOCATION).
     * Signed, version-checked, and idempotent by exception UUID. Production never accepts this call.
     */
    @PostMapping("/internal/link/admin-exceptions/upsert")
    public ResponseEntity<Map<String, String>> mirrorAdminExceptionUpsert(
            @RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused an admin-exceptions/upsert link call that is not signed with the shared secret, or too old");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        if (adminExceptionStore == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Admin exception store is not available"));
        }
        try {
            JsonNode body = json.readTree(content);
            UUID id = UUID.fromString(text(body, "id"));
            AdminExceptionType type = AdminExceptionType.valueOf(text(body, "type"));
            AdminExceptionTargetType targetType = AdminExceptionTargetType.valueOf(text(body, "targetType"));
            String targetId = text(body, "targetId");
            String reason = text(body, "reason");
            String createdBy = text(body, "createdBy");
            Instant createdAt = Instant.parse(text(body, "createdAt"));
            Integer intValue = body.hasNonNull("intValue") ? body.get("intValue").asInt() : null;
            Instant expiresAt = body.hasNonNull("expiresAt") ? Instant.parse(text(body, "expiresAt")) : null;
            String removedBy = text(body, "removedBy");
            Instant removedAt = body.hasNonNull("removedAt") ? Instant.parse(text(body, "removedAt")) : null;

            if (type.isAuditOnly() || targetType == AdminExceptionTargetType.NIF) {
                return ResponseEntity.badRequest().body(Map.of("message", "Exception type cannot be mirrored to sandbox"));
            }
            String normalizedTargetId = targetType == AdminExceptionTargetType.LOCATION && targetId != null
                    ? targetId.strip().toLowerCase(Locale.ROOT)
                    : targetId;
            if (targetType == AdminExceptionTargetType.LOCATION
                    && tenantLocationService.getLocation(normalizedTargetId).isEmpty()) {
                log.info("Deferring mirrored LOCATION exception {} for not-yet-provisioned sandbox location {}", id, normalizedTargetId);
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("status", "location_absent"));
            }
            adminExceptionStore.upsertMirrored(new AdminException(
                    id, type, targetType, normalizedTargetId, intValue, reason, createdBy, createdAt, expiresAt, removedBy, removedAt));
            log.info("Mirrored admin exception {} ({} {}:{}) from production", id, type, targetType, normalizedTargetId);
            return ResponseEntity.ok(Map.of("status", "mirrored"));
        } catch (IllegalArgumentException | NullPointerException e) {
            return ResponseEntity.badRequest().body(Map.of("message", "Invalid exception payload"));
        }
    }

    /**
     * Sandbox-only receiver for mirrored production admin exception removals.
     * Signed, version-checked, and idempotent by exception UUID.
     */
    @PostMapping("/internal/link/admin-exceptions/remove")
    public ResponseEntity<Map<String, String>> mirrorAdminExceptionRemove(
            @RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused an admin-exceptions/remove link call that is not signed with the shared secret, or too old");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        if (adminExceptionStore == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Admin exception store is not available"));
        }
        try {
            JsonNode body = json.readTree(content);
            UUID id = UUID.fromString(text(body, "id"));
            String removedBy = text(body, "removedBy");
            Instant removedAt = Instant.parse(text(body, "removedAt"));
            if (removedBy == null || removedBy.isBlank()) {
                return ResponseEntity.badRequest().body(Map.of("message", "removedBy is required"));
            }
            adminExceptionStore.markRemoved(id, removedBy, removedAt);
            log.info("Mirrored removal of admin exception {} from production", id);
            return ResponseEntity.ok(Map.of("status", "removed"));
        } catch (IllegalArgumentException | NullPointerException e) {
            return ResponseEntity.badRequest().body(Map.of("message", "Invalid exception removal payload"));
        }
    }

    /**
     * Sandbox-only read-only status endpoint queried by linked production's admin console to display
     * the sandbox side of a location.
     */
    @GetMapping("/internal/link/sandbox-location-status")
    public ResponseEntity<?> sandboxLocationStatus(
            @RequestParam("owner") String owner,
            @RequestParam("tenant") String tenant,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (owner == null || owner.isBlank() || tenant == null || tenant.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "owner and tenant are required"));
        }
        byte[] payload = LinkSignature.locationStatusPayload(owner, tenant);
        if (!LinkSignature.verify(link.secret(), signature, payload, clock.instant())) {
            log.warn("Refused a sandbox-location-status link call without a valid signature");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        Optional<TenantLocation> location = tenantLocationService.getLocation(tenant);
        if (location.isEmpty()) {
            return ResponseEntity.ok(SandboxLinkPort.SandboxLocationStatus.ABSENT);
        }
        TenantLocation loc = location.get();
        if (!tenantLocationService.isOwnerOf(owner, tenant)) {
            return ResponseEntity.notFound().build();
        }
        Optional<SandboxPruningState> pruning = sandboxPruningStore == null
                ? Optional.empty()
                : sandboxPruningStore.findState(tenant);
        String pruningStage = pruning.map(SandboxPruningState::lastStage).map(Enum::name).orElse(null);
        boolean archived = pruning.map(SandboxPruningState::lastStage).orElse(null) == SandboxPruningStage.ARCHIVED;
        Instant lastActivity = pruning.map(SandboxPruningState::lastLoginAt).orElse(null);
        if (lastActivity == null && adminQueryPort != null) {
            lastActivity = adminQueryPort.findLocationMetadata(tenant)
                    .map(PlatformAdminQueryPort.LocationMetadata::lastActivityAt)
                    .orElse(null);
        }
        return ResponseEntity.ok(new SandboxLinkPort.SandboxLocationStatus(
                true, loc.isPendingDelete(), archived, pruningStage, lastActivity));
    }

    /**
     * Sandbox-only receiver for owner-account deletion lifecycle actions (HIDE, UNDO, ERASE)
     * propagated from production (J59). Signed, version-checked, idempotent.
     */
    @PostMapping("/internal/link/owner-deletion")
    public ResponseEntity<Map<String, String>> propagateOwnerDeletion(
            @RequestBody(required = false) byte[] content,
            @RequestHeader(value = "X-FastBite-Signature", required = false) String signature,
            @RequestHeader(value = "X-FastBite-Version", required = false) String senderVersion) {
        if (!environment.sandbox() || !link.linked()) {
            return ResponseEntity.notFound().build();
        }
        if (content == null || content.length == 0 || !LinkSignature.verify(link.secret(), signature, content, clock.instant())) {
            log.warn("Refused an owner-deletion link call that is not signed with the shared secret, or too old");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Not signed by production"));
        }
        if (!version.equals(senderVersion)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message",
                    "The sandbox runs FastBite " + version + ", production " + senderVersion));
        }
        try {
            JsonNode body = json.readTree(content);
            String ownerUsername = text(body, "ownerUsername");
            String actionRaw = text(body, "action");
            String eraseAfterRaw = text(body, "eraseAfter");
            long seq = body.hasNonNull("seq") ? body.get("seq").asLong(0L) : 0L;
            if (ownerUsername == null || ownerUsername.isBlank() || actionRaw == null || actionRaw.isBlank()) {
                return ResponseEntity.badRequest().body(Map.of("message", "ownerUsername and action are required"));
            }
            PendingSandboxOwnerDeletionPort.Action action =
                    PendingSandboxOwnerDeletionPort.Action.valueOf(actionRaw.strip().toUpperCase(Locale.ROOT));
            Instant now = clock.instant();
            switch (action) {
                case HIDE -> {
                    if (ownerDeletionPort != null && seq > 0L) {
                        long lastSeq = ownerDeletionPort.findSandboxUndoWatermark(ownerUsername);
                        if (lastSeq > 0L && seq < lastSeq) {
                            log.info("Ignoring stale HIDE (seq={}) for {} older than last watermark (seq={})",
                                    seq, ownerUsername, lastSeq);
                            return ResponseEntity.ok(Map.of("status", "ignored_stale_hide"));
                        }
                        ownerDeletionPort.recordSandboxUndoWatermark(ownerUsername, seq, now);
                    }
                    Instant eraseAfter = now.plus(7, ChronoUnit.DAYS);
                    if (eraseAfterRaw != null && !eraseAfterRaw.isBlank()) {
                        try {
                            eraseAfter = Instant.parse(eraseAfterRaw);
                        } catch (Exception ignored) {
                        }
                    }
                    if (sessionInvalidator != null) {
                        sessionInvalidator.invalidate(ownerUsername, null, null);
                    }
                    for (TenantLocation loc : tenantLocationService.getLocationsByOwner(ownerUsername)) {
                        if (deletionPort != null && deletionPort.isProtectedTenant(loc.tenantId())) {
                            continue;
                        }
                        if (!loc.isPendingDelete()) {
                            tenantLocationService.markPendingDelete(loc.tenantId(), ownerUsername, now, eraseAfter);
                            if (routingResolver != null) {
                                routingResolver.evictTenant(loc.tenantId());
                            }
                        }
                    }
                }
                case UNDO -> {
                    if (ownerDeletionPort != null && seq > 0L) {
                        long lastSeq = ownerDeletionPort.findSandboxUndoWatermark(ownerUsername);
                        if (lastSeq > 0L && seq < lastSeq) {
                            log.info("Ignoring stale UNDO (seq={}) for {} older than last watermark (seq={})",
                                    seq, ownerUsername, lastSeq);
                            return ResponseEntity.ok(Map.of("status", "ignored_stale_undo"));
                        }
                        ownerDeletionPort.recordSandboxUndoWatermark(ownerUsername, seq, now);
                    }
                    for (TenantLocation loc : tenantLocationService.getLocationsByOwner(ownerUsername)) {
                        if (loc.isPendingDelete()) {
                            tenantLocationService.clearPendingDelete(loc.tenantId());
                            if (routingResolver != null) {
                                routingResolver.evictTenant(loc.tenantId());
                            }
                        }
                    }
                }
                case ERASE -> {
                    if (sessionInvalidator != null) {
                        sessionInvalidator.invalidate(ownerUsername, null, null);
                    }
                    for (TenantLocation loc : tenantLocationService.getLocationsByOwner(ownerUsername)) {
                        if (deletionPort != null && !deletionPort.isProtectedTenant(loc.tenantId())) {
                            deletionPort.deleteTenantCompletely(loc.tenantId());
                            if (routingResolver != null) {
                                routingResolver.evictTenant(loc.tenantId());
                            }
                        }
                    }
                    if (ownerDeletionPort != null) {
                        ownerDeletionPort.eraseOwnerAccount(ownerUsername);
                    }
                }
            }
            return ResponseEntity.ok(Map.of("status", action.name().toLowerCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", "Invalid owner-deletion payload"));
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode value = body.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    /** Nobody knows it: a linked sandbox is entered through production, never with a password. */
    private String unusablePassword() {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        return passwords.encode(Base64.getEncoder().encodeToString(random));
    }
}
