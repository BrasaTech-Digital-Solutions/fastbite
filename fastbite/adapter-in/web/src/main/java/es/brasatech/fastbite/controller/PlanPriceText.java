package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.tenant.SubscriptionPlanService;
import es.brasatech.fastbite.domain.tenant.PlanPrice;
import org.springframework.context.MessageSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A plan version's price as owners and admins read it, from its data: "49 € + IVA / mes" (tax
 * exclusive) or "49 € IVA incluido / mes" (tax inclusive), per month or per year.
 */
public final class PlanPriceText {

    /** A plan on the owner's billing page: its name in the owner's language and its current price. */
    public record PlanOption(String code, String name, String priceText, boolean current) { }

    private PlanPriceText() {
    }

    public static String format(PlanPrice price, MessageSource messages, Locale locale) {
        String key = "plans.price." + (price.taxInclusive() ? "inclusive" : "exclusive") + "."
                + (PlanPrice.YEAR.equals(price.interval()) ? "year" : "month");
        return messages.getMessage(key, new Object[]{amount(price.unitAmountCents(), locale)}, locale);
    }

    /** Whole euros without decimals (49); otherwise two, with the language's separator (49,90). */
    static String amount(long cents, Locale locale) {
        String euros = cents % 100 == 0 ? String.valueOf(cents / 100)
                : String.format(Locale.ROOT, "%d.%02d", cents / 100, Math.abs(cents % 100));
        return "en".equals(locale.getLanguage()) ? euros : euros.replace('.', ',');
    }

    /** Price text per version id. */
    static Map<String, String> texts(List<PlanPrice> prices, MessageSource messages, Locale locale) {
        Map<String, String> texts = new LinkedHashMap<>();
        for (PlanPrice price : prices) texts.put(price.id(), format(price, messages, locale));
        return texts;
    }

    /** The current price text per plan code (plans without one are left out). */
    static Map<String, String> currentTexts(SubscriptionPlanService plans, MessageSource messages, Locale locale) {
        Map<String, String> texts = new LinkedHashMap<>();
        for (var plan : plans.plans()) {
            plans.currentPrice(plan.code()).ifPresent(p -> texts.put(plan.code(), format(p, messages, locale)));
        }
        return texts;
    }

    /** The paid plans on offer, for the owner's billing page. */
    static List<PlanOption> options(SubscriptionPlanService plans, String currentPlan, MessageSource messages, Locale locale) {
        return plans.offers().stream().map(o -> new PlanOption(o.plan().code(), o.plan().name(locale.getLanguage()),
                format(o.price(), messages, locale), o.plan().code().equals(currentPlan))).toList();
    }
}
