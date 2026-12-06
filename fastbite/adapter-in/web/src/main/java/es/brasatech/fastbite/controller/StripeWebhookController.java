package es.brasatech.fastbite.controller;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.model.checkout.Session;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.OwnerSetupPort;
import es.brasatech.fastbite.application.tenant.OwnerSetupService;
import es.brasatech.fastbite.application.tenant.StripeWebhookEventPort;
import es.brasatech.fastbite.application.tenant.SubscriptionInvoicePaidPort;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.tenant.TenantSignupService;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;
import es.brasatech.fastbite.service.OrderCheckoutService;
import es.brasatech.fastbite.service.StripeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

@RestController
@Slf4j
public class StripeWebhookController {

    private final StripeService stripeService;
    private final SubscriptionService subscriptions;
    private final TenantSignupService tenantSignupService;
    private final OrderCheckoutService orderCheckoutService;
    private final OwnerSetupService ownerSetupService;
    private final TenantLocationService locationService;
    private final ObjectMapper objectMapper;
    private final PlatformEnvironment environment;
    private final StripeWebhookEventPort webhookEvents;
    private final SubscriptionInvoicePaidPort invoicePaidPort;
    private final Clock clock;
    private es.brasatech.fastbite.application.tenant.SubscriptionRefundPort brasatechInvoices;

    /** J52: corrective invoices for refunds and credit notes of paid subscription invoices. */
    @Autowired(required = false)
    public void setBrasatechInvoices(es.brasatech.fastbite.application.tenant.SubscriptionRefundPort brasatechInvoices) {
        this.brasatechInvoices = brasatechInvoices;
    }

    @Autowired
    public StripeWebhookController(
            StripeService stripeService,
            SubscriptionService subscriptions,
            TenantSignupService tenantSignupService,
            OrderCheckoutService orderCheckoutService,
            OwnerSetupService ownerSetupService,
            TenantLocationService locationService,
            ObjectMapper objectMapper,
            @Autowired(required = false) PlatformEnvironment environment,
            @Autowired(required = false) StripeWebhookEventPort webhookEvents,
            @Autowired(required = false) SubscriptionInvoicePaidPort invoicePaidPort,
            @Autowired(required = false) Clock clock) {
        this.stripeService = stripeService;
        this.subscriptions = subscriptions;
        this.tenantSignupService = tenantSignupService;
        this.orderCheckoutService = orderCheckoutService;
        this.ownerSetupService = ownerSetupService;
        this.locationService = locationService;
        this.objectMapper = objectMapper;
        this.environment = environment;
        this.webhookEvents = webhookEvents;
        this.invoicePaidPort = invoicePaidPort;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public StripeWebhookController(
            StripeService stripeService,
            SubscriptionService subscriptions,
            TenantSignupService tenantSignupService,
            OrderCheckoutService orderCheckoutService,
            OwnerSetupService ownerSetupService,
            TenantLocationService locationService,
            ObjectMapper objectMapper,
            PlatformEnvironment environment) {
        this(stripeService, subscriptions, tenantSignupService, orderCheckoutService,
                ownerSetupService, locationService, objectMapper, environment, null, null, Clock.systemUTC());
    }

    public StripeWebhookController(
            StripeService stripeService,
            SubscriptionService subscriptions,
            TenantSignupService tenantSignupService,
            OrderCheckoutService orderCheckoutService,
            OwnerSetupService ownerSetupService,
            TenantLocationService locationService,
            ObjectMapper objectMapper) {
        this(stripeService, subscriptions, tenantSignupService, orderCheckoutService,
                ownerSetupService, locationService, objectMapper, new PlatformEnvironment("production"), null, null, Clock.systemUTC());
    }

    @PostMapping("/api/webhooks/stripe")
    public ResponseEntity<String> handleStripeWebhook(
            @RequestBody String payload,
            @RequestHeader(value = "Stripe-Signature", required = false) String sigHeader) {

        log.info("Received Stripe webhook notification");
        String claimedEventId = null;
        try {
            Event event = stripeService.constructEvent(payload, sigHeader);
            JsonNode root = objectMapper.readTree(payload);
            String eventType = event != null && event.getType() != null ? event.getType() : "";
            if (eventType.isEmpty()) {
                eventType = root.path("type").asText("");
            }
            String eventId = event != null && event.getId() != null ? event.getId() : root.path("id").asText("");
            // Idempotent by Stripe event id: a redelivered event is acknowledged without being handled again.
            if (webhookEvents != null && !eventId.isBlank()) {
                switch (webhookEvents.tryClaim(eventId, eventType, clock.instant())) {
                    case DONE -> {
                        log.info("Ignoring duplicate Stripe webhook event {} ({})", eventId, eventType);
                        return ResponseEntity.ok("Duplicate event ignored");
                    }
                    case IN_FLIGHT -> {
                        // The first delivery may still fail: acknowledging this copy could lose the event.
                        log.info("Stripe webhook event {} ({}) is being handled; asking Stripe to retry", eventId, eventType);
                        return ResponseEntity.status(503).body("Event in progress; retry later");
                    }
                    case CLAIMED -> claimedEventId = eventId;
                }
            }
            ResponseEntity<String> response = dispatch(event, root, eventType, eventId);
            if (claimedEventId != null) {
                if (response.getStatusCode().is5xxServerError()) {
                    releaseClaim(claimedEventId);
                } else {
                    webhookEvents.markProcessed(claimedEventId, clock.instant());
                }
            }
            return response;
        } catch (SignatureVerificationException e) {
            log.warn("Refused Stripe webhook: {}", e.getMessage());
            return ResponseEntity.badRequest().body("Invalid signature");
        } catch (Exception e) {
            if (claimedEventId != null) releaseClaim(claimedEventId);
            log.error("Stripe webhook processing failed ({})", e.getClass().getSimpleName());
            return ResponseEntity.status(500).body("Error processing webhook");
        }
    }

    private void releaseClaim(String eventId) {
        try {
            webhookEvents.release(eventId);
        } catch (RuntimeException releaseEx) {
            // The claim turns stale after StripeWebhookEventPort.STALE_CLAIM and Stripe's retry takes it over.
            log.warn("Could not release failed Stripe webhook event {}", eventId);
        }
    }

    private ResponseEntity<String> dispatch(Event event, JsonNode root, String eventType, String eventId) throws Exception {
        log.info("Processing verified Stripe event type: {}", eventType);

        if ("account.updated".equals(eventType) || "capability.updated".equals(eventType)) {
            JsonNode accountObj = root.path("data").path("object");
            String accountId = accountObj.path("id").asText();
            if (accountId.isBlank() && accountObj.has("account")) {
                accountId = accountObj.path("account").asText();
            }
            if (!accountId.isBlank()) {
                boolean chargesEnabled = accountObj.path("charges_enabled").asBoolean(false);
                boolean detailsSubmitted = accountObj.path("details_submitted").asBoolean(false);
                locationService.syncStripeCapabilities(accountId, chargesEnabled, detailsSubmitted);
                log.info("Synchronized Stripe Connect account {} capabilities: chargesEnabled={}, detailsSubmitted={}",
                        accountId, chargesEnabled, detailsSubmitted);
                return ResponseEntity.ok("Account synchronized");
            }
        }

        if (eventType.startsWith("customer.subscription.")) {
            if (environment != null && environment.sandbox()) {
                return ResponseEntity.ok("Subscription webhook ignored in sandbox");
            }
            if (connectedAccountEvent(root)) {
                return ResponseEntity.ok("Connected account subscription ignored");
            }
            String id = root.path("data").path("object").path("id").asText();
            if (id.isBlank()) return ResponseEntity.badRequest().body("Missing subscription");
            subscriptions.refreshSubscription(id);
            return ResponseEntity.ok("Subscription synchronized");
        }
        if ("invoice.payment_succeeded".equals(eventType)) {
            // invoice.paid is sent for the same invoice and already re-reads the subscription.
            return ResponseEntity.ok("Handled by invoice.paid");
        }
        if ("invoice.paid".equals(eventType) || "invoice.payment_failed".equals(eventType)) {
            if (environment != null && environment.sandbox()) {
                return ResponseEntity.ok("Invoice webhook ignored in sandbox");
            }
            if (connectedAccountEvent(root)) {
                return ResponseEntity.ok("Connected account invoice ignored");
            }
            JsonNode invoice = root.path("data").path("object");
            String legacyId = invoice.path("subscription").asText("");
            String id = legacyId.isBlank()
                    ? invoice.path("parent").path("subscription_details").path("subscription").asText("")
                    : legacyId;
            if (id.isBlank()) return ResponseEntity.ok("Invoice without subscription ignored");
            // The subscription is read back from Stripe, so late or out-of-order events cannot regress it.
            if ("invoice.paid".equals(eventType)) {
                Optional<BillingAccount> updatedAccount = subscriptions.refreshSubscriptionReturning(id);
                if (updatedAccount.isPresent()) handOverPaidInvoice(eventId, id, invoice, updatedAccount.get());
                else keepUnmatchedInvoice(eventId, id, invoice);
            } else {
                subscriptions.refreshSubscription(id);
            }
            return ResponseEntity.ok("Invoice synchronized");
        }
        if ("charge.refunded".equals(eventType) || "credit_note.created".equals(eventType)) {
            if (environment != null && environment.sandbox()) {
                return ResponseEntity.ok("Refund webhook ignored in sandbox");
            }
            if (connectedAccountEvent(root)) {
                return ResponseEntity.ok("Connected account refund ignored");
            }
            if (brasatechInvoices == null) {
                return ResponseEntity.ok("No invoicing adapter is registered");
            }
            return handleRefund(eventType, root.path("data").path("object"));
        }
        if ("checkout.session.expired".equals(eventType)) {
            if (environment != null && environment.sandbox()) {
                return ResponseEntity.ok("Subscription webhook ignored in sandbox");
            }
            JsonNode expired = root.path("data").path("object");
            // Abandoned diner-order checkouts (payment mode, often on connected accounts) are not ours to clear.
            if (!"subscription".equals(expired.path("mode").asText("")) || connectedAccountEvent(root)
                    || !subscriptions.configured()) {
                return ResponseEntity.ok("Expired checkout ignored");
            }
            String sessionId = expired.path("id").asText("");
            if (!sessionId.isBlank()) {
                subscriptions.expireCheckout(sessionId);
            }
            return ResponseEntity.ok("Expired checkout cleared");
        }

        if ("checkout.session.completed".equals(eventType) || "checkout.session.async_payment_succeeded".equals(eventType)
               ) {
            Session session = null;
            if (event != null) {
                try {
                    var dataObjectDeserializer = event.getDataObjectDeserializer();
                    if (dataObjectDeserializer != null && dataObjectDeserializer.getObject().isPresent() && dataObjectDeserializer.getObject().get() instanceof Session s) {
                        session = s;
                    } else if (dataObjectDeserializer != null) {
                        if (dataObjectDeserializer.deserializeUnsafe() instanceof Session s) {
                            session = s;
                        }
                    }
                } catch (Exception e) {
                    log.debug("Stripe event deserialization skipped: {}", e.getMessage());
                }
            }

            Map<String, String> metadata = new HashMap<>();
            String clientReferenceId = "";
            String checkoutSessionId = session != null ? session.getId() : null;

            if (session != null) {
                if (session.getMetadata() != null) {
                    metadata.putAll(session.getMetadata());
                }
                if (session.getClientReferenceId() != null) {
                    clientReferenceId = session.getClientReferenceId();
                }
            } else {
                try {
                    JsonNode obj = root.path("data").path("object");
                    clientReferenceId = obj.path("client_reference_id").asText();
                    checkoutSessionId = obj.path("id").asText();
                    JsonNode metaNode = obj.path("metadata");
                    if (metaNode.isObject()) {
                        metaNode.forEachEntry((key, val) -> metadata.put(key, val.asText()));
                    }
                } catch (Exception ex) {
                    log.warn("Could not parse payload JsonNode fallback: {}", ex.getMessage());
                }
            }

            String tenantId = metadata.getOrDefault("tenantId", clientReferenceId);
            String orderId = metadata.getOrDefault("orderId", clientReferenceId);
            String paymentType = metadata.getOrDefault("type", "");

            // ===== LEVEL 2: RESTAURANT LEVEL PAYMENT (FOOD ORDER) =====
            if ("RESTAURANT_ORDER".equalsIgnoreCase(paymentType) || (!orderId.isEmpty() && !"PLATFORM_SUBSCRIPTION".equalsIgnoreCase(paymentType))) {
                if (tenantId.isEmpty()) {
                    log.warn("Restaurant order webhook missing tenantId!");
                    return ResponseEntity.badRequest().body("Missing tenant identifier for order payment");
                }
                log.info("Processing Restaurant Order Payment for order: {} in tenant: {}", orderId, tenantId);
                // What was paid, and for which order, is read back from Stripe rather than from this call
                if (checkoutSessionId == null || checkoutSessionId.isBlank()) {
                    return ResponseEntity.badRequest().body("Missing checkout session");
                }
                orderCheckoutService.confirm(stripeService.retrieveSession(checkoutSessionId));
            } 
            // ===== LEVEL 1: PLATFORM LEVEL PAYMENT (OWNER SUBSCRIPTION / LOCATION PROVISIONING) =====
            else {
                // Re-read the paid checkout, including its customer email and metadata, from Stripe.
                // Subscription objects alone are not proof of a completed checkout.
                if (checkoutSessionId == null || checkoutSessionId.isBlank()) {
                    return ResponseEntity.badRequest().body("Missing checkout session");
                }
                Session paid = stripeService.retrieveSession(checkoutSessionId);
                if ("subscription".equals(paid.getMode())) {
                    if (environment != null && environment.sandbox()) {
                        return ResponseEntity.ok("Subscription webhook ignored in sandbox");
                    }
                    subscriptions.refreshCheckout(checkoutSessionId);
                    return ResponseEntity.ok("Subscription checkout synchronized");
                }
                if (!"paid".equals(paid.getPaymentStatus())) {
                    return ResponseEntity.ok("Awaiting payment");
                }
                Map<String, String> paidMetadata = paid.getMetadata();
                if (paidMetadata == null || !"PLATFORM_SUBSCRIPTION".equals(paidMetadata.get("type"))) {
                    return ResponseEntity.badRequest().body("Invalid platform checkout");
                }
                String paidTenant = paidMetadata.getOrDefault("tenantId", "");
                String ownerUsername = paidMetadata.getOrDefault("ownerUsername", "");
                String plan = "RESTAURANT"; // Legacy one-time payments get a transition trial, never recurring paid status.
                if (!ownerUsername.isBlank()) {
                    tenantSignupService.registerAdditionalLocation(paidTenant, ownerUsername, plan,
                            "checkout:" + checkoutSessionId);
                } else {
                    String email = paid.getCustomerDetails() != null ? paid.getCustomerDetails().getEmail() : null;
                    if (email == null || email.isBlank()) email = paid.getCustomerEmail();
                    ownerSetupService.invite(new OwnerSetupPort.Invitation(checkoutSessionId, paidTenant,
                            paidMetadata.getOrDefault("username", ""),
                            paidMetadata.getOrDefault("fullName", "Restaurant Owner"), email, plan));
                }
            }
        }

        return ResponseEntity.ok("Webhook processed successfully");
    }

    /**
     * A refund ({@code charge.refunded}) or credit note ({@code credit_note.created}) on a paid
     * subscription invoice gets Brasatech's corrective invoice (J52). Refunds of diner orders have no
     * invoice and are ignored. When the payload does not name the invoice (newer API versions), it is
     * read from Stripe before any database work.
     */
    private ResponseEntity<String> handleRefund(String eventType, JsonNode object) throws Exception {
        if ("charge.refunded".equals(eventType)) {
            String chargeId = text(object.path("id"));
            long refunded = object.path("amount_refunded").asLong(0L);
            String invoiceId = idOf(object.path("invoice"));
            if (invoiceId.isBlank() && !object.has("invoice") && !chargeId.isBlank()) {
                invoiceId = stripeService.invoiceOfCharge(chargeId);
            }
            if (invoiceId.isBlank() || refunded <= 0) {
                return ResponseEntity.ok("Refund without a subscription invoice ignored");
            }
            brasatechInvoices.onChargeRefunded(invoiceId, chargeId, refunded);
            return ResponseEntity.ok("Refund invoiced");
        }
        String invoiceId = idOf(object.path("invoice"));
        String creditNoteId = text(object.path("id"));
        long total = object.path("total").asLong(0L);
        if (invoiceId.isBlank() || creditNoteId.isBlank() || total <= 0) {
            return ResponseEntity.ok("Credit note without an invoice ignored");
        }
        brasatechInvoices.onCreditNote(invoiceId, creditNoteId, total, creditNoteRefund(object, total));
        return ResponseEntity.ok("Credit note invoiced");
    }

    /**
     * The part of a credit note refunded to the card. Newer API versions list it (refunds[]); older ones
     * name one refund, whose amount is read from Stripe, so a credit note that also credits the
     * customer's balance or is settled out of band never counts more than was refunded.
     */
    long creditNoteRefund(JsonNode creditNote, long total) throws Exception {
        JsonNode refunds = creditNote.path("refunds");
        if (refunds.isArray()) {
            long sum = 0L;
            for (JsonNode refund : refunds) sum += refund.path("amount_refunded").asLong(0L);
            return Math.min(sum, total);
        }
        JsonNode refund = creditNote.path("refund");
        if (refund.isObject() && refund.has("amount")) {
            return Math.min(refund.path("amount").asLong(0L), total);
        }
        if (!idOf(refund).isBlank()) {
            return Math.min(stripeService.creditNoteRefundCents(text(creditNote.path("id"))), total);
        }
        return 0L;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? "" : node.asText("");
    }

    /** An id field, also when Stripe expanded it into an object. */
    private static String idOf(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return "";
        return node.isObject() ? text(node.path("id")) : text(node);
    }

    /** Platform subscriptions live on Brasatech's own account; events of connected restaurants carry "account". */
    private static boolean connectedAccountEvent(JsonNode root) {
        return !root.path("account").asText("").isBlank();
    }

    /**
     * Hands a paid platform invoice to {@link SubscriptionInvoicePaidPort} (Brasatech's own invoicing, J52).
     * The location is the tenant of the subscription's metadata, even when that subscription is no longer the
     * one linked to the location (for example the last invoice of a cancelled one). Invoices of 0 € are skipped.
     * A failure in the port fails the webhook, so Stripe retries it: the port must be idempotent by invoice id.
     */
    private void handOverPaidInvoice(String eventId, String subscriptionId, JsonNode invoice, BillingAccount account) {
        if (!subscriptionId.equals(account.subscriptionId())) {
            log.info("Paid invoice {} belongs to subscription {} of {}, not the one linked now; handed over by its metadata tenant",
                    invoice.path("id").asText(""), subscriptionId, account.tenantId());
        }
        SubscriptionInvoicePaidEvent paid = toInvoicePaidEvent(eventId, subscriptionId, invoice, account);
        if (paid.amountPaidCents() <= 0) {
            log.info("Paid subscription invoice {} of {} has no amount; not handed over", paid.invoiceId(), paid.tenantId());
            return;
        }
        if (invoicePaidPort == null) {
            log.info("Paid subscription invoice {} of {} ({} {}) received; no invoicing adapter is registered yet",
                    paid.invoiceId(), paid.tenantId(), paid.amountPaidCents(), paid.currency());
            return;
        }
        invoicePaidPort.onInvoicePaid(paid);
    }

    /** A paid invoice of a subscription whose metadata names no known location: kept for reconciliation (J52). */
    private void keepUnmatchedInvoice(String eventId, String subscriptionId, JsonNode invoice) {
        long amount = invoice.path("amount_paid").asLong(0L);
        if (amount <= 0) return;
        SubscriptionInvoicePaidEvent unmatched = toInvoicePaidEvent(eventId, subscriptionId, invoice, null);
        log.warn("Paid subscription invoice {} ({} {}) matches no location; kept for reconciliation",
                unmatched.invoiceId(), amount, unmatched.currency());
        if (webhookEvents != null) {
            webhookEvents.recordUnmatchedInvoice(unmatched, clock.instant());
        }
    }

    private SubscriptionInvoicePaidEvent toInvoicePaidEvent(
            String stripeEventId, String subscriptionId, JsonNode invoice, BillingAccount account) {
        String invoiceId = invoice.path("id").asText("");
        String customerId = invoice.path("customer").asText("");
        if (customerId.isBlank() && account != null) {
            customerId = account.customerId() != null ? account.customerId() : "";
        }
        String tenantId = account != null ? account.tenantId()
                : invoice.path("parent").path("subscription_details").path("metadata").path("tenantId").asText("");
        String ownerUsername = account != null ? account.owner()
                : invoice.path("parent").path("subscription_details").path("metadata").path("ownerUsername").asText("");
        long amountPaid = invoice.path("amount_paid").asLong(0L);
        long subtotal = invoice.path("subtotal").asLong(amountPaid);
        long tax = invoice.path("tax").asLong(0L);
        for (String taxes : new String[]{"total_taxes", "total_tax_amounts"}) {
            if (tax == 0L && invoice.path(taxes).isArray()) {
                for (JsonNode t : invoice.path(taxes)) {
                    tax += t.path("amount").asLong(0L);
                }
            }
        }
        String currency = invoice.path("currency").asText("eur");
        long paidAtEpoch = invoice.path("status_transitions").path("paid_at").asLong(0L);
        if (paidAtEpoch <= 0L) {
            paidAtEpoch = invoice.path("created").asLong(0L);
        }
        Instant paidAt = paidAtEpoch > 0L ? Instant.ofEpochSecond(paidAtEpoch) : clock.instant();
        String hostedUrl = invoice.path("hosted_invoice_url").asText(null);
        String pdfUrl = invoice.path("invoice_pdf").asText(null);
        String customerEmail = invoice.path("customer_email").asText(null);
        String customerName = invoice.path("customer_name").asText(null);
        String customerTaxId = null;
        if (invoice.has("customer_tax_ids") && invoice.path("customer_tax_ids").isArray()
                && !invoice.path("customer_tax_ids").isEmpty()) {
            customerTaxId = invoice.path("customer_tax_ids").get(0).path("value").asText(null);
        }
        long total = invoice.has("total") ? invoice.path("total").asLong(amountPaid) : amountPaid;
        JsonNode line = invoice.path("lines").path("data").path(0);
        long periodStart = line.path("period").path("start").asLong(invoice.path("period_start").asLong(0L));
        long periodEnd = line.path("period").path("end").asLong(invoice.path("period_end").asLong(0L));
        String description = text(line.path("description"));
        // The price charged names the plan version (older API versions: line.price; newer: line.pricing)
        String priceId = idOf(line.path("price"));
        if (priceId.isBlank()) priceId = idOf(line.path("pricing").path("price_details").path("price"));
        return new SubscriptionInvoicePaidEvent(
                stripeEventId, invoiceId, subscriptionId, customerId, tenantId, ownerUsername,
                amountPaid, subtotal, tax, currency, paidAt, hostedUrl, pdfUrl,
                customerEmail, customerName, customerTaxId, total, description.isBlank() ? null : description,
                periodStart > 0 ? Instant.ofEpochSecond(periodStart) : null,
                periodEnd > 0 ? Instant.ofEpochSecond(periodEnd) : null,
                priceId.isBlank() || !priceId.startsWith("price_") ? null : priceId);
    }
}
