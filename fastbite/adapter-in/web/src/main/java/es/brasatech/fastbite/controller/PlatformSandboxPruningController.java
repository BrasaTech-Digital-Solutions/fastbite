package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;

/**
 * Sandbox-only platform-admin page for monitoring and configuring pruning of never-promoted
 * sandbox locations. Returns 404 in production (both linked and standalone) and for non-admins.
 */
@Controller
public class PlatformSandboxPruningController {

    public record LocationRow(
            String tenantId,
            String ownerUsername,
            String createdAtFormatted,
            String lastLoginAtFormatted,
            String stage,
            String nextAction,
            String nextActionAtFormatted,
            boolean legalHold,
            boolean pruningExempt,
            Integer customPruningDays,
            String exceptionsUrl,
            String dryRunWouldAction,
            String dryRunWouldAtFormatted,
            String archiveExpiresAtFormatted) {
    }

    public record AuditRow(
            String changedBy,
            String changedAtFormatted,
            String changesSummary) {
    }

    private final SandboxPruningService pruningService;
    private final TenantLocationService locations;
    private final PlatformEnvironment environment;
    private final PlatformAdmins admins;
    private final MessageSource messages;
    private final ZoneId ordersTimeZone;
    private PlatformLink link;
    private AdminAuditPort auditPort;

    @Autowired(required = false)
    public void setLink(PlatformLink link) {
        this.link = link;
    }

    @Autowired(required = false)
    public void setAuditPort(AdminAuditPort auditPort) {
        this.auditPort = auditPort;
    }

    @Autowired
    public PlatformSandboxPruningController(
            SandboxPruningService pruningService,
            TenantLocationService locations,
            PlatformEnvironment environment,
            PlatformAdmins admins,
            MessageSource messages,
            @Value("${fastbite.orders.time-zone:Europe/Madrid}") String ordersTimeZone) {
        this.pruningService = Objects.requireNonNull(pruningService, "pruningService");
        this.locations = Objects.requireNonNull(locations, "locations");
        this.environment = Objects.requireNonNull(environment, "environment");
        this.admins = Objects.requireNonNull(admins, "admins");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ordersTimeZone = ZoneId.of(ordersTimeZone == null || ordersTimeZone.isBlank() ? "Europe/Madrid" : ordersTimeZone);
    }

    @GetMapping("/owner/platform/sandbox-pruning")
    public String pruningPage(
            @RequestParam(name = "stage", required = false) String stageFilter,
            @RequestParam(name = "page", required = false) Integer page,
            Authentication auth,
            Model model) {
        String admin = requireSandboxPlatformAdmin(auth);
        List<TenantLocation> ownerLocations = locations.getLocationsByOwner(admin);
        model.addAttribute("ownerUsername", admin);
        model.addAttribute("locations", ownerLocations);
        model.addAttribute("selected", ownerLocations.isEmpty() ? null : ownerLocations.getFirst());
        model.addAttribute("view", "settings");
        AdminConsoleSupport.populateShellAttributes(model, "pruning", environment, link);

        SandboxPruningStage parsedFilter = parseStage(stageFilter);
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ordersTimeZone);

        SandboxPruningSettings settings = pruningService.getSettings(admin);
        List<SandboxPruningService.LocationView> allViews = pruningService.listLocationViews(admin);
        List<LocationRow> rows = allViews.stream()
                .filter(v -> parsedFilter == null || v.stage() == parsedFilter)
                .map(v -> toRow(v, fmt))
                .toList();

        List<AuditRow> auditRows = pruningService.listAudit(admin, 30).stream()
                .map(a -> toAuditRow(a, fmt))
                .toList();

        var rowSlice = AdminConsoleSupport.paginate(rows, page);
        model.addAttribute("settings", settings);
        model.addAttribute("liveAllowed", pruningService.isLiveAllowed());
        model.addAttribute("stageFilter", parsedFilter == null ? "" : parsedFilter.name());
        model.addAttribute("stages", SandboxPruningStage.values());
        model.addAttribute("pruningLocations", rowSlice.items());
        model.addAttribute("pruningLocationsPage", rowSlice);
        model.addAttribute("totalLocationCount", allViews.size());
        model.addAttribute("auditRows", auditRows);
        return "fastfood/owner/platform-sandbox-pruning";
    }

    @PostMapping("/owner/platform/sandbox-pruning/settings")
    public String updateSettings(
            @RequestParam(name = "dryRun", required = false) Boolean dryRun,
            @RequestParam(name = "confirmLive", defaultValue = "false") boolean confirmLive,
            @RequestParam(name = "idleWarnDays") int idleWarnDays,
            @RequestParam(name = "idleHideDays") int idleHideDays,
            @RequestParam(name = "promoteWarn1Days") int promoteWarn1Days,
            @RequestParam(name = "promoteWarn2Days") int promoteWarn2Days,
            @RequestParam(name = "promoteDeadlineDays") int promoteDeadlineDays,
            @RequestParam(name = "promoteHideGraceDays") int promoteHideGraceDays,
            @RequestParam(name = "undoGraceDays", defaultValue = "7") int undoGraceDays,
            @RequestParam(name = "liveIdleDays", defaultValue = "30") int liveIdleDays,
            @RequestParam(name = "archiveRetentionMonths", defaultValue = "12") int archiveRetentionMonths,
            Authentication auth,
            RedirectAttributes flash) {
        String admin = requireSandboxPlatformAdmin(auth);
        try {
            pruningService.updateSettings(
                    dryRun,
                    confirmLive,
                    idleWarnDays,
                    idleHideDays,
                    promoteWarn1Days,
                    promoteWarn2Days,
                    promoteDeadlineDays,
                    promoteHideGraceDays,
                    undoGraceDays,
                    liveIdleDays,
                    archiveRetentionMonths,
                    admin);
            if (auditPort != null) {
                auditPort.record(admin, "SANDBOX_PRUNING_SETTINGS", null, "sandbox-pruning",
                        "settings", "dryRun=" + Boolean.TRUE.equals(dryRun) + ", idleHide=" + idleHideDays + "d",
                        "Updated sandbox pruning settings", Instant.now());
            }
            flash.addFlashAttribute("notice", msg("workspace.pruning.flash.saved"));
        } catch (LocalizedRejection e) {
            flash.addFlashAttribute("error", msg(e.key(), e.args()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            flash.addFlashAttribute("error", msg("workspace.pruning.error.invalid"));
        }
        return "redirect:/owner/platform/sandbox-pruning";
    }

    private LocationRow toRow(SandboxPruningService.LocationView v, DateTimeFormatter fmt) {
        String encoded = URLEncoder.encode(v.tenantId(), StandardCharsets.UTF_8);
        return new LocationRow(
                v.tenantId(),
                v.ownerUsername(),
                formatInstant(v.createdAt(), fmt),
                formatInstant(v.lastLoginAt(), fmt),
                v.stage() == null ? SandboxPruningStage.ACTIVE.name() : v.stage().name(),
                v.nextAction() == null ? SandboxPruningAction.NONE.name() : v.nextAction().name(),
                formatInstant(v.nextActionAt(), fmt),
                v.legalHold(),
                v.pruningExempt(),
                v.customPruningDays(),
                "/owner/platform/exceptions?q=" + encoded,
                v.dryRunWouldAction() == null ? null : v.dryRunWouldAction().name(),
                formatInstant(v.dryRunWouldAt(), fmt),
                formatInstant(v.archiveExpiresAt(), fmt));
    }

    private AuditRow toAuditRow(SandboxPruningSettingsAudit a, DateTimeFormatter fmt) {
        return new AuditRow(
                a.changedBy(),
                formatInstant(a.changedAt(), fmt),
                a.changesSummary());
    }

    private static String formatInstant(Instant instant, DateTimeFormatter fmt) {
        return instant == null ? null : fmt.format(instant);
    }

    private static SandboxPruningStage parseStage(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return SandboxPruningStage.valueOf(value.strip());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private String msg(String key, Object... args) {
        return messages.getMessage(key, args, LocaleContextHolder.getLocale());
    }

    private String requireSandboxPlatformAdmin(Authentication auth) {
        if (!environment.sandbox()
                || auth == null
                || !auth.isAuthenticated()
                || auth.getAuthorities().stream().noneMatch(a -> "ROLE_OWNER".equals(a.getAuthority()))
                || !admins.isAdmin(auth.getName())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return auth.getName();
    }
}
