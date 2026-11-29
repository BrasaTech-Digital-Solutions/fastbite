package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.fiscal.FiscalProfileService;
import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.JobRunHistoryPort;
import es.brasatech.fastbite.application.platform.OwnerDeletionPort;
import es.brasatech.fastbite.application.platform.OwnerDeletionService;
import es.brasatech.fastbite.application.platform.PlatformAdminQueryPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.NifTrialPort;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationGate;
import es.brasatech.fastbite.application.verifactu.VerifactuAuthorizationService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.domain.fiscal.FiscalProfile;
import es.brasatech.fastbite.domain.tenant.AdminAuditEntry;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.JobRunRecord;
import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;
import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.domain.verifactu.VerifactuAuthorization;
import es.brasatech.fastbite.service.AdminQueueService;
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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Unified FastBite platform administration console ({@code /owner/platform/**}).
 * Strictly restricted to configured platform admins; non-admins receive HTTP 404.
 */
@Controller
public class PlatformAdminController {

    public record OwnerRow(
            String username,
            String fullName,
            String email,
            boolean emailVerified,
            boolean active,
            int locationCount,
            String lastActivityFormatted,
            boolean pendingDelete,
            String eraseAfterFormatted,
            boolean canDelete) {
    }

    public record DirectoryLocationRow(
            String tenantId,
            String ownerUsername,
            String ownerEmail,
            String locationName,
            String nif,
            String stage,
            String createdAtFormatted,
            String lastActivityFormatted,
            boolean legalHold) {
    }

    public record JobRow(
            String jobName,
            String lastRunAtFormatted,
            String lastStatus,
            boolean failed,
            String lastSummary,
            String lastError,
            long durationMs) {
    }

    public record AuditRow(
            String createdAtFormatted,
            String adminUsername,
            String actionType,
            String targetOwner,
            String targetTenant,
            String summaryOld,
            String summaryNew,
            String reason) {
    }

    public record LinkStateView(
            boolean available,
            boolean exists,
            boolean hidden,
            boolean archived,
            String detailStage,
            String lastActivityFormatted) {
    }

    private final TenantLocationService locations;
    private final PlatformAdminQueryPort adminQuery;
    private final SubscriptionService subscriptions;
    private final FiscalProfileService fiscalProfiles;
    private final VerifactuAuthorizationGate verifactuGate;
    private final VerifactuAuthorizationService verifactuAuthorizations;
    private final AdminExceptionService adminExceptions;
    private final LocationLifecycleService locationLifecycle;
    private final NifTrialPort nifTrials;
    private final SandboxPruningService sandboxPruning;
    private final SandboxPruningStore sandboxPruningStore;
    private final JobRunHistoryPort jobRunHistory;
    private final AdminQueueService adminQueues;
    private final AdminAuditPort auditPort;
    private final OwnerDeletionPort ownerDeletionPort;
    private final OwnerDeletionService ownerDeletionService;
    private final SandboxLinkPort sandboxLink;
    private final TenantRoutingResolver routingResolver;
    private final PlatformEnvironment environment;
    private final PlatformLink link;
    private final PlatformAdmins admins;
    private final MessageSource messages;
    private final Clock clock;
    private final ZoneId ordersTimeZone;

    @Autowired
    public PlatformAdminController(
            TenantLocationService locations,
            @Autowired(required = false) PlatformAdminQueryPort adminQuery,
            @Autowired(required = false) SubscriptionService subscriptions,
            @Autowired(required = false) FiscalProfileService fiscalProfiles,
            @Autowired(required = false) VerifactuAuthorizationGate verifactuGate,
            @Autowired(required = false) VerifactuAuthorizationService verifactuAuthorizations,
            @Autowired(required = false) AdminExceptionService adminExceptions,
            @Autowired(required = false) LocationLifecycleService locationLifecycle,
            @Autowired(required = false) NifTrialPort nifTrials,
            @Autowired(required = false) SandboxPruningService sandboxPruning,
            @Autowired(required = false) SandboxPruningStore sandboxPruningStore,
            @Autowired(required = false) JobRunHistoryPort jobRunHistory,
            @Autowired(required = false) AdminQueueService adminQueues,
            @Autowired(required = false) AdminAuditPort auditPort,
            @Autowired(required = false) OwnerDeletionPort ownerDeletionPort,
            @Autowired(required = false) OwnerDeletionService ownerDeletionService,
            @Autowired(required = false) SandboxLinkPort sandboxLink,
            @Autowired(required = false) TenantRoutingResolver routingResolver,
            PlatformEnvironment environment,
            @Autowired(required = false) PlatformLink link,
            PlatformAdmins admins,
            MessageSource messages,
            @Autowired(required = false) Clock clock,
            @Value("${fastbite.orders.time-zone:Europe/Madrid}") String ordersTimeZone) {
        this.locations = Objects.requireNonNull(locations, "locations");
        this.adminQuery = adminQuery;
        this.subscriptions = subscriptions;
        this.fiscalProfiles = fiscalProfiles;
        this.verifactuGate = verifactuGate;
        this.verifactuAuthorizations = verifactuAuthorizations;
        this.adminExceptions = adminExceptions;
        this.locationLifecycle = locationLifecycle;
        this.nifTrials = nifTrials;
        this.sandboxPruning = sandboxPruning;
        this.sandboxPruningStore = sandboxPruningStore;
        this.jobRunHistory = jobRunHistory;
        this.adminQueues = adminQueues;
        this.auditPort = auditPort;
        this.ownerDeletionPort = ownerDeletionPort;
        this.ownerDeletionService = ownerDeletionService;
        this.sandboxLink = sandboxLink;
        this.routingResolver = routingResolver;
        this.environment = Objects.requireNonNull(environment, "environment");
        this.link = link;
        this.admins = Objects.requireNonNull(admins, "admins");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.ordersTimeZone = ZoneId.of(ordersTimeZone == null || ordersTimeZone.isBlank() ? "Europe/Madrid" : ordersTimeZone);
    }

    @GetMapping("/owner/platform")
    public String home(Authentication auth, Model model) {
        String admin = requirePlatformAdmin(auth);
        populateCommon(model, admin, "home");

        List<PlatformAdminQueryPort.OwnerSummary> owners = adminQuery == null ? List.of() : adminQuery.listAllOwners();
        List<TenantLocation> allLocations = locations.getAllLocations();
        Map<String, BillingAccount> billingByTenant = loadBillingMap(admin);
        Map<String, SandboxPruningState> pruningByTenant = loadPruningMap();

        int trialCount = 0;
        int paidCount = 0;
        int hiddenCount = 0;
        int closedOrArchivedCount = 0;
        int sandboxActiveCount = 0;
        int trialsEndingSoon = 0;
        int verifactuHolds = 0;
        Instant now = clock.instant();
        Instant sevenDays = now.plus(7, ChronoUnit.DAYS);

        for (TenantLocation loc : allLocations) {
            String stage = resolveStage(loc, billingByTenant.get(loc.tenantId()), pruningByTenant.get(loc.tenantId()));
            switch (stage) {
                case "trial" -> trialCount++;
                case "paid" -> paidCount++;
                case "hidden" -> hiddenCount++;
                case "archived", "closed" -> closedOrArchivedCount++;
                default -> sandboxActiveCount++;
            }
            if (environment.production()) {
                BillingAccount acc = billingByTenant.get(loc.tenantId());
                if (acc != null && acc.trialEndsAt() != null && !"active".equals(acc.status())
                        && acc.trialEndsAt().isAfter(now) && !acc.trialEndsAt().isAfter(sevenDays)) {
                    trialsEndingSoon++;
                }
                if (!loc.isClosed() && verifactuGate != null && verifactuGate.holdReason(loc.tenantId()).isPresent()) {
                    verifactuHolds++;
                }
            }
        }

        long pruningWouldDo = 0L;
        if (environment.sandbox() && sandboxPruning != null) {
            pruningWouldDo = sandboxPruning.listLocationViews(admin).stream()
                    .filter(v -> v.dryRunWouldAction() != null && v.dryRunWouldAction() != SandboxPruningAction.NONE)
                    .count();
        }

        long failedJobs = jobRunHistory == null ? 0L : jobRunHistory.countFailed();
        long queueBacklog = adminQueues == null ? 0L : adminQueues.totalBacklog();
        int activeExceptions = adminExceptions == null ? 0 : (int) adminExceptions.listAll(admin).stream()
                .filter(e -> e.isActive(now)).count();

        model.addAttribute("ownerCount", owners.size());
        model.addAttribute("totalLocations", allLocations.size());
        model.addAttribute("trialCount", trialCount);
        model.addAttribute("paidCount", paidCount);
        model.addAttribute("hiddenCount", hiddenCount);
        model.addAttribute("closedOrArchivedCount", closedOrArchivedCount);
        model.addAttribute("sandboxActiveCount", sandboxActiveCount);
        model.addAttribute("trialsEndingSoon", trialsEndingSoon);
        model.addAttribute("verifactuHolds", verifactuHolds);
        model.addAttribute("pruningWouldDo", pruningWouldDo);
        model.addAttribute("failedJobs", failedJobs);
        model.addAttribute("queueBacklog", queueBacklog);
        model.addAttribute("activeExceptions", activeExceptions);
        return "fastfood/owner/platform-home";
    }

    @GetMapping({"/owner/platform/directory", "/owner/platform/search"})
    public String directory(
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "ownerPage", required = false) Integer ownerPage,
            @RequestParam(name = "locationPage", required = false) Integer locationPage,
            Authentication auth,
            Model model) {
        String admin = requirePlatformAdmin(auth);
        populateCommon(model, admin, "directory");

        String cleanQuery = query == null ? "" : query.strip();
        String lowerQuery = cleanQuery.toLowerCase(Locale.ROOT);
        DateTimeFormatter fmt = formatter();

        List<PlatformAdminQueryPort.OwnerSummary> allOwners = adminQuery == null ? List.of() : adminQuery.listAllOwners();
        Map<String, PlatformAdminQueryPort.OwnerSummary> ownerByUsername = new LinkedHashMap<>();
        for (var o : allOwners) {
            ownerByUsername.put(o.username(), o);
        }

        List<TenantLocation> allLocations = locations.getAllLocations();
        Map<String, Integer> locCountByOwner = new LinkedHashMap<>();
        for (TenantLocation loc : allLocations) {
            locCountByOwner.merge(loc.ownerUsername(), 1, Integer::sum);
        }

        Map<String, PendingOwnerDeletion> pendingOwnerByUsername = new LinkedHashMap<>();
        if (ownerDeletionPort != null) {
            for (PendingOwnerDeletion p : ownerDeletionPort.listPending()) {
                pendingOwnerByUsername.put(p.ownerUsername(), p);
            }
        }

        Map<String, PlatformAdminQueryPort.LocationMetadata> metaByTenant =
                adminQuery == null ? Map.of() : adminQuery.locationMetadataByTenant();
        Map<String, String> nifByTenant = adminQuery == null ? Map.of() : adminQuery.nifByTenant();
        Map<String, BillingAccount> billingByTenant = loadBillingMap(admin);
        Map<String, SandboxPruningState> pruningByTenant = loadPruningMap();

        List<DirectoryLocationRow> matchedLocations = new ArrayList<>();
        for (TenantLocation loc : allLocations) {
            PlatformAdminQueryPort.OwnerSummary owner = ownerByUsername.get(loc.ownerUsername());
            String ownerEmail = owner == null ? null : owner.email();
            String nif = resolveNif(loc.tenantId(), nifByTenant);
            String locationName = resolveLocationName(loc);
            if (!lowerQuery.isEmpty() && !matchesLocationQuery(
                    loc.tenantId(), loc.ownerUsername(), ownerEmail, locationName, nif, loc.customDomain(), lowerQuery)) {
                continue;
            }
            PlatformAdminQueryPort.LocationMetadata meta = metaByTenant.get(loc.tenantId());
            String stage = resolveStage(loc, billingByTenant.get(loc.tenantId()), pruningByTenant.get(loc.tenantId()));
            boolean legalHold = adminExceptions != null && adminExceptions.isUnderLegalHold(loc.tenantId(), loc.ownerUsername());
            matchedLocations.add(new DirectoryLocationRow(
                    loc.tenantId(),
                    loc.ownerUsername(),
                    ownerEmail,
                    locationName,
                    nif,
                    stage,
                    formatInstant(meta == null ? null : meta.createdAt(), fmt),
                    formatInstant(meta == null ? null : meta.lastActivityAt(), fmt),
                    legalHold));
        }

        List<OwnerRow> matchedOwners = new ArrayList<>();
        for (PlatformAdminQueryPort.OwnerSummary o : allOwners) {
            boolean directMatch = lowerQuery.isEmpty()
                    || containsIgnoreCase(o.username(), lowerQuery)
                    || containsIgnoreCase(o.email(), lowerQuery)
                    || containsIgnoreCase(o.fullName(), lowerQuery);
            boolean hasMatchedLocation = !lowerQuery.isEmpty()
                    && matchedLocations.stream().anyMatch(l -> o.username().equals(l.ownerUsername()));
            if (!directMatch && !hasMatchedLocation) {
                continue;
            }
            PendingOwnerDeletion pending = pendingOwnerByUsername.get(o.username());
            boolean isPending = pending != null && pending.pending();
            matchedOwners.add(new OwnerRow(
                    o.username(),
                    o.fullName(),
                    o.email(),
                    o.emailVerified(),
                    o.active(),
                    locCountByOwner.getOrDefault(o.username(), 0),
                    formatInstant(o.lastActivityAt(), fmt),
                    isPending,
                    isPending ? formatInstant(pending.eraseAfter(), fmt) : null,
                    environment.production() && !admins.isAdmin(o.username()) && !isPending));
        }

        AdminConsoleSupport.PageSlice<DirectoryLocationRow> locationSlice =
                AdminConsoleSupport.paginate(matchedLocations, locationPage);
        AdminConsoleSupport.PageSlice<OwnerRow> ownerSlice =
                AdminConsoleSupport.paginate(matchedOwners, ownerPage);

        model.addAttribute("query", cleanQuery);
        model.addAttribute("locationPage", locationSlice);
        model.addAttribute("ownerPage", ownerSlice);
        return "fastfood/owner/platform-directory";
    }

    @GetMapping("/owner/platform/locations/{tenant}")
    public String locationDetail(
            @PathVariable String tenant,
            Authentication auth,
            Model model) {
        String admin = requirePlatformAdmin(auth);
        populateCommon(model, admin, "directory");

        TenantLocation loc = locations.getLocation(tenant)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        DateTimeFormatter fmt = formatter();
        Instant now = clock.instant();

        PlatformAdminQueryPort.OwnerSummary owner = adminQuery == null
                ? null
                : adminQuery.findOwner(loc.ownerUsername()).orElse(null);
        PlatformAdminQueryPort.LocationMetadata meta = adminQuery == null
                ? null
                : adminQuery.findLocationMetadata(loc.tenantId()).orElse(null);

        FiscalProfile fiscal = readFiscalProfile(loc.tenantId());
        String nif = fiscal != null && fiscal.taxId() != null && !fiscal.taxId().isBlank()
                ? fiscal.taxId().strip()
                : resolveNif(loc.tenantId(), adminQuery == null ? Map.of() : adminQuery.nifByTenant());
        String legalName = fiscal != null && fiscal.legalName() != null && !fiscal.legalName().isBlank()
                ? fiscal.legalName().strip()
                : null;

        BillingAccount billing = null;
        String billingStatusLabel = null;
        if (environment.production() && subscriptions != null) {
            billing = subscriptions.listAllAccounts(admin).stream()
                    .filter(a -> loc.tenantId().equals(a.tenantId()))
                    .findFirst()
                    .orElse(null);
            if (billing != null) {
                billingStatusLabel = OwnerWorkspaceController.localizedBillingStatus(
                        billing, LocaleContextHolder.getLocale(), messages, clock, ordersTimeZone.getId());
            }
        }

        SandboxPruningState pruningState = environment.sandbox() && sandboxPruningStore != null
                ? sandboxPruningStore.findState(loc.tenantId()).orElse(null)
                : null;

        String stage = resolveStage(loc, billing, pruningState);
        boolean opened = environment.production() && billing != null && billing.trialEndsAt() != null;

        String verifactuStatus = null;
        String verifactuHoldKey = null;
        if (environment.production()) {
            if (nif != null && verifactuAuthorizations != null) {
                verifactuStatus = verifactuAuthorizations.findCurrentForNif(nif)
                        .map(VerifactuAuthorization::status)
                        .map(Enum::name)
                        .orElse(null);
            }
            if (!loc.isClosed() && verifactuGate != null) {
                verifactuHoldKey = verifactuGate.holdReason(loc.tenantId())
                        .map(EnvironmentAdvice::holdReasonMessageKey)
                        .orElse(null);
            }
        }

        List<AdminException> activeExceptions = adminExceptions == null
                ? List.of()
                : adminExceptions.listAll(admin).stream()
                        .filter(e -> e.isActive(now))
                        .filter(e -> loc.tenantId().equalsIgnoreCase(e.targetId())
                                || loc.ownerUsername().equalsIgnoreCase(e.targetId())
                                || (nif != null && nif.equalsIgnoreCase(e.targetId())))
                        .toList();

        LinkStateView remoteLinkState = null;
        if (link != null && link.linkedProduction() && sandboxLink != null) {
            Optional<SandboxLinkPort.SandboxLocationStatus> remote =
                    sandboxLink.fetchSandboxLocationStatus(loc.tenantId(), loc.ownerUsername());
            remoteLinkState = remote
                    .map(s -> new LinkStateView(
                            true, s.exists(), s.hidden(), s.archived(),
                            s.pruningStage(), formatInstant(s.lastActivityAt(), fmt)))
                    .orElseGet(() -> new LinkStateView(false, false, false, false, null, null));
        } else if (link != null && link.linkedSandbox() && sandboxLink != null) {
            try {
                SandboxLinkPort.ProductionLocationStatus remote =
                        sandboxLink.fetchProductionLocationStatus(loc.tenantId(), loc.ownerUsername());
                String remoteStage = !remote.exists() ? "absent"
                        : (remote.closed() ? "closed" : (remote.pendingDelete() ? "hidden" : "active"));
                remoteLinkState = new LinkStateView(true, remote.exists(), remote.pendingDelete(), remote.closed(), remoteStage, null);
            } catch (RuntimeException e) {
                remoteLinkState = new LinkStateView(false, false, false, false, null, null);
            }
        }

        model.addAttribute("loc", loc);
        model.addAttribute("owner", owner);
        model.addAttribute("stage", stage);
        model.addAttribute("nif", nif);
        model.addAttribute("legalName", legalName);
        model.addAttribute("opened", opened);
        model.addAttribute("createdAtFormatted", formatInstant(meta == null ? null : meta.createdAt(), fmt));
        model.addAttribute("lastActivityFormatted", formatInstant(meta == null ? null : meta.lastActivityAt(), fmt));
        model.addAttribute("eraseAfterFormatted", formatInstant(loc.eraseAfter(), fmt));
        model.addAttribute("billing", billing);
        model.addAttribute("billingStatusLabel", billingStatusLabel);
        model.addAttribute("verifactuStatus", verifactuStatus);
        model.addAttribute("verifactuHoldKey", verifactuHoldKey);
        model.addAttribute("activeExceptions", activeExceptions);
        model.addAttribute("pruningState", pruningState);
        model.addAttribute("remoteLinkState", remoteLinkState);
        model.addAttribute("exceptionsEditUrl",
                "/owner/platform/exceptions?q=" + URLEncoder.encode(loc.tenantId(), StandardCharsets.UTF_8));
        return "fastfood/owner/platform-location";
    }

    @PostMapping("/owner/platform/locations/{tenant}/extend-trial")
    public String extendTrialFromLocation(
            @PathVariable String tenant,
            @RequestParam int days,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        if (!environment.production()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            TenantLocation loc = locations.getLocation(tenant).orElse(null);
            subscriptions.extendTenantTrial(tenant, admin, days);
            if (auditPort != null) {
                auditPort.record(
                        admin,
                        "TRIAL_EXTEND",
                        loc == null ? null : loc.ownerUsername(),
                        tenant,
                        "trial",
                        "+" + days + " days",
                        "Extended trial from location detail",
                        clock.instant());
            }
            flash.addFlashAttribute("notice", msg("workspace.flash.trial.extended", tenant, days));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", msg("workspace.flash.failed"));
        }
        return "redirect:/owner/platform/locations/" + URLEncoder.encode(tenant, StandardCharsets.UTF_8);
    }

    @PostMapping("/owner/platform/locations/{tenant}/delete-on-behalf")
    public String deleteOnBehalfFromLocation(
            @PathVariable String tenant,
            @RequestParam("reason") String reason,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            TenantLocation before = locations.getLocation(tenant).orElse(null);
            String lang = LocaleContextHolder.getLocale().getLanguage();
            LocationLifecycleService.OnBehalfResult result = locationLifecycle.deleteOnBehalf(admin, tenant, reason, lang);
            switch (result.outcome()) {
                case DELETED -> {
                    evictTenantRoutes(tenant, result.customDomain());
                    String deadline = formatInstant(result.eraseAfter(), formatter());
                    if (auditPort != null) {
                        auditPort.record(admin, "LOCATION_DELETE_ON_BEHALF",
                                before == null ? null : before.ownerUsername(), tenant,
                                "ACTIVE", "PENDING_DELETE until " + result.eraseAfter(), reason, clock.instant());
                    }
                    flash.addFlashAttribute("notice", msg("workspace.exceptions.flash.behalf.deleted", tenant, deadline == null ? "" : deadline));
                }
                case CLOSED -> {
                    evictTenantRoutes(tenant, result.customDomain());
                    if (auditPort != null) {
                        auditPort.record(admin, "LOCATION_CLOSE_ON_BEHALF",
                                before == null ? null : before.ownerUsername(), tenant,
                                "ACTIVE", "CLOSED", reason, clock.instant());
                    }
                    flash.addFlashAttribute("notice", msg("workspace.exceptions.flash.behalf.closed", tenant));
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
        return "redirect:/owner/platform/locations/" + URLEncoder.encode(tenant, StandardCharsets.UTF_8);
    }

    @PostMapping("/owner/platform/locations/{tenant}/undo-delete")
    public String undoDeleteFromLocation(
            @PathVariable String tenant,
            @RequestParam(name = "reason", required = false) String reason,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        TenantLocation loc = locations.getLocation(tenant)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        LocationLifecycleService.UndoResult result = locationLifecycle.undoDelete(loc.ownerUsername(), tenant);
        switch (result.outcome()) {
            case RESTORED -> {
                evictTenantRoutes(tenant, result.customDomain());
                if (auditPort != null) {
                    auditPort.record(admin, "LOCATION_UNDO_DELETE", loc.ownerUsername(), tenant,
                            "PENDING_DELETE", "ACTIVE",
                            reason == null || reason.isBlank() ? "Admin undo delete" : reason.strip(),
                            clock.instant());
                }
                flash.addFlashAttribute("notice", msg("admin.location.flash.restored", tenant));
            }
            case NOT_PENDING_DELETE -> flash.addFlashAttribute("error", msg("admin.location.flash.not_pending"));
            case UNDO_WINDOW_EXPIRED -> flash.addFlashAttribute("error", msg("admin.location.flash.undo_expired"));
            default -> flash.addFlashAttribute("error", msg("workspace.flash.failed"));
        }
        return "redirect:/owner/platform/locations/" + URLEncoder.encode(tenant, StandardCharsets.UTF_8);
    }

    @PostMapping("/owner/platform/owners/{username}/delete")
    public String deleteOwner(
            @PathVariable String username,
            @RequestParam("confirmUsername") String confirmUsername,
            @RequestParam("reason") String reason,
            @RequestParam(name = "q", required = false) String query,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        if (!environment.production()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (confirmUsername == null || !username.strip().equals(confirmUsername.strip())) {
            flash.addFlashAttribute("error", msg("admin.owner.delete.error.confirm_mismatch"));
            return redirectDirectory(query);
        }
        try {
            String lang = LocaleContextHolder.getLocale().getLanguage();
            OwnerDeletionService.RequestResult result = ownerDeletionService.requestDeletion(admin, username, reason, lang);
            switch (result.outcome()) {
                case SCHEDULED -> flash.addFlashAttribute("notice",
                        msg("admin.owner.delete.flash.scheduled", username, formatInstant(result.eraseAfter(), formatter())));
                case HAS_FISCAL_ACTIVITY -> flash.addFlashAttribute("error", msg("admin.owner.delete.error.fiscal"));
                case LEGAL_HOLD -> flash.addFlashAttribute("error", msg("admin.owner.delete.error.legal_hold"));
                case ORDERS_IN_PROGRESS -> flash.addFlashAttribute("error", msg("workspace.flash.location.orders_in_progress"));
                case ALREADY_PENDING -> flash.addFlashAttribute("error", msg("admin.owner.delete.error.already_pending"));
                case PROTECTED_OWNER -> flash.addFlashAttribute("error", msg("admin.owner.delete.error.protected"));
                case NOT_FOUND -> flash.addFlashAttribute("error", msg("admin.owner.delete.error.not_found"));
                case NOT_PRODUCTION -> throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return redirectDirectory(query);
    }

    @PostMapping("/owner/platform/owners/{username}/undo-delete")
    public String undoDeleteOwner(
            @PathVariable String username,
            @RequestParam(name = "reason", required = false) String reason,
            @RequestParam(name = "q", required = false) String query,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        if (!environment.production()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        OwnerDeletionService.UndoResult result = ownerDeletionService.undoDeletion(admin, username, reason);
        switch (result.outcome()) {
            case RESTORED -> flash.addFlashAttribute("notice", msg("admin.owner.delete.flash.restored", username));
            case NOT_PENDING -> flash.addFlashAttribute("error", msg("admin.owner.delete.error.not_pending"));
            case UNDO_WINDOW_EXPIRED -> flash.addFlashAttribute("error", msg("admin.owner.delete.error.undo_expired"));
            case NOT_PRODUCTION -> throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return redirectDirectory(query);
    }

    @GetMapping("/owner/platform/jobs")
    public String jobs(
            @RequestParam(name = "page", required = false) Integer page,
            Authentication auth,
            Model model) {
        String admin = requirePlatformAdmin(auth);
        populateCommon(model, admin, "jobs");

        DateTimeFormatter fmt = formatter();
        List<JobRunRecord> rawJobs = jobRunHistory == null ? List.of() : jobRunHistory.listAll();
        List<JobRow> rows = rawJobs.stream()
                .map(j -> new JobRow(
                        j.jobName(),
                        formatInstant(j.lastRunAt(), fmt),
                        j.lastStatus(),
                        j.failed(),
                        j.lastSummary(),
                        j.lastError(),
                        j.durationMs()))
                .toList();

        model.addAttribute("jobPage", AdminConsoleSupport.paginate(rows, page));
        model.addAttribute("queues", adminQueues == null ? List.of() : adminQueues.listQueues());
        return "fastfood/owner/platform-jobs";
    }

    @PostMapping("/owner/platform/jobs/retry/{queueId}")
    public String retryQueue(
            @PathVariable String queueId,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        if (adminQueues == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            AdminQueueService.RetryOutcome outcome = adminQueues.retryNow(queueId, admin);
            flash.addFlashAttribute("notice", msg("admin.jobs.flash.retried",
                    outcome.queueId(), outcome.beforeBacklog(), outcome.afterBacklog()));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/owner/platform/jobs";
    }

    @GetMapping("/owner/platform/audit")
    public String audit(
            @RequestParam(name = "admin", required = false) String adminFilter,
            @RequestParam(name = "owner", required = false) String ownerFilter,
            @RequestParam(name = "location", required = false) String locationFilter,
            @RequestParam(name = "page", required = false) Integer page,
            Authentication auth,
            Model model) {
        String admin = requirePlatformAdmin(auth);
        populateCommon(model, admin, "audit");

        DateTimeFormatter fmt = formatter();
        List<AdminAuditEntry> entries = auditPort == null
                ? List.of()
                : auditPort.listRecent(adminFilter, ownerFilter, locationFilter, 200);
        List<AuditRow> rows = entries.stream()
                .map(e -> new AuditRow(
                        formatInstant(e.createdAt(), fmt),
                        e.adminUsername(),
                        e.actionType(),
                        e.targetOwner(),
                        e.targetTenant(),
                        e.summaryOld(),
                        e.summaryNew(),
                        e.reason()))
                .toList();

        model.addAttribute("adminFilter", adminFilter == null ? "" : adminFilter.strip());
        model.addAttribute("ownerFilter", ownerFilter == null ? "" : ownerFilter.strip());
        model.addAttribute("locationFilter", locationFilter == null ? "" : locationFilter.strip());
        model.addAttribute("auditPage", AdminConsoleSupport.paginate(rows, page));
        return "fastfood/owner/platform-audit";
    }

    private void populateCommon(Model model, String admin, String activeNav) {
        List<TenantLocation> ownerLocations = locations.getLocationsByOwner(admin);
        model.addAttribute("ownerUsername", admin);
        model.addAttribute("locations", ownerLocations);
        model.addAttribute("selected", ownerLocations.isEmpty() ? null : ownerLocations.getFirst());
        model.addAttribute("view", "settings");
        AdminConsoleSupport.populateShellAttributes(model, activeNav, environment, link);
    }

    private Map<String, BillingAccount> loadBillingMap(String admin) {
        Map<String, BillingAccount> map = new LinkedHashMap<>();
        if (environment.production() && subscriptions != null) {
            for (BillingAccount acc : subscriptions.listAllAccounts(admin)) {
                map.put(acc.tenantId(), acc);
            }
        }
        return map;
    }

    private Map<String, SandboxPruningState> loadPruningMap() {
        if (environment.sandbox() && sandboxPruningStore != null) {
            return sandboxPruningStore.findAllStates();
        }
        return Map.of();
    }

    private String resolveStage(TenantLocation loc, BillingAccount billing, SandboxPruningState pruning) {
        if (loc.isPendingDelete()) {
            return "hidden";
        }
        if (loc.isClosed()) {
            return "closed";
        }
        if (environment.sandbox()) {
            if (pruning != null && pruning.lastStage() == SandboxPruningStage.ARCHIVED) {
                return "archived";
            }
            if (pruning != null && pruning.lastStage() == SandboxPruningStage.HIDDEN) {
                return "hidden";
            }
            return "sandbox";
        }
        if (billing != null) {
            if ("active".equals(billing.status())) {
                return "paid";
            }
            if (billing.trialEndsAt() != null) {
                return "trial";
            }
        }
        return "production";
    }

    private String resolveNif(String tenantId, Map<String, String> nifByTenant) {
        String fromMap = nifByTenant.get(tenantId);
        if (fromMap != null && !fromMap.isBlank()) {
            return fromMap.strip();
        }
        if (nifTrials != null) {
            return nifTrials.findNifForTenant(tenantId).orElse(null);
        }
        return null;
    }

    private String resolveLocationName(TenantLocation loc) {
        FiscalProfile fiscal = readFiscalProfile(loc.tenantId());
        if (fiscal != null && fiscal.legalName() != null && !fiscal.legalName().isBlank()) {
            return fiscal.legalName().strip();
        }
        return loc.customDomain();
    }

    private FiscalProfile readFiscalProfile(String tenantId) {
        if (fiscalProfiles == null) {
            return null;
        }
        try {
            return inTenant(tenantId, fiscalProfiles::get);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private <T> T inTenant(String tenantId, Supplier<T> work) {
        String previous = TenantContext.getCurrentTenant();
        try {
            TenantContext.setCurrentTenant(tenantId);
            return work.get();
        } finally {
            if (previous == null) {
                TenantContext.clear();
            } else {
                TenantContext.setCurrentTenant(previous);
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

    private static boolean matchesLocationQuery(
            String tenantId,
            String ownerUsername,
            String ownerEmail,
            String locationName,
            String nif,
            String customDomain,
            String lowerQuery) {
        return containsIgnoreCase(tenantId, lowerQuery)
                || containsIgnoreCase(ownerUsername, lowerQuery)
                || containsIgnoreCase(ownerEmail, lowerQuery)
                || containsIgnoreCase(locationName, lowerQuery)
                || containsIgnoreCase(nif, lowerQuery)
                || containsIgnoreCase(customDomain, lowerQuery);
    }

    private static boolean containsIgnoreCase(String value, String lowerQuery) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerQuery);
    }

    private DateTimeFormatter formatter() {
        return DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ordersTimeZone);
    }

    private static String formatInstant(Instant instant, DateTimeFormatter fmt) {
        return instant == null ? null : fmt.format(instant);
    }

    private static String redirectDirectory(String query) {
        if (query == null || query.isBlank()) {
            return "redirect:/owner/platform/directory";
        }
        return "redirect:/owner/platform/directory?q=" + URLEncoder.encode(query.strip(), StandardCharsets.UTF_8);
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
