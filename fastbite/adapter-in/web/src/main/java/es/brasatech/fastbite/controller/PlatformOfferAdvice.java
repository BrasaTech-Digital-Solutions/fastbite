package es.brasatech.fastbite.controller;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.domain.tenant.SubscriptionPlan;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

@ControllerAdvice(assignableTypes = {HomeController.class, SignupController.class, BillingController.class, OwnerWorkspaceController.class})
public class PlatformOfferAdvice {
    private final SubscriptionService subscriptions;
    /** Plans as data: the advertised price is Restaurant's current version. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private es.brasatech.fastbite.application.tenant.SubscriptionPlanService plans;

    public PlatformOfferAdvice(SubscriptionService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @ModelAttribute("monthlyPrice")
    public long monthlyPrice() {
        try {
            if (plans != null) {
                var current = plans.currentPrice(es.brasatech.fastbite.domain.tenant.PlanDefinition.RESTAURANT);
                // The texts that use it say "per month, excluding VAT": only such a version is advertised this way
                if (current.isPresent() && es.brasatech.fastbite.domain.tenant.PlanPrice.MONTH.equals(current.get().interval())
                        && !current.get().taxInclusive()) {
                    return current.get().unitAmountCents() / 100;
                }
            }
            return subscriptions.platformSettings().monthlyPriceCents() / 100;
        } catch (Exception e) {
            return SubscriptionPlan.MONTHLY_CENTS / 100;
        }
    }

    @ModelAttribute("trialDays")
    public int trialDays() {
        try {
            return subscriptions.platformSettings().trialDays();
        } catch (Exception e) {
            return SubscriptionPlan.TRIAL_DAYS;
        }
    }
}
