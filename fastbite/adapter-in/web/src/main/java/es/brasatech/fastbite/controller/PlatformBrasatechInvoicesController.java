package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.billing.BrasatechInvoiceService;
import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.time.Clock;

/**
 * "Facturas Brasatech" in the admin console (J52): Brasatech's own invoices with their AEAT state
 * and PDF, and the paid Stripe invoices that matched no location, which an admin assigns to one
 * (audited) to issue their invoice. Production only, platform admins only.
 */
@Controller
public class PlatformBrasatechInvoicesController {

    private final BrasatechInvoiceService invoices;
    private final TenantLocationService locations;
    private final PlatformEnvironment environment;
    private final PlatformAdmins admins;
    private final MessageSource messages;
    private final Clock clock;
    @Autowired(required = false) private PlatformLink link;
    @Autowired(required = false) private AdminAuditPort auditPort;

    public PlatformBrasatechInvoicesController(BrasatechInvoiceService invoices, TenantLocationService locations,
            PlatformEnvironment environment, PlatformAdmins admins, MessageSource messages, Clock clock) {
        this.invoices = invoices;
        this.locations = locations;
        this.environment = environment;
        this.admins = admins;
        this.messages = messages;
        this.clock = clock;
    }

    @GetMapping("/owner/platform/invoices")
    public String list(@RequestParam(name = "page", required = false) Integer page, Authentication auth, Model model) {
        String admin = requirePlatformAdmin(auth);
        var ownerLocations = locations.getLocationsByOwner(admin);
        model.addAttribute("ownerUsername", admin);
        model.addAttribute("locations", ownerLocations);
        model.addAttribute("selected", ownerLocations.isEmpty() ? null : ownerLocations.getFirst());
        model.addAttribute("view", "settings");
        AdminConsoleSupport.populateShellAttributes(model, "invoices", environment, link);
        int total = invoices.count();
        var slice = AdminConsoleSupport.ofPage(java.util.List.of(), total, page);
        var rows = invoices.list((slice.page() - 1) * AdminConsoleSupport.PAGE_SIZE, AdminConsoleSupport.PAGE_SIZE);
        model.addAttribute("invoices", rows);
        model.addAttribute("invoicesPage", AdminConsoleSupport.ofPage(rows, total, page));
        model.addAttribute("unmatched", invoices.unmatched());
        model.addAttribute("chain", invoices.summary());
        model.addAttribute("testEnvironment", !invoices.settings().productionEnabled());
        model.addAttribute("holdReason", invoices.holdReason());
        return "fastfood/owner/platform-brasatech-invoices";
    }

    @GetMapping("/owner/platform/invoices/{invoiceId}.pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable String invoiceId, Authentication auth) {
        requirePlatformAdmin(auth);
        return invoices.adminDocument(invoiceId, LocaleContextHolder.getLocale().getLanguage())
                .map(BillingController::pdf)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PostMapping("/owner/platform/invoices/unmatched/{stripeInvoiceId}/assign")
    public String assign(@PathVariable String stripeInvoiceId, @RequestParam String tenant, Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        String target = tenant == null ? "" : tenant.strip().toLowerCase(java.util.Locale.ROOT);
        try {
            var invoice = invoices.assign(stripeInvoiceId, target, admin);
            if (auditPort != null) {
                auditPort.record(admin, "BRASATECH_INVOICE_ASSIGN", invoice.ownerUsername(), invoice.tenantId(),
                        "unmatched " + stripeInvoiceId, invoice.fullNumber(), "Assigned unmatched Stripe invoice",
                        clock.instant());
            }
            flash.addFlashAttribute("notice", message("admin.invoices.assigned", invoice.fullNumber(), invoice.tenantId()));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", message("admin.invoices.assign.unknown"));
        } catch (IllegalStateException e) {
            flash.addFlashAttribute("error", message("admin.invoices.assign.failed"));
        }
        return "redirect:/owner/platform/invoices";
    }

    private String message(String key, Object... args) {
        return messages.getMessage(key, args, LocaleContextHolder.getLocale());
    }

    private String requirePlatformAdmin(Authentication auth) {
        if (!environment.production() || auth == null || !auth.isAuthenticated()
                || auth.getAuthorities().stream().noneMatch(a -> "ROLE_OWNER".equals(a.getAuthority()))
                || !admins.isAdmin(auth.getName())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return auth.getName();
    }
}
