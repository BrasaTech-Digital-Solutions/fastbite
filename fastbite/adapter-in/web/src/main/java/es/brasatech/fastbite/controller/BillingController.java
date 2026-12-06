package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import java.security.Principal;

/** Subscriptions and billing: production's alone when the environments are linked. */
@Controller
public class BillingController {
    private final SubscriptionService subscriptions;
    private final es.brasatech.fastbite.application.tenant.TenantLocationService locations;
    private final es.brasatech.fastbite.application.platform.PlatformEnvironment environment;
    private final es.brasatech.fastbite.application.platform.PlatformAdmins admins;
    @Autowired private MessageSource messages;
    @Autowired private Clock clock;
    @Autowired(required = false) private PlatformLink link;
    @Autowired(required = false) private AdminAuditPort auditPort;
    @Autowired(required = false) private es.brasatech.fastbite.application.billing.BrasatechInvoiceService brasatechInvoices;
    /** Plans as data (the admin console's "Planes"); without it the page offers Restaurant as before. */
    @Autowired(required = false) private es.brasatech.fastbite.application.tenant.SubscriptionPlanService plans;
    @Value("${fastbite.orders.time-zone:Europe/Madrid}") private String ordersTimeZone;
    public BillingController(SubscriptionService subscriptions,
            es.brasatech.fastbite.application.tenant.TenantLocationService locations,
            es.brasatech.fastbite.application.platform.PlatformEnvironment environment,
            es.brasatech.fastbite.application.platform.PlatformAdmins admins) {
        this.subscriptions = java.util.Objects.requireNonNull(subscriptions, "subscriptions");
        this.locations = java.util.Objects.requireNonNull(locations, "locations");
        this.environment = java.util.Objects.requireNonNull(environment, "environment");
        this.admins = java.util.Objects.requireNonNull(admins, "admins");
    }
    private String workspaceMessage(String key, Object... args) {
        return messages.getMessage(key, args, LocaleContextHolder.getLocale());
    }
    @es.brasatech.fastbite.config.ProductionOnly
    @GetMapping("/owner/billing/{tenant}")
    public String show(@PathVariable String tenant,
            @RequestParam(name = "checkout", required = false) String checkoutParam,
            Principal owner, Model model) {
        try {
            var account = subscriptions.account(tenant, owner.getName());
            if ("returned".equals(checkoutParam) && subscriptions.configured()
                    && account.checkoutId() != null && !account.checkoutId().startsWith("pending:")) {
                try {
                    subscriptions.refreshCheckout(account.checkoutId());
                    account = subscriptions.account(tenant, owner.getName());
                } catch (RuntimeException ignored) {
                    // Best-effort sync on return; webhook or manual Refresh status will confirm.
                }
            }
            var pendingNifTrial = account.trialNotStarted()
                    ? subscriptions.findNifTrialForTenant(tenant).orElse(null)
                    : null;
            model.addAttribute("billing", account);
            if (account.inPastDueGrace(clock.instant())) {
                // J65: orders stay open until this date, then pause.
                model.addAttribute("pastDueGraceEndsAt", java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
                        .withZone(java.time.ZoneId.of(ordersTimeZone)).format(account.pastDueGraceEndsAt()));
            }
            model.addAttribute("billingStatusLabel", OwnerWorkspaceController.localizedBillingStatus(account,
                    pendingNifTrial, LocaleContextHolder.getLocale(), messages, clock, ordersTimeZone));
            if (account.trialEndsAt() != null) {
                model.addAttribute("trialRemainingDays",
                        SubscriptionService.remainingTrialDays(account.trialEndsAt(), clock.instant()));
            } else if (pendingNifTrial != null) {
                model.addAttribute("trialRemainingDays",
                        SubscriptionService.remainingTrialDays(pendingNifTrial.trialEndsAt(), clock.instant()));
                model.addAttribute("pendingNifTrialEndsAt", pendingNifTrial.trialEndsAt());
            }
        }
        catch (IllegalArgumentException e) { throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND); }
        model.addAttribute("billingConfigured", subscriptions.configured());
        addPlans(tenant, model);
        // J52: Brasatech's invoices of this location, for its owner only
        model.addAttribute("brasatechInvoices", brasatechInvoices == null ? java.util.List.of()
                : brasatechInvoices.forOwner(tenant, owner.getName()));
        model.addAttribute("ownerUsername", owner.getName());
        model.addAttribute("locations", locations.getLocationsByOwner(owner.getName()));
        model.addAttribute("selected", locations.getLocation(tenant).orElseThrow());
        model.addAttribute("view", "settings");
        return "fastfood/owner/billing";
    }
    /**
     * The paid plans on offer (active, visible, base, per location) with their price text from data, and
     * the location's own plan line: the version it subscribed to, else its plan's current price.
     */
    private void addPlans(String tenant, Model model) {
        if (plans == null) return;
        var locale = LocaleContextHolder.getLocale();
        try {
            String locationPlan = locations.getLocation(tenant).map(l -> l.plan()).orElse(null);
            model.addAttribute("planOptions", PlanPriceText.options(plans, locationPlan, messages, locale));
            var price = plans.subscribedPrice(tenant).or(() -> plans.currentPrice(locationPlan));
            var plan = price.flatMap(p -> plans.plan(p.planCode()));
            if (price.isPresent() && plan.isPresent()) {
                model.addAttribute("planLine", workspaceMessage("workspace.billing.plan.line",
                        plan.get().name(locale.getLanguage()), PlanPriceText.format(price.get(), messages, locale)));
            }
        } catch (RuntimeException e) {
            // The page still shows the location's billing; the plans come back with the next read
            org.slf4j.LoggerFactory.getLogger(BillingController.class).warn("Plans could not be read for the billing page");
        }
    }
    /** The PDF of one of Brasatech's invoices of the location; 404 for anyone but its owner. */
    @es.brasatech.fastbite.config.ProductionOnly
    @GetMapping("/owner/billing/{tenant}/invoices/{invoiceId}.pdf")
    public org.springframework.http.ResponseEntity<byte[]> invoicePdf(@PathVariable String tenant,
            @PathVariable String invoiceId, Principal owner) {
        var document = brasatechInvoices == null || owner == null ? java.util.Optional.<es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments.Document>empty()
                : brasatechInvoices.ownerDocument(tenant, owner.getName(), invoiceId, LocaleContextHolder.getLocale().getLanguage());
        return document.map(BillingController::pdf)
                .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
    }

    static org.springframework.http.ResponseEntity<byte[]> pdf(es.brasatech.fastbite.application.billing.BrasatechInvoiceDocuments.Document document) {
        return org.springframework.http.ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.APPLICATION_PDF)
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.attachment().filename(document.fileName()).build().toString())
                .header(org.springframework.http.HttpHeaders.CACHE_CONTROL, "no-store")
                .body(document.pdf());
    }

    @es.brasatech.fastbite.config.ProductionOnly
    @PostMapping("/owner/billing/{tenant}/{action}")
    public String action(@PathVariable String tenant, @PathVariable String action,
            @RequestParam(name = "plan", required = false) String plan, Principal owner, RedirectAttributes flash) {
        requireBillingAccount(tenant, owner);
        try {
            return switch (action) {
                case "checkout" -> "redirect:" + (plan == null || plan.isBlank() ? subscriptions.checkout(tenant, owner.getName())
                        : subscriptions.checkout(tenant, owner.getName(), plan));
                case "portal" -> "redirect:" + subscriptions.portal(tenant, owner.getName());
                case "refresh" -> { subscriptions.refresh(tenant, owner.getName()); yield "redirect:/owner/billing/" + tenant; }
                case "resume" -> {
                    subscriptions.resumeSubscription(tenant, owner.getName());
                    flash.addFlashAttribute("notice", workspaceMessage("workspace.billing.resumed"));
                    yield "redirect:/owner/billing/" + tenant;
                }
                default -> throw new IllegalArgumentException("Unknown billing action.");
            };
        } catch (IllegalArgumentException | IllegalStateException e) {
            flash.addFlashAttribute("error", workspaceMessage(billingErrorKey(e)));
            return "redirect:/owner/billing/" + tenant;
        }
    }
    private String billingErrorKey(Exception error) {
        String detail = error.getMessage();
        if (detail == null) return "workspace.flash.failed";
        return switch (detail) {
            case "Subscription checkout is not available yet. Contact the platform operator." -> "workspace.billing.error.unconfigured";
            case "Activate a subscription before managing billing." -> "workspace.billing.error.activate";
            case "A subscription already exists. Use Manage billing to update it." -> "workspace.billing.error.exists";
            case "Your subscription is being confirmed. Refresh billing shortly." -> "workspace.billing.error.confirming";
            case "This checkout needs a billing review. Contact support before trying again." -> "workspace.billing.error.review";
            case "This location is closed and its contract has ended." -> "workspace.billing.error.closed";
            case "Cancel your active subscription before switching to the Free plan." -> "workspace.billing.error.cancel_first";
            case "No scheduled cancellation to resume." -> "workspace.billing.error.no_resume";
            case "Billing is temporarily unavailable. Please try again shortly." -> "workspace.billing.error.unavailable";
            case "This plan is not available.", "Invalid restaurant plan." -> "workspace.billing.error.plan";
            case SubscriptionService.SWITCH_PAID_PLAN -> "workspace.billing.error.switch_paid";
            default -> "workspace.flash.failed";
        };
    }
    @es.brasatech.fastbite.config.ProductionOnly
    @PostMapping("/owner/group-quote")
    public String groupQuote(@RequestParam String email, @RequestParam int locations, Principal owner, RedirectAttributes flash) {
        try { subscriptions.requestGroupQuote(owner.getName(), email, locations); flash.addFlashAttribute("notice", workspaceMessage("workspace.flash.quote.saved")); }
        catch (IllegalArgumentException e) { flash.addFlashAttribute("error", workspaceMessage("workspace.flash.quote.invalid")); }
        return "redirect:/owner/console?view=settings";
    }

    @es.brasatech.fastbite.config.ProductionOnly
    @PostMapping("/owner/billing/{tenant}/override-plan")
    public String overridePlan(@PathVariable String tenant, @RequestParam String plan, Principal owner, RedirectAttributes flash) {
        requireBillingAccount(tenant, owner);
        try {
            subscriptions.updateTenantPlan(tenant, owner != null ? owner.getName() : null, plan);
            flash.addFlashAttribute("notice", workspaceMessage("workspace.flash.plan.saved", tenant, plan));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", workspaceMessage(billingErrorKey(e)));
        }
        return "redirect:/owner/billing/" + tenant;
    }

    private void requireBillingAccount(String tenant, Principal owner) {
        try { subscriptions.account(tenant, owner == null ? null : owner.getName()); }
        catch (IllegalArgumentException e) { throw new es.brasatech.fastbite.domain.exception.ResourceNotFoundException(); }
    }

    @GetMapping("/owner/platform/trials")
    public String platformTrials(
            @RequestParam(name = "page", required = false) Integer page,
            org.springframework.security.core.Authentication auth,
            Model model) {
        String admin = requirePlatformAdmin(auth);
        var ownerLocations = locations.getLocationsByOwner(admin);
        model.addAttribute("ownerUsername", admin);
        model.addAttribute("locations", ownerLocations);
        model.addAttribute("selected", ownerLocations.isEmpty() ? null : ownerLocations.getFirst());
        model.addAttribute("view", "settings");
        AdminConsoleSupport.populateShellAttributes(model, "trials", environment, link);
        var accounts = subscriptions.listAllAccounts(admin);
        var pageSlice = AdminConsoleSupport.paginate(accounts, page);
        model.addAttribute("accounts", pageSlice.items());
        model.addAttribute("accountsPage", pageSlice);
        Map<String, String> trialLabels = new LinkedHashMap<>();
        for (var account : pageSlice.items()) trialLabels.put(account.tenantId(), OwnerWorkspaceController.localizedBillingStatus(
                account, LocaleContextHolder.getLocale(), messages, clock, ordersTimeZone));
        model.addAttribute("trialLabels", trialLabels);
        return "fastfood/owner/platform-trials";
    }

    @PostMapping("/owner/platform/trials/{tenant}/extend")
    public String extendTrial(@PathVariable String tenant, @RequestParam int days,
            org.springframework.security.core.Authentication auth, RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            var loc = locations.getLocation(tenant).orElse(null);
            subscriptions.extendTenantTrial(tenant, admin, days);
            if (auditPort != null) {
                auditPort.record(admin, "TRIAL_EXTEND", loc == null ? null : loc.ownerUsername(), tenant,
                        "trial", "+" + days + " days", "Extended trial", clock.instant());
            }
            flash.addFlashAttribute("notice", workspaceMessage("workspace.flash.trial.extended", tenant, days));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", workspaceMessage("workspace.flash.failed"));
        }
        return "redirect:/owner/platform/trials";
    }

    private String requirePlatformAdmin(org.springframework.security.core.Authentication auth) {
        if (!environment.production() || auth == null || !auth.isAuthenticated()
                || auth.getAuthorities().stream().noneMatch(a -> "ROLE_OWNER".equals(a.getAuthority()))
                || !admins.isAdmin(auth.getName())) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        return auth.getName();
    }
}
