package es.brasatech.fastbite.controller;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.model.checkout.Session;
import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.tenant.TenantSignupService;
import es.brasatech.fastbite.service.OrderCheckoutService;
import es.brasatech.fastbite.service.StripeService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import es.brasatech.fastbite.application.tenant.OwnerSetupService;
import es.brasatech.fastbite.application.tenant.OwnerSetupPort;
import es.brasatech.fastbite.application.tenant.StripeWebhookEventPort;
import es.brasatech.fastbite.application.tenant.SubscriptionInvoicePaidPort;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.SubscriptionInvoicePaidEvent;
import java.time.Instant;
import java.util.Map;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.print;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WithMockUser
@WebMvcTest(controllers = StripeWebhookController.class)
@DisplayName("StripeWebhookController Tests")
@ContextConfiguration(classes = {TestConfig.class, StripeWebhookController.class, es.brasatech.fastbite.security.SecurityConfig.class})
class StripeWebhookControllerTest {

    @MockitoBean
    private es.brasatech.fastbite.application.tenant.SubscriptionService subscriptions;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private StripeService stripeService;

    @MockitoBean
    private TenantSignupService tenantSignupService;

    @MockitoBean
    private TenantLocationService tenantLocationService;

    @MockitoBean
    private OrderCheckoutService orderCheckoutService;

    @MockitoBean
    private OwnerSetupService ownerSetupService;

    @MockitoBean
    private StripeWebhookEventPort webhookEvents;

    @MockitoBean
    private SubscriptionInvoicePaidPort invoicePaidPort;

    @MockitoBean
    private es.brasatech.fastbite.application.tenant.SubscriptionRefundPort refunds;

    @org.junit.jupiter.api.BeforeEach
    void allowEventsByDefault() {
        when(webhookEvents.tryClaim(anyString(), anyString(), any())).thenReturn(StripeWebhookEventPort.Claim.CLAIMED);
    }

    @Autowired
    private tools.jackson.databind.ObjectMapper objectMapper;

    @Test
    @DisplayName("POST /api/webhooks/stripe - Platform level event should auto-provision tenant")
    void testHandleStripeWebhookPlatformLevel() throws Exception {
        String payload = """
            {
              "id": "evt_test_123",
              "object": "event",
              "type": "checkout.session.completed",
              "data": {
                "object": {
                  "id": "cs_test_999",
                  "client_reference_id": "stripeburger",
                  "metadata": {
                    "tenantId": "stripeburger",
                    "username": "stripeadmin",
                    "fullName": "Stripe Owner",
                    "type": "PLATFORM_SUBSCRIPTION"
                  }
                }
              }
            }
            """;

        Event mockEvent = Event.GSON.fromJson(payload, Event.class);
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(mockEvent);
        Session paid = new Session();
        paid.setPaymentStatus("paid");
        paid.setCustomerEmail("owner@example.test");
        paid.setMetadata(Map.of("tenantId", "stripeburger", "username", "stripeadmin", "fullName", "Stripe Owner", "type", "PLATFORM_SUBSCRIPTION"));
        when(stripeService.retrieveSession("cs_test_999")).thenReturn(paid);

        mockMvc.perform(post("/api/webhooks/stripe")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload)
                        .with(csrf()))
                .andDo(print())
                .andExpect(status().isOk());

        verify(ownerSetupService).invite(new OwnerSetupPort.Invitation("cs_test_999", "stripeburger", "stripeadmin", "Stripe Owner", "owner@example.test", "RESTAURANT"));
        verify(tenantSignupService, never()).registerTenant(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - Restaurant level event should mark order paid")
    void testHandleStripeWebhookRestaurantLevel() throws Exception {
        String payload = """
            {
              "id": "evt_test_456",
              "object": "event",
              "type": "checkout.session.completed",
              "data": {
                "object": {
                  "id": "cs_test_888",
                  "client_reference_id": "ORD-101",
                  "metadata": {
                    "tenantId": "kebab",
                    "orderId": "ORD-101",
                    "type": "RESTAURANT_ORDER"
                  }
                }
              }
            }
            """;

        Event mockEvent = Event.GSON.fromJson(payload, Event.class);
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(mockEvent);
        // The payment is judged on the session as Stripe returns it, not on what the call says
        Session fromStripe = new Session();
        when(stripeService.retrieveSession("cs_test_888")).thenReturn(fromStripe);

        mockMvc.perform(post("/api/webhooks/stripe")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload)
                        .with(csrf()))
                .andDo(print())
                .andExpect(status().isOk());

        verify(orderCheckoutService).confirm(fromStripe);
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - A call without a valid Stripe signature changes nothing")
    void testUnsignedWebhookIsRefused() throws Exception {
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenThrow(new SignatureVerificationException("Missing Stripe-Signature header", null));

        mockMvc.perform(post("/api/webhooks/stripe")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"checkout.session.completed\",\"data\":{\"object\":{\"id\":\"cs_fake\","
                                + "\"metadata\":{\"tenantId\":\"kebab\",\"orderId\":\"ORD-101\",\"type\":\"RESTAURANT_ORDER\"}}}}"))
                .andExpect(status().isBadRequest());

        verify(orderCheckoutService, never()).confirm(org.mockito.ArgumentMatchers.any());
        verify(stripeService, never()).retrieveSession(org.mockito.ArgumentMatchers.any());
        verify(tenantSignupService, never()).registerTenant(anyString(), anyString(), anyString(), anyString());
    }
    private void platformEvent(String type, String paymentStatus) throws Exception {
        String payload = "{\"type\":\"" + type + "\",\"data\":{\"object\":{\"id\":\"cs_setup\",\"metadata\":{\"type\":\"PLATFORM_SUBSCRIPTION\"}}}}";
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        Session paid = new Session();
        paid.setPaymentStatus(paymentStatus);
        paid.setCustomerEmail("owner@example.test");
        paid.setMetadata(Map.of("type", "PLATFORM_SUBSCRIPTION", "tenantId", "fresh", "username", "newowner"));
        when(stripeService.retrieveSession("cs_setup")).thenReturn(paid);
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk());
    }

    @Test void additionalLocationsUseCheckoutIdentityAndPropagateRetryableFailure() throws Exception {
        String payload = "{\"type\":\"checkout.session.completed\",\"data\":{\"object\":{\"id\":\"cs_location\",\"metadata\":{\"type\":\"PLATFORM_SUBSCRIPTION\"}}}}";
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        Session paid = new Session();
        paid.setPaymentStatus("paid");
        paid.setMetadata(Map.of("type", "PLATFORM_SUBSCRIPTION", "tenantId", "newlocation", "ownerUsername", "owner", "plan", "RESTAURANT"));
        when(stripeService.retrieveSession("cs_location")).thenReturn(paid);
        org.mockito.Mockito.doThrow(new IllegalStateException("Busy")).doNothing().when(tenantSignupService)
                .registerAdditionalLocation("newlocation", "owner", "RESTAURANT", "checkout:cs_location");
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isInternalServerError());
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk());
        verify(tenantSignupService, org.mockito.Mockito.times(2))
                .registerAdditionalLocation("newlocation", "owner", "RESTAURANT", "checkout:cs_location");
    }

    @Test void unpaidCheckoutDoesNotProvisionAnOwner() throws Exception {
        platformEvent("checkout.session.completed", "unpaid");
        org.mockito.Mockito.verifyNoInteractions(ownerSetupService);
    }

    @Test void subscriptionCreatedDoesNotProvisionAnOwner() throws Exception {
        platformEvent("customer.subscription.created", "paid");
        org.mockito.Mockito.verifyNoInteractions(ownerSetupService);
        verify(stripeService, never()).retrieveSession(anyString());
    }

    @Test void delayedPaymentSuccessCanSendTheSetupLink() throws Exception {
        platformEvent("checkout.session.async_payment_succeeded", "paid");
        verify(ownerSetupService).invite(new OwnerSetupPort.Invitation("cs_setup", "fresh", "newowner", "Restaurant Owner", "owner@example.test", "RESTAURANT"));
    }


    @Test void recurringCheckoutWithNoImmediatePaymentSynchronizesSubscriptionInsteadOfProvisioning() throws Exception {
        String payload = "{\"type\":\"checkout.session.completed\",\"data\":{\"object\":{\"id\":\"subscription-checkout\",\"metadata\":{\"type\":\"PLATFORM_SUBSCRIPTION\"}}}}";
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(Event.GSON.fromJson(payload, Event.class));
        var session=new Session();session.setMode("subscription");session.setPaymentStatus("no_payment_required");
        when(stripeService.retrieveSession("subscription-checkout")).thenReturn(session);
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk());
        verify(subscriptions).refreshCheckout("subscription-checkout");
        verify(ownerSetupService,never()).invite(org.mockito.ArgumentMatchers.any());
    }
    @Test void subscriptionUpdatesRefetchCurrentStripeStateAndFailuresAreRetryable() throws Exception {
        String payload = "{\"type\":\"customer.subscription.deleted\",\"data\":{\"object\":{\"id\":\"sub_example\"}}}";
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(Event.GSON.fromJson(payload, Event.class));
        org.mockito.Mockito.doThrow(new IllegalStateException("Retry")).when(subscriptions).refreshSubscription("sub_example");
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isInternalServerError());
        verify(subscriptions).refreshSubscription("sub_example");
    }
    @Test void invoiceFailureSynchronizesSubscriptionFromNewInvoiceShape() throws Exception {
        String payload = "{\"type\":\"invoice.payment_failed\",\"data\":{\"object\":{\"parent\":{\"subscription_details\":{\"subscription\":\"sub_invoice\"}}}}}";
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(Event.GSON.fromJson(payload, Event.class));
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk());
        verify(subscriptions).refreshSubscription("sub_invoice");
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - account.updated synchronizes Stripe Connect capabilities")
    void testAccountUpdatedWebhookSynchronizesCapabilities() throws Exception {
        String payload = """
            {
              "id": "evt_account_123",
              "object": "event",
              "type": "account.updated",
              "data": {
                "object": {
                  "id": "acct_test_connect",
                  "charges_enabled": true,
                  "details_submitted": true
                }
              }
            }
            """;
        when(stripeService.constructEvent(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));

        mockMvc.perform(post("/api/webhooks/stripe")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload)
                        .with(csrf()))
                .andExpect(status().isOk());

        verify(tenantLocationService).syncStripeCapabilities("acct_test_connect", true, true);
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - Duplicate event ID is ignored idempotently")
    void duplicateWebhookEventIdIsIgnored() throws Exception {
        String payload = """
            {
              "id": "evt_dup_999",
              "object": "event",
              "type": "customer.subscription.updated",
              "data": { "object": { "id": "sub_dup" } }
            }
            """;
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        when(webhookEvents.tryClaim(eq("evt_dup_999"), eq("customer.subscription.updated"), any()))
                .thenReturn(StripeWebhookEventPort.Claim.CLAIMED, StripeWebhookEventPort.Claim.DONE);

        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("Duplicate event ignored"));

        verify(subscriptions, org.mockito.Mockito.times(1)).refreshSubscription("sub_dup");
        verify(webhookEvents, org.mockito.Mockito.times(1)).markProcessed(eq("evt_dup_999"), any());
        verify(webhookEvents, never()).release(anyString());
    }

    private void deliver(String payload) throws Exception {
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - a copy arriving while the first delivery runs gets 503 so Stripe retries")
    void inFlightDuplicateGets503AndChangesNothing() throws Exception {
        String payload = "{\"id\":\"evt_busy\",\"type\":\"customer.subscription.updated\",\"data\":{\"object\":{\"id\":\"sub_busy\"}}}";
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        when(webhookEvents.tryClaim(eq("evt_busy"), anyString(), any())).thenReturn(StripeWebhookEventPort.Claim.IN_FLIGHT);

        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isServiceUnavailable());

        verify(subscriptions, never()).refreshSubscription(anyString());
        verify(webhookEvents, never()).markProcessed(anyString(), any());
        verify(webhookEvents, never()).release(anyString());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - customer.subscription.created/updated/deleted all synchronize the subscription")
    void everySubscriptionEventTypeSynchronizes() throws Exception {
        for (String type : new String[]{"customer.subscription.created", "customer.subscription.updated",
                "customer.subscription.deleted", "customer.subscription.paused", "customer.subscription.resumed"}) {
            deliver("{\"id\":\"evt_" + type + "\",\"type\":\"" + type + "\",\"data\":{\"object\":{\"id\":\"sub_types\"}}}");
        }
        verify(subscriptions, org.mockito.Mockito.times(5)).refreshSubscription("sub_types");
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - invoice.payment_failed synchronizes the past_due subscription")
    void invoicePaymentFailedSynchronizesPastDueSubscription() throws Exception {
        deliver("{\"id\":\"evt_fail_inv\",\"type\":\"invoice.payment_failed\",\"data\":{\"object\":{\"id\":\"in_failed\",\"subscription\":\"sub_past_due\",\"amount_paid\":0}}}");
        verify(subscriptions).refreshSubscription("sub_past_due");
        verify(invoicePaidPort, never()).onInvoicePaid(any());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - events of connected restaurant accounts never touch platform subscriptions")
    void connectedAccountSubscriptionAndInvoiceEventsAreIgnored() throws Exception {
        deliver("{\"id\":\"evt_conn_sub\",\"account\":\"acct_restaurant\",\"type\":\"customer.subscription.updated\",\"data\":{\"object\":{\"id\":\"sub_conn\"}}}");
        deliver("{\"id\":\"evt_conn_inv\",\"account\":\"acct_restaurant\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\"in_conn\",\"subscription\":\"sub_conn\",\"amount_paid\":100}}}");
        verify(subscriptions, never()).refreshSubscription(anyString());
        verify(subscriptions, never()).refreshSubscriptionReturning(anyString());
        verify(invoicePaidPort, never()).onInvoicePaid(any());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - a zero-amount invoice (trial start) is not handed to invoicing")
    void zeroAmountInvoiceIsNotHandedOver() throws Exception {
        BillingAccount trialing = new BillingAccount("bistro", "alice", "bk1", Instant.now(), "trialing",
                "cus_paid_1", "sub_trial", 1767052800L, 1767052800L, false, null, null, 0L, 1);
        when(subscriptions.refreshSubscriptionReturning("sub_trial")).thenReturn(Optional.of(trialing));
        deliver("{\"id\":\"evt_zero\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\"in_zero\",\"subscription\":\"sub_trial\",\"amount_paid\":0,\"currency\":\"eur\"}}}");
        verify(subscriptions).refreshSubscriptionReturning("sub_trial");
        verify(invoicePaidPort, never()).onInvoicePaid(any());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - an invoice of a subscription not linked to the location is not handed over")
    void invoiceOfAnOlderSubscriptionIsHandedOverByItsMetadataTenant() throws Exception {
        BillingAccount other = new BillingAccount("bistro", "alice", "bk1", Instant.now(), "active",
                "cus_paid_1", "sub_current", 1767052800L, 0L, false, null, null, 0L, 2);
        when(subscriptions.refreshSubscriptionReturning("sub_old")).thenReturn(Optional.of(other));
        deliver("{\"id\":\"evt_old_inv\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\"in_old\",\"subscription\":\"sub_old\",\"amount_paid\":5929,\"currency\":\"eur\"}}}");
        ArgumentCaptor<SubscriptionInvoicePaidEvent> captor = ArgumentCaptor.forClass(SubscriptionInvoicePaidEvent.class);
        verify(invoicePaidPort).onInvoicePaid(captor.capture());
        assertThat(captor.getValue().tenantId()).isEqualTo("bistro");
        assertThat(captor.getValue().subscriptionId()).isEqualTo("sub_old");
        verify(webhookEvents, never()).recordUnmatchedInvoice(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - a paid invoice that matches no location is kept for reconciliation")
    void paidInvoiceMatchingNoLocationIsKeptForReconciliation() throws Exception {
        when(subscriptions.refreshSubscriptionReturning("sub_orphan")).thenReturn(Optional.empty());
        deliver("{\"id\":\"evt_orphan\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\"in_orphan\",\"subscription\":\"sub_orphan\",\"amount_paid\":5929,\"currency\":\"eur\",\"customer_email\":\"someone@example.test\"}}}");
        ArgumentCaptor<SubscriptionInvoicePaidEvent> kept = ArgumentCaptor.forClass(SubscriptionInvoicePaidEvent.class);
        verify(webhookEvents).recordUnmatchedInvoice(kept.capture(), any());
        assertThat(kept.getValue().invoiceId()).isEqualTo("in_orphan");
        assertThat(kept.getValue().subscriptionId()).isEqualTo("sub_orphan");
        assertThat(kept.getValue().amountPaidCents()).isEqualTo(5929L);
        assertThat(kept.getValue().stripeEventId()).isEqualTo("evt_orphan");
        assertThat(kept.getValue().customerEmail()).isEqualTo("someone@example.test");
        verify(invoicePaidPort, never()).onInvoicePaid(any());
        verify(webhookEvents).markProcessed(eq("evt_orphan"), any());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - a failing invoicing hook fails the webhook and releases its claim for Stripe's retry")
    void failingInvoiceHookReleasesClaim() throws Exception {
        BillingAccount active = new BillingAccount("bistro", "alice", "bk1", Instant.now(), "active",
                "cus_paid_1", "sub_paid_2", 1767052800L, 0L, false, null, null, 0L, 1);
        when(subscriptions.refreshSubscriptionReturning("sub_paid_2")).thenReturn(Optional.of(active));
        org.mockito.Mockito.doThrow(new IllegalStateException("invoicing down")).when(invoicePaidPort).onInvoicePaid(any());
        String payload = "{\"id\":\"evt_hook_fail\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\"in_2\",\"subscription\":\"sub_paid_2\",\"amount_paid\":5929}}}";
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isInternalServerError());
        verify(webhookEvents).release("evt_hook_fail");
        verify(webhookEvents, never()).markProcessed(eq("evt_hook_fail"), any());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - invoice.paid refreshes subscription and invokes J52 paid-invoice hook")
    void invoicePaidInvokesPaidInvoiceHook() throws Exception {
        String payload = """
            {
              "id": "evt_inv_paid_1",
              "object": "event",
              "type": "invoice.paid",
              "data": {
                "object": {
                  "id": "in_test_001",
                  "subscription": "sub_paid_1",
                  "customer": "cus_paid_1",
                  "amount_paid": 5929,
                  "subtotal": 4900,
                  "tax": 1029,
                  "currency": "eur",
                  "created": 1764374400,
                  "status_transitions": { "paid_at": 1764374460 },
                  "hosted_invoice_url": "https://invoice.stripe.com/i/acct_1/test_1",
                  "invoice_pdf": "https://pay.stripe.com/invoice/test_1/pdf",
                  "customer_email": "owner@example.test",
                  "customer_name": "Bistro SL",
                  "customer_tax_ids": [{ "type": "eu_vat", "value": "ESB12345678" }]
                }
              }
            }
            """;
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        BillingAccount updated = new BillingAccount("bistro", "alice", "bk1", Instant.now(), "active",
                "cus_paid_1", "sub_paid_1", 1767052800L, 0L, false, null, null, 0L, 1);
        when(subscriptions.refreshSubscriptionReturning("sub_paid_1")).thenReturn(Optional.of(updated));

        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk());

        ArgumentCaptor<SubscriptionInvoicePaidEvent> captor = ArgumentCaptor.forClass(SubscriptionInvoicePaidEvent.class);
        verify(invoicePaidPort).onInvoicePaid(captor.capture());
        SubscriptionInvoicePaidEvent ev = captor.getValue();
        assertThat(ev.stripeEventId()).isEqualTo("evt_inv_paid_1");
        assertThat(ev.invoiceId()).isEqualTo("in_test_001");
        assertThat(ev.subscriptionId()).isEqualTo("sub_paid_1");
        assertThat(ev.tenantId()).isEqualTo("bistro");
        assertThat(ev.ownerUsername()).isEqualTo("alice");
        assertThat(ev.amountPaidCents()).isEqualTo(5929L);
        assertThat(ev.subtotalCents()).isEqualTo(4900L);
        assertThat(ev.taxCents()).isEqualTo(1029L);
        assertThat(ev.currency()).isEqualTo("eur");
        assertThat(ev.customerTaxId()).isEqualTo("ESB12345678");
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - invoice.payment_succeeded refreshes subscription without double-firing J52 hook")
    void invoicePaymentSucceededDoesNotDoubleFireHook() throws Exception {
        String payload = """
            {
              "id": "evt_inv_succ_1",
              "object": "event",
              "type": "invoice.payment_succeeded",
              "data": { "object": { "id": "in_test_001", "subscription": "sub_paid_1" } }
            }
            """;
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));

        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk());

        // invoice.paid already re-reads the subscription: no second Stripe call and row lock.
        verify(subscriptions, never()).refreshSubscription(anyString());
        verify(subscriptions, never()).refreshSubscriptionReturning(anyString());
        verify(invoicePaidPort, never()).onInvoicePaid(any());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - checkout.session.expired clears abandoned checkout")
    void checkoutSessionExpiredClearsAbandonedCheckout() throws Exception {
        String payload = """
            {
              "id": "evt_exp_1",
              "object": "event",
              "type": "checkout.session.expired",
              "data": { "object": { "id": "cs_abandoned_1", "mode": "subscription" } }
            }
            """;
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        when(subscriptions.configured()).thenReturn(true);

        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk());

        verify(subscriptions).expireCheckout("cs_abandoned_1");
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - expired diner-order, connected-account or unconfigured checkouts are ignored with 200")
    void expiredCheckoutsThatAreNotPlatformSubscriptionsAreIgnored() throws Exception {
        when(subscriptions.configured()).thenReturn(true);
        deliver("{\"id\":\"evt_exp_pay\",\"type\":\"checkout.session.expired\",\"data\":{\"object\":{\"id\":\"cs_order\",\"mode\":\"payment\"}}}");
        deliver("{\"id\":\"evt_exp_nomode\",\"type\":\"checkout.session.expired\",\"data\":{\"object\":{\"id\":\"cs_nomode\"}}}");
        deliver("{\"id\":\"evt_exp_conn\",\"account\":\"acct_restaurant\",\"type\":\"checkout.session.expired\",\"data\":{\"object\":{\"id\":\"cs_conn\",\"mode\":\"subscription\"}}}");
        when(subscriptions.configured()).thenReturn(false);
        deliver("{\"id\":\"evt_exp_unconf\",\"type\":\"checkout.session.expired\",\"data\":{\"object\":{\"id\":\"cs_unconf\",\"mode\":\"subscription\"}}}");
        verify(subscriptions, never()).expireCheckout(anyString());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - Retryable failure releases claimed event ID")
    void retryableFailureReleasesEventClaim() throws Exception {
        String payload = """
            {
              "id": "evt_fail_1",
              "object": "event",
              "type": "customer.subscription.updated",
              "data": { "object": { "id": "sub_retry" } }
            }
            """;
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        org.mockito.Mockito.doThrow(new IllegalStateException("Temporary Stripe outage"))
                .when(subscriptions).refreshSubscription("sub_retry");

        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isInternalServerError());

        verify(webhookEvents).release("evt_fail_1");
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - J52 paid invoice carries total, tax, plan line and period")
    void paidInvoiceCarriesTheLineAndPeriodForBrasatechsInvoice() throws Exception {
        BillingAccount account = new BillingAccount("bistro", "owner", "bk", Instant.now(), "active", "cus_1",
                "sub_line", 0, 0, false, null, null, 0, 0);
        when(subscriptions.refreshSubscriptionReturning("sub_line")).thenReturn(Optional.of(account));
        deliver("{\"id\":\"evt_line\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\"in_line\",\"subscription\":\"sub_line\","
                + "\"amount_paid\":5929,\"total\":5929,\"currency\":\"eur\",\"total_tax_amounts\":[{\"amount\":1029}],"
                + "\"lines\":{\"data\":[{\"description\":\"1 x Restaurant\",\"period\":{\"start\":1796000000,\"end\":1798592000}}]}}}}");
        ArgumentCaptor<SubscriptionInvoicePaidEvent> captor = ArgumentCaptor.forClass(SubscriptionInvoicePaidEvent.class);
        verify(invoicePaidPort).onInvoicePaid(captor.capture());
        assertThat(captor.getValue().totalCents()).isEqualTo(5929L);
        assertThat(captor.getValue().taxCents()).isEqualTo(1029L);
        assertThat(captor.getValue().description()).isEqualTo("1 x Restaurant");
        assertThat(captor.getValue().periodStart()).isEqualTo(Instant.ofEpochSecond(1796000000L));
        assertThat(captor.getValue().periodEnd()).isEqualTo(Instant.ofEpochSecond(1798592000L));
        assertThat(captor.getValue().stripePriceId()).isNull();
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - the paid invoice names the price charged, in either API shape")
    void paidInvoiceCarriesThePriceChargedSoItsPlanVersionIsKnown() throws Exception {
        BillingAccount account = new BillingAccount("bistro", "owner", "bk", Instant.now(), "active", "cus_1",
                "sub_price", 0, 0, false, null, null, 0, 0);
        when(subscriptions.refreshSubscriptionReturning("sub_price")).thenReturn(Optional.of(account));
        deliver("{\"id\":\"evt_price_old\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\"in_price_old\",\"subscription\":\"sub_price\","
                + "\"amount_paid\":4900,\"currency\":\"eur\",\"lines\":{\"data\":[{\"price\":{\"id\":\"price_v1\"}}]}}}}");
        deliver("{\"id\":\"evt_price_new\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\"in_price_new\",\"subscription\":\"sub_price\","
                + "\"amount_paid\":4900,\"currency\":\"eur\",\"lines\":{\"data\":[{\"pricing\":{\"price_details\":{\"price\":\"price_v2\"}}}]}}}}");
        ArgumentCaptor<SubscriptionInvoicePaidEvent> captor = ArgumentCaptor.forClass(SubscriptionInvoicePaidEvent.class);
        verify(invoicePaidPort, org.mockito.Mockito.times(2)).onInvoicePaid(captor.capture());
        assertThat(captor.getAllValues()).extracting(SubscriptionInvoicePaidEvent::stripePriceId).containsExactly("price_v1", "price_v2");
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - J52 a refunded subscription charge gets a corrective invoice")
    void refundedSubscriptionChargeIsHandedToTheCorrectiveInvoice() throws Exception {
        deliver("{\"id\":\"evt_ref\",\"type\":\"charge.refunded\",\"data\":{\"object\":{\"id\":\"ch_1\",\"invoice\":\"in_1\",\"amount_refunded\":4900}}}");
        verify(refunds).onChargeRefunded("in_1", "ch_1", 4900L);
        verify(stripeService, never()).invoiceOfCharge(anyString());

        // Newer API versions leave the invoice out: it is read from Stripe; a diner order has none
        when(stripeService.invoiceOfCharge("ch_2")).thenReturn("in_2");
        deliver("{\"id\":\"evt_ref2\",\"type\":\"charge.refunded\",\"data\":{\"object\":{\"id\":\"ch_2\",\"amount_refunded\":1000}}}");
        verify(refunds).onChargeRefunded("in_2", "ch_2", 1000L);
        when(stripeService.invoiceOfCharge("ch_order")).thenReturn("");
        deliver("{\"id\":\"evt_ref3\",\"type\":\"charge.refunded\",\"data\":{\"object\":{\"id\":\"ch_order\",\"amount_refunded\":1200}}}");
        deliver("{\"id\":\"evt_ref4\",\"type\":\"charge.refunded\",\"data\":{\"object\":{\"id\":\"ch_null\",\"invoice\":null,\"amount_refunded\":1200}}}");
        verify(refunds, never()).onChargeRefunded(anyString(), eq("ch_order"), anyLong());
        verify(refunds, never()).onChargeRefunded(anyString(), eq("ch_null"), anyLong());
        verify(stripeService, never()).invoiceOfCharge("ch_null");
        // Connected restaurants' refunds are theirs
        deliver("{\"id\":\"evt_ref5\",\"account\":\"acct_r\",\"type\":\"charge.refunded\",\"data\":{\"object\":{\"id\":\"ch_c\",\"invoice\":\"in_c\",\"amount_refunded\":100}}}");
        verify(refunds, never()).onChargeRefunded(eq("in_c"), anyString(), anyLong());
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - J52 a credit note gets a corrective invoice with its refunded part")
    void creditNoteIsHandedToTheCorrectiveInvoice() throws Exception {
        deliver("{\"id\":\"evt_cn\",\"type\":\"credit_note.created\",\"data\":{\"object\":{\"id\":\"cn_1\",\"invoice\":\"in_1\",\"total\":4900,"
                + "\"refunds\":[{\"refund\":\"re_1\",\"amount_refunded\":3000}]}}}");
        verify(refunds).onCreditNote("in_1", "cn_1", 4900L, 3000L);
        // Older API versions name one refund: its real amount is read from Stripe, so a mixed credit note
        // (part card refund, part customer balance) counts only what went back to the card
        when(stripeService.creditNoteRefundCents("cn_2")).thenReturn(2500L);
        deliver("{\"id\":\"evt_cn2\",\"type\":\"credit_note.created\",\"data\":{\"object\":{\"id\":\"cn_2\",\"invoice\":\"in_2\",\"total\":4900,"
                + "\"refund\":\"re_2\",\"out_of_band_amount\":0,\"customer_balance_transaction\":\"cbtxn_2\"}}}");
        verify(refunds).onCreditNote("in_2", "cn_2", 4900L, 2500L);
        deliver("{\"id\":\"evt_cn3\",\"type\":\"credit_note.created\",\"data\":{\"object\":{\"id\":\"cn_3\",\"invoice\":\"in_3\",\"total\":4900}}}");
        verify(refunds).onCreditNote("in_3", "cn_3", 4900L, 0L);
    }

    @Test
    @DisplayName("POST /api/webhooks/stripe - J52 a refund Brasatech cannot invoice yet fails the webhook so Stripe retries")
    void aRefundOfAnInvoiceNotIssuedYetFailsTheWebhookAndReleasesItsClaim() throws Exception {
        org.mockito.Mockito.doThrow(new es.brasatech.fastbite.application.billing.BrasatechInvoiceService.NotInvoicedYetException("in_9"))
                .when(refunds).onChargeRefunded("in_9", "ch_9", 4900L);
        String payload = "{\"id\":\"evt_ref9\",\"type\":\"charge.refunded\",\"data\":{\"object\":{\"id\":\"ch_9\",\"invoice\":\"in_9\",\"amount_refunded\":4900}}}";
        when(stripeService.constructEvent(any(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Event.GSON.fromJson(payload, Event.class));
        mockMvc.perform(post("/api/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isInternalServerError());
        verify(webhookEvents).release("evt_ref9");
        verify(webhookEvents, never()).markProcessed(eq("evt_ref9"), any());
    }
}
