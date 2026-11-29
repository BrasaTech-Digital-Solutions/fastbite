package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.NifTrialPort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Platform-admin management page for per-location, per-owner, and per-NIF exceptions:
 * legal holds, pruning exemptions, custom undo/name-hold windows, NIF trial resets/grants,
 * and delete/close on an owner's behalf.
 */
@Controller
public class PlatformExceptionsController {

    public record LocationTargetRow(
            String tenantId,
            String ownerUsername,
            String nif,
            boolean closed,
            boolean pendingDelete,
            boolean legalHold,
            boolean pruningExempt,
            int effectiveUndoDays,
            int effectiveNameHoldDays,
            String trialEndsAtFormatted) {
    }

    public record ExceptionRow(
            UUID id,
            String type,
            String targetType,
            String targetId,
            Integer intValue,
            String reason,
            String createdBy,
            String createdAtFormatted,
            String expiresAtFormatted,
            String removedBy,
            String removedAtFormatted,
            boolean active,
            boolean removable) {
    }

    private final AdminExceptionService adminExceptions;
    private final LocationLifecycleService locationLifecycle;
    private final TenantLocationService locations;
    private final NifTrialPort nifTrials;
    private final PlatformEnvironment environment;
    private final PlatformLink link;
    private final PlatformAdmins admins;
    private final TenantRoutingResolver routingResolver;
    private final MessageSource messages;
    private final Clock clock;
    private final ZoneId ordersTimeZone;
    private AdminAuditPort auditPort;

    @Autowired(required = false)
    public void setAuditPort(AdminAuditPort auditPort) {
        this.auditPort = auditPort;
    }

    @Autowired
    public PlatformExceptionsController(
            AdminExceptionService adminExceptions,
            LocationLifecycleService locationLifecycle,
            TenantLocationService locations,
            @Autowired(required = false) NifTrialPort nifTrials,
            PlatformEnvironment environment,
            @Autowired(required = false) PlatformLink link,
            PlatformAdmins admins,
            @Autowired(required = false) TenantRoutingResolver routingResolver,
            MessageSource messages,
            @Autowired(required = false) Clock clock,
            @Value("${fastbite.orders.time-zone:Europe/Madrid}") String ordersTimeZone) {
        this.adminExceptions = Objects.requireNonNull(adminExceptions, "adminExceptions");
        this.locationLifecycle = Objects.requireNonNull(locationLifecycle, "locationLifecycle");
        this.locations = Objects.requireNonNull(locations, "locations");
        this.nifTrials = nifTrials;
        this.environment = Objects.requireNonNull(environment, "environment");
        this.link = link;
        this.admins = Objects.requireNonNull(admins, "admins");
        this.routingResolver = routingResolver;
        this.messages = Objects.requireNonNull(messages, "messages");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.ordersTimeZone = ZoneId.of(ordersTimeZone == null || ordersTimeZone.isBlank() ? "Europe/Madrid" : ordersTimeZone);
    }

    @GetMapping("/owner/platform/exceptions")
    public String exceptionsPage(
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "locPage", required = false) Integer locPage,
            @RequestParam(name = "exPage", required = false) Integer exPage,
            Authentication auth,
            Model model) {
        String admin = requirePlatformAdmin(auth);
        List<TenantLocation> ownerLocations = locations.getLocationsByOwner(admin);
        model.addAttribute("ownerUsername", admin);
        model.addAttribute("locations", ownerLocations);
        model.addAttribute("selected", ownerLocations.isEmpty() ? null : ownerLocations.getFirst());
        model.addAttribute("view", "settings");
        AdminConsoleSupport.populateShellAttributes(model, "exceptions", environment, link);

        String cleanQuery = query == null ? "" : query.strip();
        String lowerQuery = cleanQuery.toLowerCase(Locale.ROOT);
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ordersTimeZone);

        List<LocationTargetRow> matchedLocations = new ArrayList<>();
        for (TenantLocation loc : locations.getAllLocations()) {
            String nif = nifTrials != null ? nifTrials.findNifForTenant(loc.tenantId()).orElse(null) : null;
            if (!lowerQuery.isEmpty() && !matchesQuery(loc.tenantId(), loc.ownerUsername(), nif, lowerQuery)) {
                continue;
            }
            String trialEndText = null;
            if (nif != null && nifTrials != null) {
                trialEndText = nifTrials.findByNif(nif)
                        .map(t -> fmt.format(t.trialEndsAt()))
                        .orElse(null);
            }
            matchedLocations.add(new LocationTargetRow(
                    loc.tenantId(),
                    loc.ownerUsername(),
                    nif,
                    loc.isClosed(),
                    loc.isPendingDelete(),
                    adminExceptions.isUnderLegalHold(loc.tenantId(), loc.ownerUsername()),
                    adminExceptions.isPruningExempt(loc.tenantId(), loc.ownerUsername()),
                    locationLifecycle.effectiveUndoDays(loc.tenantId()),
                    locationLifecycle.effectiveNameHoldDays(loc.tenantId()),
                    trialEndText));
        }

        Instant now = clock.instant();
        List<AdminException> allExceptions = adminExceptions.listAll(admin);
        List<ExceptionRow> activeRows = new ArrayList<>();
        List<ExceptionRow> historyRows = new ArrayList<>();
        for (AdminException ex : allExceptions) {
            boolean active = ex.isActive(now);
            ExceptionRow row = new ExceptionRow(
                    ex.id(),
                    ex.type().name(),
                    ex.targetType().name(),
                    ex.targetId(),
                    ex.intValue(),
                    ex.reason(),
                    ex.createdBy(),
                    fmt.format(ex.createdAt()),
                    ex.expiresAt() != null ? fmt.format(ex.expiresAt()) : null,
                    ex.removedBy(),
                    ex.removedAt() != null ? fmt.format(ex.removedAt()) : null,
                    active,
                    active && !ex.type().isAuditOnly());
            if (active) {
                activeRows.add(row);
            }
            historyRows.add(row);
        }

        var matchedPage = AdminConsoleSupport.paginate(matchedLocations, locPage);
        var historyPage = AdminConsoleSupport.paginate(historyRows, exPage);
        model.addAttribute("query", cleanQuery);
        model.addAttribute("matchedLocations", matchedPage.items());
        model.addAttribute("matchedLocationsPage", matchedPage);
        model.addAttribute("activeExceptions", activeRows);
        model.addAttribute("historyExceptions", historyPage.items());
        model.addAttribute("historyExceptionsPage", historyPage);
        model.addAttribute("defaultUndoDays", locationLifecycle.undoDays());
        model.addAttribute("defaultNameHoldDays", locationLifecycle.nameHoldDays());
        model.addAttribute("isProduction", environment.production());
        boolean linkedProd = link != null && link.linkedProduction();
        model.addAttribute("linkedProduction", linkedProd);
        String sandboxExceptionsUrl = null;
        if (linkedProd && link.url() != null && !link.url().isBlank()) {
            sandboxExceptionsUrl = link.url() + "/owner/platform/exceptions"
                    + (cleanQuery.isEmpty() ? "" : "?q=" + URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8));
        }
        model.addAttribute("sandboxExceptionsUrl", sandboxExceptionsUrl);
        return "fastfood/owner/platform-exceptions";
    }

    @PostMapping("/owner/platform/exceptions/create")
    public String createException(
            @RequestParam("type") String typeRaw,
            @RequestParam("targetType") String targetTypeRaw,
            @RequestParam("targetId") String targetId,
            @RequestParam(name = "days", required = false) Integer days,
            @RequestParam(name = "expiresAt", required = false) String expiresAtRaw,
            @RequestParam("reason") String reason,
            @RequestParam(name = "q", required = false) String query,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        if (link != null && link.linkedSandbox()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Admin exceptions are managed in production and mirrored to the sandbox.");
        }
        try {
            AdminExceptionType type = AdminExceptionType.valueOf(typeRaw.strip().toUpperCase(Locale.ROOT));
            AdminExceptionTargetType targetType = AdminExceptionTargetType.valueOf(targetTypeRaw.strip().toUpperCase(Locale.ROOT));
            Instant expiresAt = parseExpiry(expiresAtRaw);
            AdminException created = adminExceptions.createException(type, targetType, targetId, days, reason, expiresAt, admin);
            if (auditPort != null) {
                auditPort.record(admin, "EXCEPTION_CREATE",
                        targetType == AdminExceptionTargetType.OWNER ? created.targetId() : null,
                        targetType == AdminExceptionTargetType.LOCATION ? created.targetId() : null,
                        "none", created.type().name() + (days != null ? " (" + days + "d)" : ""), reason, clock.instant());
            }
            flash.addFlashAttribute("notice", msg("workspace.exceptions.flash.created", created.type().name(), created.targetId()));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return redirectToPage(query);
    }

    @PostMapping("/owner/platform/exceptions/{id}/remove")
    public String removeException(
            @PathVariable UUID id,
            @RequestParam(name = "q", required = false) String query,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        if (link != null && link.linkedSandbox()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Admin exceptions are managed in production and mirrored to the sandbox.");
        }
        try {
            AdminException removed = adminExceptions.removeException(id, admin);
            if (auditPort != null) {
                auditPort.record(admin, "EXCEPTION_REMOVE",
                        removed.targetType() == AdminExceptionTargetType.OWNER ? removed.targetId() : null,
                        removed.targetType() == AdminExceptionTargetType.LOCATION ? removed.targetId() : null,
                        removed.type().name() + " (active)", "removed", removed.reason(), clock.instant());
            }
            flash.addFlashAttribute("notice", msg("workspace.exceptions.flash.removed", removed.type().name(), removed.targetId()));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return redirectToPage(query);
    }

    @PostMapping("/owner/platform/exceptions/nif-trial")
    public String updateNifTrial(
            @RequestParam("action") String action,
            @RequestParam("nif") String nif,
            @RequestParam(name = "days", required = false) Integer days,
            @RequestParam("reason") String reason,
            @RequestParam(name = "q", required = false) String query,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        if (!environment.production()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            String cleanAction = action == null ? "" : action.strip().toUpperCase(Locale.ROOT);
            if ("RESET".equals(cleanAction)) {
                NifTrialPort.NifTrial updated = adminExceptions.resetNifTrial(nif, reason, admin);
                if (auditPort != null) {
                    auditPort.record(admin, "NIF_TRIAL_RESET", null, updated.nif(), "previous", "reset 30d", reason, clock.instant());
                }
                flash.addFlashAttribute("notice", msg("workspace.exceptions.flash.nif.reset", updated.nif()));
            } else if ("GRANT_DAYS".equals(cleanAction)) {
                if (days == null) {
                    throw new IllegalArgumentException("Days is required.");
                }
                NifTrialPort.NifTrial updated = adminExceptions.grantNifTrialDays(nif, days, reason, admin);
                if (auditPort != null) {
                    auditPort.record(admin, "NIF_TRIAL_GRANT", null, updated.nif(), "previous", "+" + days + "d", reason, clock.instant());
                }
                flash.addFlashAttribute("notice", msg("workspace.exceptions.flash.nif.granted", updated.nif(), days));
            } else {
                throw new IllegalArgumentException("Unsupported NIF trial action.");
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return redirectToPage(query);
    }

    @PostMapping("/owner/platform/exceptions/delete-on-behalf")
    public String deleteOnBehalf(
            @RequestParam("tenantId") String tenantId,
            @RequestParam("reason") String reason,
            @RequestParam(name = "q", required = false) String query,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            TenantLocation targetBefore = locations.getLocation(tenantId).orElse(null);
            String lang = LocaleContextHolder.getLocale().getLanguage();
            LocationLifecycleService.OnBehalfResult result = locationLifecycle.deleteOnBehalf(admin, tenantId, reason, lang);
            switch (result.outcome()) {
                case DELETED -> {
                    evictTenantRoutes(tenantId, result.customDomain());
                    String deadline = result.eraseAfter() != null
                            ? DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ordersTimeZone).format(result.eraseAfter())
                            : "";
                    if (auditPort != null) {
                        auditPort.record(admin, "LOCATION_DELETE_ON_BEHALF",
                                targetBefore == null ? null : targetBefore.ownerUsername(), tenantId,
                                "ACTIVE", "PENDING_DELETE until " + result.eraseAfter(), reason, clock.instant());
                    }
                    flash.addFlashAttribute("notice", msg("workspace.exceptions.flash.behalf.deleted", tenantId, deadline));
                }
                case CLOSED -> {
                    evictTenantRoutes(tenantId, result.customDomain());
                    if (auditPort != null) {
                        auditPort.record(admin, "LOCATION_CLOSE_ON_BEHALF",
                                targetBefore == null ? null : targetBefore.ownerUsername(), tenantId,
                                "ACTIVE", "CLOSED", reason, clock.instant());
                    }
                    flash.addFlashAttribute("notice", msg("workspace.exceptions.flash.behalf.closed", tenantId));
                }
                case LEGAL_HOLD -> flash.addFlashAttribute("error", msg("workspace.flash.location.legal_hold"));
                case ORDERS_IN_PROGRESS -> flash.addFlashAttribute("error", msg("workspace.flash.location.orders_in_progress"));
                case ALREADY_CLOSED -> flash.addFlashAttribute("error", msg("workspace.exceptions.flash.behalf.already_closed"));
                case ALREADY_PENDING_DELETE -> flash.addFlashAttribute("error", msg("workspace.exceptions.flash.behalf.already_pending"));
                case NOT_FOUND -> flash.addFlashAttribute("error", msg("workspace.exceptions.flash.behalf.not_found"));
                case PROTECTED_TENANT -> flash.addFlashAttribute("error", msg("workspace.exceptions.flash.behalf.protected"));
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return redirectToPage(query);
    }

    private Instant parseExpiry(String expiresAtRaw) {
        if (expiresAtRaw == null || expiresAtRaw.isBlank()) {
            return null;
        }
        String trimmed = expiresAtRaw.strip();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            try {
                LocalDate date = LocalDate.parse(trimmed);
                return date.plusDays(1).atStartOfDay(ordersTimeZone).toInstant();
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("Invalid expiry date format (use YYYY-MM-DD).");
            }
        }
    }

    private void evictTenantRoutes(String tenant, String customDomain) {
        if (routingResolver == null) {
            return;
        }
        routingResolver.evictTenant(tenant);
        if (customDomain != null && !customDomain.isBlank()) {
            routingResolver.evictCache(customDomain);
        }
    }

    private static boolean matchesQuery(String tenantId, String ownerUsername, String nif, String lowerQuery) {
        return (tenantId != null && tenantId.toLowerCase(Locale.ROOT).contains(lowerQuery))
                || (ownerUsername != null && ownerUsername.toLowerCase(Locale.ROOT).contains(lowerQuery))
                || (nif != null && nif.toLowerCase(Locale.ROOT).contains(lowerQuery));
    }

    private static String redirectToPage(String query) {
        if (query == null || query.isBlank()) {
            return "redirect:/owner/platform/exceptions";
        }
        return "redirect:/owner/platform/exceptions?q=" + URLEncoder.encode(query.strip(), StandardCharsets.UTF_8);
    }

    private String msg(String key, Object... args) {
        return messages.getMessage(key, args, LocaleContextHolder.getLocale());
    }

    private String requirePlatformAdmin(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()
                || auth.getAuthorities().stream().noneMatch(a -> "ROLE_OWNER".equals(a.getAuthority()))
                || !admins.isAdmin(auth.getName())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return auth.getName();
    }
}
