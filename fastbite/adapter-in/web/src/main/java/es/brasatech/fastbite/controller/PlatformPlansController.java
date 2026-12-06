package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.SubscriptionPlanService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.tenant.PlanFeature;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import org.springframework.beans.factory.annotation.Autowired;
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

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * "Planes" in the admin console: subscription plans as data. Platform admins create plans, pick their
 * features from those the code knows, add price versions (FastBite creates each version's Stripe price)
 * and activate, deactivate or hide them. A new price is for new subscriptions only; existing ones keep
 * theirs. Every change is audited. Production only (the sandbox has no billing), platform admins only.
 */
@Controller
public class PlatformPlansController {

    private static final String BASE = "/owner/platform/plans";
    private final SubscriptionPlanService plans;
    private final TenantLocationService locations;
    private final PlatformEnvironment environment;
    private final PlatformAdmins admins;
    private final MessageSource messages;
    @Autowired(required = false) private PlatformLink link;

    public PlatformPlansController(SubscriptionPlanService plans, TenantLocationService locations,
            PlatformEnvironment environment, PlatformAdmins admins, MessageSource messages) {
        this.plans = plans;
        this.locations = locations;
        this.environment = environment;
        this.admins = admins;
        this.messages = messages;
    }

    @GetMapping(BASE)
    public String list(Authentication auth, Model model) {
        String admin = requirePlatformAdmin(auth);
        shell(admin, model);
        Locale locale = LocaleContextHolder.getLocale();
        var adminPlans = plans.adminPlans(admin);
        Map<String, PlanPrice> currentPriceObjects = new LinkedHashMap<>();
        for (var entry : adminPlans) {
            entry.prices().stream().filter(SubscriptionPlanService.PriceRow::current).findFirst()
                    .ifPresent(row -> currentPriceObjects.put(entry.plan().code(), row.price()));
        }
        model.addAttribute("plans", adminPlans);
        model.addAttribute("currentPrices", PlanPriceText.currentTexts(plans, messages, locale));
        model.addAttribute("currentPriceObjects", currentPriceObjects);
        model.addAttribute("allFeatures", List.of(PlanFeature.values()));
        model.addAttribute("language", locale.getLanguage());
        return "fastfood/owner/platform-plans";
    }

    @GetMapping(BASE + "/{code}")
    public String detail(@PathVariable String code, Authentication auth, Model model) {
        String admin = requirePlatformAdmin(auth);
        var plan = plans.adminPlan(admin, code).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        shell(admin, model);
        Locale locale = LocaleContextHolder.getLocale();
        model.addAttribute("entry", plan);
        model.addAttribute("stripeMode", plans.stripeMode().orElse(null));
        model.addAttribute("priceTexts", PlanPriceText.texts(plan.prices().stream().map(SubscriptionPlanService.PriceRow::price).toList(),
                messages, locale));
        model.addAttribute("allFeatures", List.of(PlanFeature.values()));
        model.addAttribute("language", locale.getLanguage());
        return "fastfood/owner/platform-plan";
    }

    @PostMapping(BASE)
    public String create(@RequestParam String code, @RequestParam String nameEs,
            @RequestParam(required = false) String nameEn, @RequestParam(required = false) String namePt,
            @RequestParam(defaultValue = "30") int trialDays, @RequestParam(defaultValue = "100") int sortOrder,
            @RequestParam(name = "feature", required = false) List<String> features,
            Authentication auth, RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            var plan = plans.createPlan(admin, new SubscriptionPlanService.NewPlan(code, nameEs, nameEn, namePt,
                    trialDays, sortOrder, features(features)));
            flash.addFlashAttribute("notice", message("admin.plans.created", plan.code()));
            return "redirect:" + BASE + "/" + plan.code();
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", message("admin.plans.error.create"));
            return "redirect:" + BASE;
        }
    }

    @PostMapping(BASE + "/{code}/prices")
    public String addPrice(@PathVariable String code, @RequestParam String amount, @RequestParam String interval,
            @RequestParam String taxBehavior, Authentication auth, RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            var result = plans.addPrice(admin, code, cents(amount), interval, taxBehavior);
            if (result.stripeError() == null) {
                String createdPriceId = plans.stripeMode().map(result.price()::stripePriceId).orElse(null);
                flash.addFlashAttribute("notice", message("admin.plans.price.added", result.price().version(),
                        createdPriceId != null ? createdPriceId : result.price().lookupKey()));
            } else {
                flash.addFlashAttribute("error", message("admin.plans.price.added.pending", result.price().version()));
            }
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", message("admin.plans.error.price"));
        }
        return "redirect:" + BASE + "/" + code;
    }

    @PostMapping(BASE + "/{code}/prices/{priceId}/active")
    public String priceActive(@PathVariable String code, @PathVariable String priceId, @RequestParam boolean active,
            Authentication auth, RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            plans.setPriceActive(admin, priceId, active);
            flash.addFlashAttribute("notice", message(active ? "admin.plans.price.activated" : "admin.plans.price.deactivated"));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", message("admin.plans.error.generic"));
        }
        return "redirect:" + BASE + "/" + code;
    }

    @PostMapping(BASE + "/{code}/prices/{priceId}/stripe")
    public String ensureStripe(@PathVariable String code, @PathVariable String priceId, Authentication auth,
            RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            PlanPrice price = plans.ensureStripe(admin, priceId);
            String ensuredPriceId = plans.stripeMode().map(price::stripePriceId).orElse(price.lookupKey());
            flash.addFlashAttribute("notice", message("admin.plans.price.stripe", price.version(), ensuredPriceId));
        } catch (IllegalArgumentException | IllegalStateException e) {
            flash.addFlashAttribute("error", message("admin.plans.error.stripe"));
        }
        return "redirect:" + BASE + "/" + code;
    }

    @PostMapping(BASE + "/{code}/flags")
    public String flags(@PathVariable String code, @RequestParam boolean active, @RequestParam boolean hidden,
            Authentication auth, RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            plans.setPlanFlags(admin, code, active, hidden);
            flash.addFlashAttribute("notice", message("admin.plans.saved"));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", message("admin.plans.error.generic"));
        }
        return "redirect:" + BASE + "/" + code;
    }

    @PostMapping(BASE + "/{code}/features")
    public String features(@PathVariable String code,
            @RequestParam(name = "feature", required = false) List<String> features,
            Authentication auth, RedirectAttributes flash) {
        String admin = requirePlatformAdmin(auth);
        try {
            plans.setFeatures(admin, code, features(features));
            flash.addFlashAttribute("notice", message("admin.plans.saved"));
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("error", message("admin.plans.error.generic"));
        }
        return "redirect:" + BASE + "/" + code;
    }

    /** Euros as typed ("49", "49.90" or "49,90") in cents; more than two decimals is refused. */
    static long cents(String amount) {
        String clean = amount == null ? "" : amount.strip().replace(',', '.');
        if (!clean.matches("\\d{1,6}(\\.\\d{1,2})?")) throw new IllegalArgumentException("Invalid amount.");
        return new BigDecimal(clean).movePointRight(2).longValueExact();
    }

    private static Set<PlanFeature> features(List<String> names) {
        Set<PlanFeature> features = EnumSet.noneOf(PlanFeature.class);
        if (names != null) {
            for (String name : names) {
                try {
                    features.add(PlanFeature.valueOf(name));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("Unknown feature.");
                }
            }
        }
        return features;
    }

    private void shell(String admin, Model model) {
        var ownerLocations = locations.getLocationsByOwner(admin);
        model.addAttribute("ownerUsername", admin);
        model.addAttribute("locations", ownerLocations);
        model.addAttribute("selected", ownerLocations.isEmpty() ? null : ownerLocations.getFirst());
        model.addAttribute("view", "settings");
        AdminConsoleSupport.populateShellAttributes(model, "plans", environment, link);
    }

    private String message(String key, Object... args) {
        return messages.getMessage(key, args, LocaleContextHolder.getLocale());
    }

    private String requirePlatformAdmin(Authentication auth) {
        // Like every admin page: 404, not 403, so the console is not advertised to other owners
        if (!environment.production() || auth == null || !auth.isAuthenticated()
                || auth.getAuthorities().stream().noneMatch(a -> "ROLE_OWNER".equals(a.getAuthority()))
                || !admins.isAdmin(auth.getName())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return auth.getName();
    }
}
