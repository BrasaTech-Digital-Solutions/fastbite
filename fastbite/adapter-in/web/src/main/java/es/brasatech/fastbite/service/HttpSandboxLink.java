package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.platform.LinkSignature;
import es.brasatech.fastbite.application.platform.PendingSandboxOwnerDeletionPort;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.domain.tenant.AdminException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** Production calling its sandbox, signed with the secret they share and naming the version it runs. */
@Component
public class HttpSandboxLink implements SandboxLinkPort {

    private static final Logger log = LoggerFactory.getLogger(HttpSandboxLink.class);

    public static final String SIGNATURE = "X-FastBite-Signature";
    public static final String VERSION = "X-FastBite-Version";
    static final String LOCATIONS = "/internal/link/locations";
    static final String OWNER_PROFILE = "/internal/link/owner-profile";
    static final String INVALIDATE_OWNER_SESSIONS = "/internal/link/invalidate-owner-sessions";
    static final String PRODUCTION_BUNDLE = "/internal/link/production-bundle";
    static final String PRODUCTION_SETUP_BUNDLE = "/internal/link/production-setup-bundle";
    static final String PRODUCTION_SETUP_HASH = "/internal/link/production-setup-hash";
    static final String PROMOTION_RECORDED = "/internal/link/promotion-recorded";
    static final String LOCATION_STATUS = "/internal/link/location-status";
    static final String SANDBOX_LOCATION_STATUS = "/internal/link/sandbox-location-status";
    static final String OWNER_DELETION = "/internal/link/owner-deletion";
    static final String DELETE_LOCATION = "/internal/link/delete-location";
    static final String HIDE_LOCATION = "/internal/link/hide-location";
    static final String RESTORE_LOCATION = "/internal/link/restore-location";
    static final String UPSERT_EXCEPTION = "/internal/link/admin-exceptions/upsert";
    static final String REMOVE_EXCEPTION = "/internal/link/admin-exceptions/remove";

    private static final ScheduledExecutorService WATCHDOG_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sandbox-bundle-watchdog");
                t.setDaemon(true);
                return t;
            });

    private final PlatformLink link;
    private final ObjectMapper json;
    private final String version;
    private final HttpClient http;
    private final Duration callTimeout;

    @Autowired
    public HttpSandboxLink(PlatformLink link, ObjectMapper json, @Value("${fastbite.version:dev}") String version) {
        this(link, json, version, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), Duration.ofSeconds(40));
    }

    HttpSandboxLink(PlatformLink link, ObjectMapper json, String version, HttpClient http) {
        this(link, json, version, http, Duration.ofSeconds(40));
    }

    HttpSandboxLink(PlatformLink link, ObjectMapper json, String version, HttpClient http, Duration callTimeout) {
        this.link = link;
        this.json = json;
        this.version = version;
        this.http = http;
        this.callTimeout = callTimeout;
    }

    @Override
    public void provision(LinkedLocation location) {
        if (!link.linked()) {
            throw new Unavailable(Reason.UNREACHABLE, "No sandbox is linked");
        }
        var body = json.createObjectNode()
                .put("tenantId", location.tenantId())
                .put("ownerUsername", location.ownerUsername())
                .put("ownerName", location.ownerName())
                .put("plan", location.plan());
        if (location.ownerEmail() != null && !location.ownerEmail().isBlank()) {
            body.put("ownerEmail", location.ownerEmail());
        }
        if (location.ownerEmailVerifiedAt() != null) {
            body.put("ownerEmailVerifiedAt", location.ownerEmailVerifiedAt().toString());
        }
        if (location.ownerLanguage() != null && !location.ownerLanguage().isBlank()) {
            body.put("ownerLanguage", location.ownerLanguage());
        }
        byte[] content = json.writeValueAsBytes(body);
        HttpResponse<String> response;
        try {
            response = http.send(HttpRequest.newBuilder(URI.create(link.internalUrl() + LOCATIONS))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .header(SIGNATURE, LinkSignature.header(link.secret(), Instant.now(), content))
                    .header(VERSION, version)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(content))
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable(Reason.UNREACHABLE, "Interrupted while calling the sandbox", e);
        } catch (Exception e) {
            throw new Unavailable(Reason.UNREACHABLE, "The sandbox could not be reached: " + e.getMessage(), e);
        }
        if (response.statusCode() / 100 != 2) {
            String reason = response.body() == null ? "" : response.body();
            throw new Unavailable(Reason.UNREACHABLE, "The sandbox answered " + response.statusCode() + ": "
                    + reason.substring(0, Math.min(300, reason.length())));
        }
    }

    @Override
    public InputStream streamBundle(String tenantId, String ownerUsername, long maxBytes) {
        return streamSignedBundle(PRODUCTION_BUNDLE, tenantId, ownerUsername, maxBytes);
    }

    @Override
    public InputStream streamProductionSetupBundle(String tenantId, String ownerUsername, long maxBytes) {
        return streamSignedBundle(PRODUCTION_SETUP_BUNDLE, tenantId, ownerUsername, maxBytes);
    }

    @Override
    public Optional<String> fetchProductionSetupBundleHash(String tenantId, String ownerUsername) {
        if (!link.linked() || tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            return Optional.empty();
        }
        var body = json.createObjectNode()
                .put("tenantId", tenantId)
                .put("ownerUsername", ownerUsername);
        String responseBody = postSignedJsonForBody(
                PRODUCTION_SETUP_HASH, json.writeValueAsBytes(body), "fetching production setup bundle hash");
        if (responseBody == null || responseBody.isBlank()) {
            return Optional.empty();
        }
        try {
            var tree = json.readTree(responseBody);
            if (tree != null && tree.hasNonNull("bundleHash")) {
                String hash = tree.get("bundleHash").asString();
                if (hash != null && !hash.isBlank()) {
                    return Optional.of(hash.strip());
                }
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    @Override
    public void invalidateSandboxOwnerSessions(String ownerUsername) {
        if (!link.linked() || ownerUsername == null || ownerUsername.isBlank()) {
            throw new Unavailable(Reason.UNREACHABLE, "No sandbox is linked");
        }
        var body = json.createObjectNode().put("ownerUsername", ownerUsername);
        postSignedJson(INVALIDATE_OWNER_SESSIONS, json.writeValueAsBytes(body), "invalidating sandbox owner sessions");
    }

    @Override
    public void recordPromotionBundleHash(String tenantId, String ownerUsername, String bundleHash) {
        if (!link.linked()) {
            return;
        }
        var body = json.createObjectNode()
                .put("tenantId", tenantId)
                .put("ownerUsername", ownerUsername)
                .put("bundleHash", bundleHash == null ? "" : bundleHash);
        postSignedJson(PROMOTION_RECORDED, json.writeValueAsBytes(body), "recording promoted bundle hash");
    }

    @Override
    public void syncOwnerProfile(
            String ownerUsername,
            String fullName,
            String email,
            Instant emailVerifiedAt,
            String language) {
        if (!link.linked() || ownerUsername == null || ownerUsername.isBlank()) {
            return;
        }
        var body = json.createObjectNode().put("ownerUsername", ownerUsername);
        if (fullName != null && !fullName.isBlank()) {
            body.put("fullName", fullName);
        }
        if (email != null && !email.isBlank()) {
            body.put("email", email);
        }
        if (emailVerifiedAt != null) {
            body.put("emailVerifiedAt", emailVerifiedAt.toString());
        }
        if (language != null && !language.isBlank()) {
            body.put("language", language);
        }
        postSignedJson(OWNER_PROFILE, json.writeValueAsBytes(body), "syncing owner profile");
    }

    private InputStream streamSignedBundle(String path, String tenantId, String ownerUsername, long maxBytes) {
        if (!link.linked()) {
            throw new Unavailable(Reason.UNREACHABLE, "No sandbox is linked");
        }
        var body = json.createObjectNode()
                .put("tenantId", tenantId)
                .put("ownerUsername", ownerUsername);
        byte[] content = json.writeValueAsBytes(body);

        Instant now = Instant.now();
        Instant deadline = now.plus(callTimeout);
        Duration requestTimeout = Duration.between(now, deadline);
        if (requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new Unavailable(Reason.TIMED_OUT, "Timed out before calling the sandbox");
        }

        HttpResponse<InputStream> response;
        try {
            response = http.send(HttpRequest.newBuilder(URI.create(link.internalUrl() + path))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header(SIGNATURE, LinkSignature.header(link.secret(), Instant.now(), content))
                    .header(VERSION, version)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(content))
                    .build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException e) {
            throw new Unavailable(Reason.TIMED_OUT, "The sandbox request timed out waiting for headers: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable(Reason.UNREACHABLE, "Interrupted while calling the sandbox", e);
        } catch (IOException e) {
            if (e instanceof HttpTimeoutException || (e.getCause() instanceof HttpTimeoutException)) {
                throw new Unavailable(Reason.TIMED_OUT, "The sandbox request timed out waiting for headers: " + e.getMessage(), e);
            }
            throw new Unavailable(Reason.UNREACHABLE, "The sandbox could not be reached: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new Unavailable(Reason.UNREACHABLE, "The sandbox could not be reached: " + e.getMessage(), e);
        }

        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isNegative() || remaining.isZero()) {
            try {
                response.body().close();
            } catch (IOException ignored) {
            }
            throw new Unavailable(Reason.TIMED_OUT, "Timed out waiting for sandbox headers");
        }

        if (response.statusCode() / 100 != 2) {
            String reason = "";
            try (InputStream errStream = response.body()) {
                byte[] errBytes = errStream.readNBytes(300);
                reason = new String(errBytes, StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
            log.warn("The sandbox bundle request answered {}: {}", response.statusCode(), reason);
            throw mapSandboxError(response.statusCode());
        }

        if (response.headers() != null) {
            var contentLengthOpt = response.headers().firstValueAsLong("content-length");
            if (contentLengthOpt.isPresent() && contentLengthOpt.getAsLong() > maxBytes) {
                try {
                    response.body().close();
                } catch (IOException ignored) {
                }
                throw new Unavailable(Reason.TOO_LARGE,
                        "Sandbox bundle Content-Length (" + contentLengthOpt.getAsLong() + ") exceeds limit of " + maxBytes + " bytes");
            }
        }

        return WatchdogInputStream.wrap(response.body(), WATCHDOG_EXECUTOR, remaining, maxBytes);
    }

    @Override
    public ProductionLocationStatus fetchProductionLocationStatus(String tenantId, String ownerUsername) {
        return fetchProductionLocationStatusInternal(tenantId, ownerUsername, Duration.ofSeconds(10), true);
    }

    @Override
    public ProductionLocationStatus fetchProductionLocationStatusForPruning(String tenantId, String ownerUsername) {
        return fetchProductionLocationStatusInternal(tenantId, ownerUsername, Duration.ofSeconds(3), false);
    }

    private ProductionLocationStatus fetchProductionLocationStatusInternal(
            String tenantId, String ownerUsername, Duration timeout, boolean treat404AsAbsent) {
        if (!link.linked()) {
            throw new Unavailable(Reason.UNREACHABLE, "No partner environment is linked");
        }
        byte[] payload = LinkSignature.locationStatusPayload(ownerUsername, tenantId);
        String query = "?owner=" + URLEncoder.encode(ownerUsername, StandardCharsets.UTF_8)
                + "&tenant=" + URLEncoder.encode(tenantId, StandardCharsets.UTF_8);
        HttpResponse<String> response;
        try {
            response = http.send(HttpRequest.newBuilder(URI.create(link.internalUrl() + LOCATION_STATUS + query))
                    .timeout(timeout)
                    .header(SIGNATURE, LinkSignature.header(link.secret(), Instant.now(), payload))
                    .header(VERSION, version)
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable(Reason.UNREACHABLE, "Interrupted while checking production location status", e);
        } catch (Exception e) {
            throw new Unavailable(Reason.UNREACHABLE, "Production could not be reached: " + e.getMessage(), e);
        }
        if (treat404AsAbsent && response.statusCode() == 404) {
            return ProductionLocationStatus.ABSENT;
        }
        if (response.statusCode() != 200) {
            String reason = response.body() == null ? "" : response.body();
            throw new Unavailable(response.statusCode() == 409 ? Reason.OTHER_VERSION : Reason.UNREACHABLE,
                    "Production answered " + response.statusCode() + ": "
                            + reason.substring(0, Math.min(300, reason.length())));
        }
        try {
            String body = response.body();
            if (body == null || body.isBlank()) {
                throw new Unavailable(Reason.UNREACHABLE, "Production returned an empty status body");
            }
            var tree = json.readTree(body);
            if (tree == null || !tree.isObject()) {
                throw new Unavailable(Reason.UNREACHABLE, "Production status response is not a JSON object");
            }
            if (!treat404AsAbsent && (!tree.has("exists") || !tree.get("exists").isBoolean())) {
                throw new Unavailable(Reason.UNREACHABLE, "Production status response missing boolean 'exists' field");
            }
            Instant eraseAfter = null;
            if (tree.hasNonNull("eraseAfter")) {
                String raw = tree.get("eraseAfter").asString();
                if (raw != null && !raw.isBlank()) {
                    eraseAfter = Instant.parse(raw);
                }
            }
            return new ProductionLocationStatus(
                    tree.path("exists").asBoolean(false),
                    tree.path("closed").asBoolean(false),
                    tree.path("hasFiscalOrPaidActivity").asBoolean(false),
                    tree.path("hasOrdersInProgress").asBoolean(false),
                    tree.path("pendingDelete").asBoolean(false),
                    eraseAfter,
                    tree.path("legalHold").asBoolean(false),
                    tree.path("pruningExempt").asBoolean(false));
        } catch (Unavailable u) {
            throw u;
        } catch (Exception e) {
            throw new Unavailable(Reason.UNREACHABLE, "Could not parse production status response: " + e.getMessage(), e);
        }
    }

    @Override
    public void deleteSandboxLocation(String tenantId, String ownerUsername) {
        postSignedLocationAction(DELETE_LOCATION, tenantId, ownerUsername, null, "deleting sandbox location");
    }

    @Override
    public void hideSandboxLocation(String tenantId, String ownerUsername, Instant eraseAfter) {
        postSignedLocationAction(HIDE_LOCATION, tenantId, ownerUsername, eraseAfter, "hiding sandbox location");
    }

    @Override
    public void restoreSandboxLocation(String tenantId, String ownerUsername) {
        restoreSandboxLocationAndReportPresence(tenantId, ownerUsername);
    }

    @Override
    public boolean restoreSandboxLocationAndReportPresence(String tenantId, String ownerUsername) {
        if (!link.linked()) {
            throw new Unavailable(Reason.UNREACHABLE, "No sandbox is linked");
        }
        var body = json.createObjectNode()
                .put("tenantId", tenantId)
                .put("ownerUsername", ownerUsername);
        String responseBody = postSignedJsonForBody(RESTORE_LOCATION, json.writeValueAsBytes(body), "restoring sandbox location");
        if (responseBody == null || responseBody.isBlank()) {
            return true;
        }
        try {
            var tree = json.readTree(responseBody);
            if (tree != null && tree.hasNonNull("status") && "absent".equalsIgnoreCase(tree.get("status").asString())) {
                return false;
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    @Override
    public void mirrorExceptionCreate(AdminException exception) {
        if (!link.linked()) {
            throw new Unavailable(Reason.UNREACHABLE, "No sandbox is linked");
        }
        var body = json.createObjectNode()
                .put("id", exception.id().toString())
                .put("type", exception.type().name())
                .put("targetType", exception.targetType().name())
                .put("targetId", exception.targetId())
                .put("reason", exception.reason())
                .put("createdBy", exception.createdBy())
                .put("createdAt", exception.createdAt().toString());
        if (exception.intValue() != null) {
            body.put("intValue", exception.intValue());
        }
        if (exception.expiresAt() != null) {
            body.put("expiresAt", exception.expiresAt().toString());
        }
        if (exception.removedBy() != null) {
            body.put("removedBy", exception.removedBy());
        }
        if (exception.removedAt() != null) {
            body.put("removedAt", exception.removedAt().toString());
        }
        postSignedJson(UPSERT_EXCEPTION, json.writeValueAsBytes(body), "mirroring admin exception");
    }

    @Override
    public void mirrorExceptionRemove(UUID exceptionId, String removedBy, Instant removedAt) {
        if (!link.linked()) {
            throw new Unavailable(Reason.UNREACHABLE, "No sandbox is linked");
        }
        var body = json.createObjectNode()
                .put("id", exceptionId.toString())
                .put("removedBy", removedBy)
                .put("removedAt", removedAt.toString());
        postSignedJson(REMOVE_EXCEPTION, json.writeValueAsBytes(body), "mirroring admin exception removal");
    }

    @Override
    public Optional<SandboxLocationStatus> fetchSandboxLocationStatus(String tenantId, String ownerUsername) {
        if (!link.linked() || tenantId == null || tenantId.isBlank() || ownerUsername == null || ownerUsername.isBlank()) {
            return Optional.empty();
        }
        try {
            byte[] payload = LinkSignature.locationStatusPayload(ownerUsername, tenantId);
            String query = "?owner=" + URLEncoder.encode(ownerUsername, StandardCharsets.UTF_8)
                    + "&tenant=" + URLEncoder.encode(tenantId, StandardCharsets.UTF_8);
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(link.internalUrl() + SANDBOX_LOCATION_STATUS + query))
                            .timeout(Duration.ofSeconds(3))
                            .header(SIGNATURE, LinkSignature.header(link.secret(), Instant.now(), payload))
                            .header(VERSION, version)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200 || response.body() == null || response.body().isBlank()) {
                return Optional.empty();
            }
            var tree = json.readTree(response.body());
            boolean exists = tree.has("exists") && tree.get("exists").asBoolean(false);
            boolean hidden = tree.has("hidden") && tree.get("hidden").asBoolean(false);
            boolean archived = tree.has("archived") && tree.get("archived").asBoolean(false);
            String pruningStage = tree.hasNonNull("pruningStage") ? tree.get("pruningStage").asString() : null;
            Instant lastActivity = null;
            if (tree.hasNonNull("lastActivityAt")) {
                try {
                    lastActivity = Instant.parse(tree.get("lastActivityAt").asString());
                } catch (Exception ignored) {
                }
            }
            return Optional.of(new SandboxLocationStatus(exists, hidden, archived, pruningStage, lastActivity));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            log.debug("Sandbox location status unavailable for {}: {}", tenantId, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void propagateOwnerDeletion(
            String ownerUsername,
            PendingSandboxOwnerDeletionPort.Action action,
            Instant eraseAfter,
            long seq) {
        if (!link.linked()) {
            throw new Unavailable(Reason.UNREACHABLE, "No sandbox is linked");
        }
        var body = json.createObjectNode()
                .put("ownerUsername", ownerUsername)
                .put("action", action.name())
                .put("seq", seq);
        if (eraseAfter != null) {
            body.put("eraseAfter", eraseAfter.toString());
        }
        postSignedJson(OWNER_DELETION, json.writeValueAsBytes(body), "propagating owner deletion " + action);
    }

    @Override
    public void propagateOwnerDeletion(
            String ownerUsername,
            PendingSandboxOwnerDeletionPort.Action action,
            Instant eraseAfter) {
        propagateOwnerDeletion(ownerUsername, action, eraseAfter, 0L);
    }

    private void postSignedLocationAction(String path, String tenantId, String ownerUsername, Instant eraseAfter, String description) {
        if (!link.linked()) {
            throw new Unavailable(Reason.UNREACHABLE, "No sandbox is linked");
        }
        var body = json.createObjectNode()
                .put("tenantId", tenantId)
                .put("ownerUsername", ownerUsername);
        if (eraseAfter != null) {
            body.put("eraseAfter", eraseAfter.toString());
        }
        postSignedJson(path, json.writeValueAsBytes(body), description);
    }

    private void postSignedJson(String path, byte[] content, String description) {
        postSignedJsonForBody(path, content, description);
    }

    private String postSignedJsonForBody(String path, byte[] content, String description) {
        HttpResponse<String> response;
        try {
            response = http.send(HttpRequest.newBuilder(URI.create(link.internalUrl() + path))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .header(SIGNATURE, LinkSignature.header(link.secret(), Instant.now(), content))
                    .header(VERSION, version)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(content))
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable(Reason.UNREACHABLE, "Interrupted while " + description, e);
        } catch (Exception e) {
            throw new Unavailable(Reason.UNREACHABLE, "The sandbox could not be reached: " + e.getMessage(), e);
        }
        if (response.statusCode() / 100 != 2) {
            String reason = response.body() == null ? "" : response.body();
            Reason mapped = Reason.UNREACHABLE;
            if (response.statusCode() == 409) {
                mapped = reason.contains("location_absent") ? Reason.LOCATION_ABSENT : Reason.OTHER_VERSION;
            }
            throw new Unavailable(mapped,
                    "The sandbox answered " + response.statusCode() + ": "
                            + reason.substring(0, Math.min(300, reason.length())));
        }
        return response.body();
    }

    private Unavailable mapSandboxError(int statusCode) {
        return switch (statusCode) {
            case 400 -> new Unavailable(Reason.REFUSED, "Bad request to sandbox");
            case 401 -> new Unavailable(Reason.REFUSED, "Not signed by production");
            case 403 -> new Unavailable(Reason.REFUSED, "You do not own this location in the sandbox");
            case 404 -> new Unavailable(Reason.NOTHING_TO_PROMOTE, "Location not found in the sandbox");
            case 409 -> new Unavailable(Reason.OTHER_VERSION, "The sandbox runs a different version of FastBite");
            case 422 -> new Unavailable(Reason.NOTHING_TO_PROMOTE, "The sandbox location has no products to promote");
            default -> new Unavailable(Reason.UNREACHABLE, "The sandbox answered " + statusCode);
        };
    }
}
