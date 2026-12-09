package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.TestConfig;
import es.brasatech.fastbite.application.order.OrderNumberService;
import es.brasatech.fastbite.application.order.OrderPricingService;
import es.brasatech.fastbite.application.order.OrderService;
import es.brasatech.fastbite.application.settings.RestaurantSettingsService;
import es.brasatech.fastbite.application.table.TableService;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.order.Order;
import es.brasatech.fastbite.domain.order.OrderChannel;
import es.brasatech.fastbite.domain.order.OrderPaymentStatus;
import es.brasatech.fastbite.domain.order.OrderStatus;
import es.brasatech.fastbite.domain.order.ServiceType;
import es.brasatech.fastbite.security.SecurityConfig;
import es.brasatech.fastbite.service.OrderCheckoutService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = OrderController.class)
@ContextConfiguration(classes = {
        TestConfig.class,
        OrderController.class,
        SecurityConfig.class,
        es.brasatech.fastbite.config.TenantRoutingResolver.class,
        es.brasatech.fastbite.config.WebConfig.class
})
class OrderStatusEndpointTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private OrderService orderService;
    @MockitoBean
    private OrderNumberService orderNumberService;
    @MockitoBean
    private OrderPricingService orderPricingService;
    @MockitoBean
    private TableService tableService;
    @MockitoBean
    private RestaurantSettingsService settingsService;
    @MockitoBean
    private OrderCheckoutService orderCheckoutService;
    @MockitoBean
    private TenantLocationService tenantLocationService;

    @org.junit.jupiter.api.BeforeEach
    void restaurantsExist() {
        es.brasatech.fastbite.config.RegisteredTenants.all(tenantLocationService);
    }
    @MockitoBean
    private es.brasatech.fastbite.service.OrderLiveEventService orderLiveEventService;

    @Test
    void guestSeesTheStatusOfTheOrderInTheirSession() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        when(orderService.findById("order-7")).thenReturn(Optional.of(new Order(List.of(), 7, "order-7", now, now,
                OrderStatus.PROCESSING, BigDecimal.TEN, null, OrderPaymentStatus.UNPAID, OrderChannel.TABLE, "es", null, "Ana", ServiceType.DINE_IN)));
        MockHttpSession session = new MockHttpSession();
        session.setAttribute("orderId", "order-7");

        mockMvc.perform(get("/kebab/api/order-status").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSING"));
    }

    @Test
    void guestWithoutAnOrderGetsNotFound() throws Exception {
        mockMvc.perform(get("/api/order-status"))
                .andExpect(status().isNotFound());
    }

    @Test
    void comingBackFromStripeOnlyTheSessionsOwnCheckoutIsChecked() throws Exception {
        Order order = new Order(List.of(), 8, OrderPaymentStatus.PAID, OrderChannel.ONLINE, "en", null, "Marta",
                ServiceType.TAKEAWAY);
        when(orderService.findById("order-8")).thenReturn(Optional.of(order));
        when(orderCheckoutService.confirmReturn("cs_paid")).thenReturn(true);
        MockHttpSession session = new MockHttpSession();
        session.setAttribute("orderId", "order-8");
        session.setAttribute("guestCheckoutOrder", "order-8");
        session.setAttribute("guestCheckoutSession", "cs_paid");

        mockMvc.perform(get("/kebab/order-confirmation").session(session).param("session_id", "cs_paid"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("class=\"notice payment-result notice-success\"")))
                .andExpect(content().string(containsString("id=\"guest-ticket\"")));
        mockMvc.perform(get("/kebab/order-confirmation").session(session).param("session_id", "cs_other"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("id=\"paymentResult\""))));
        verify(orderCheckoutService, never()).confirmReturn("cs_other");
    }

    @Test
    void pendingCheckoutDoesNotSayThatTheOrderIsBeingPrepared() throws Exception {
        Order order = new Order(List.of(), 8, OrderPaymentStatus.UNPAID, OrderChannel.ONLINE, "en", null, "Marta",
                ServiceType.TAKEAWAY);
        when(orderService.findById("order-8")).thenReturn(Optional.of(order));
        MockHttpSession session = new MockHttpSession();
        session.setAttribute("orderId", "order-8");
        session.setAttribute("guestCheckoutOrder", "order-8");
        session.setAttribute("guestCheckoutSession", "cs_open");
        // Opening checkout is not a payment: only its matching return may show pending.
        mockMvc.perform(get("/kebab/order-confirmation").session(session))
                .andExpect(status().isFound()).andExpect(redirectedUrl("/kebab/select-payment"));
        mockMvc.perform(get("/kebab/order-confirmation").session(session).param("session_id", "cs_other"))
                .andExpect(status().isFound()).andExpect(redirectedUrl("/kebab/select-payment"));
        mockMvc.perform(get("/kebab/order-confirmation").session(session).param("session_id", "cs_open"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"order-success-title\" hidden=\"hidden\"")))
                .andExpect(content().string(containsString("id=\"guest-ticket\"")));
    }

    @Test
    void stripeReturnRestoresAnExpiredGuestSession() throws Exception {
        Order order = new Order(List.of(), 42, OrderPaymentStatus.PAID, OrderChannel.ONLINE, "en", null, "Marta", ServiceType.TAKEAWAY);
        when(orderCheckoutService.recoverReturn("cs_paid")).thenReturn(Optional.of(order));
        when(orderCheckoutService.confirmReturn("cs_paid")).thenReturn(true);
        when(orderService.findById(order.id())).thenReturn(Optional.of(order));
        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(get("/kebab/order-confirmation").session(session).param("session_id", "cs_paid"))
                .andExpect(status().isOk()).andExpect(content().string(containsString("id=\"guest-ticket\"")))
                .andExpect(content().string(containsString(">42</h1>")));
        assertThat(session.getAttribute("orderId")).isEqualTo(order.id());
        assertThat(session.getAttribute("orderTenant")).isEqualTo("kebab");
        assertThat(session.getAttribute("guestCheckoutOrder")).isEqualTo(order.id());
        assertThat(session.getAttribute("guestCheckoutSession")).isEqualTo("cs_paid");
        verify(orderCheckoutService).confirmReturn("cs_paid");
    }

    @Test
    void unknownReturnDoesNotRestoreAnyGuestOrder() throws Exception {
        when(orderCheckoutService.recoverReturn("unknown")).thenReturn(Optional.empty());
        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(get("/kebab/order-confirmation").session(session).param("session_id", "unknown"))
                .andExpect(status().isOk()).andExpect(content().string(not(containsString("id=\"guest-ticket\""))));
        assertThat(session.getAttribute("orderId")).isNull();
        verify(orderCheckoutService, never()).confirmReturn("unknown");
    }

    @Test
    void anOnlineTakeawayOrderIsNotConfirmedUntilItIsPaid() throws Exception {
        Order takeaway = new Order(List.of(), 8, OrderPaymentStatus.UNPAID, OrderChannel.ONLINE, "en", null, "Marta",
                ServiceType.TAKEAWAY);
        when(orderService.findById("order-8")).thenReturn(Optional.of(takeaway));
        MockHttpSession session = new MockHttpSession();
        session.setAttribute("orderId", "order-8");

        mockMvc.perform(get("/kebab/order-confirmation").session(session))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/kebab/select-payment"));

        when(orderService.findById("order-8")).thenReturn(Optional.of(takeaway.setPaymentStatus(OrderPaymentStatus.PAID)));
        mockMvc.perform(get("/kebab/order-confirmation").session(session))
                .andExpect(status().isOk());
    }

    @Test
    void guestsCannotListTheKitchenOrders() throws Exception {
        mockMvc.perform(post("/api/order").with(csrf()))
                .andExpect(status().isFound()); // sent to login
        mockMvc.perform(post("/kebab/api/order").with(csrf()))
                .andExpect(status().isFound());
    }

    @Test
    void staffCanFetchOrdersWithTenantPrefix() throws Exception {
        when(orderService.getAllOrder()).thenReturn(List.of());
        var authorities = org.springframework.security.core.authority.AuthorityUtils.createAuthorityList("ROLE_CASHIER");
        var tenantUser = new es.brasatech.fastbite.security.TenantUser("cashier", "pass", true, authorities, "kebab");
        var auth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(tenantUser, null, authorities);

        mockMvc.perform(post("/kebab/api/order").with(csrf()).with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication(auth)))
                .andExpect(status().isOk())
                .andExpect(content().string("[]"));
    }

    @Test
    void sseEndpointsSetNoBufferingHeadersAndFlushInitialHandshake() throws Exception {
        var realService = new es.brasatech.fastbite.service.OrderLiveEventService();
        when(orderLiveEventService.subscribeOrder("order-9")).thenAnswer(inv -> {
            var emitter = realService.subscribeOrder("order-9");
            emitter.complete();
            return emitter;
        });
        when(orderLiveEventService.subscribeTenant("kebab")).thenAnswer(inv -> {
            var emitter = realService.subscribeTenant("kebab");
            emitter.complete();
            return emitter;
        });

        MockHttpSession session = new MockHttpSession();
        session.setAttribute("orderId", "order-9");
        var guestMvcResult = mockMvc.perform(get("/kebab/api/order-status/live").session(session))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Cache-Control", "no-cache, no-transform"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("X-Accel-Buffering", "no"))
                .andReturn();
        assertThat(guestMvcResult.getResponse().getContentAsString())
                .contains(":connected")
                .contains("event:connected")
                .contains("order-9");

        var authorities = org.springframework.security.core.authority.AuthorityUtils.createAuthorityList("ROLE_CASHIER");
        var tenantUser = new es.brasatech.fastbite.security.TenantUser("cashier", "pass", true, authorities, "kebab");
        var auth = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(tenantUser, null, authorities);
        var staffMvcResult = mockMvc.perform(get("/kebab/api/orders/live")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication(auth)))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Cache-Control", "no-cache, no-transform"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("X-Accel-Buffering", "no"))
                .andReturn();
        assertThat(staffMvcResult.getResponse().getContentAsString())
                .contains(":connected")
                .contains("event:connected")
                .contains("kebab");
    }
}
