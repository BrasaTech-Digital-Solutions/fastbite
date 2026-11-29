package es.brasatech.fastbite.controller;

import com.stripe.model.Event;
import es.brasatech.fastbite.application.mail.ContractLifecycleMailPort;
import es.brasatech.fastbite.application.office.PasswordRecoveryService;
import es.brasatech.fastbite.application.office.ProductService;
import es.brasatech.fastbite.application.platform.LinkSignature;
import es.brasatech.fastbite.application.platform.LinkedLocationService;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxDeletionSyncService;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.AdminExceptionStore;
import es.brasatech.fastbite.application.tenant.BillingPort;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.OwnerSetupService;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.tenant.TenantRegistrationPort;
import es.brasatech.fastbite.application.tenant.TenantSignupService;
import es.brasatech.fastbite.config.TenantRoutingResolver;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import es.brasatech.fastbite.security.AccountSessionInvalidator;
import es.brasatech.fastbite.service.ContractLifecycleJob;
import es.brasatech.fastbite.service.OrderCheckoutService;
import es.brasatech.fastbite.service.StripeService;
import org.junit.jupiter.api.Test;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.ui.ConcurrentModel;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SyncAuditWebTest {

    private static final String SECRET = "s".repeat(32);
    private static final String VERSION = "1.0.0";
    private static final Instant T0 = Instant.parse("2026-07-01T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(T0, ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final PlatformEnvironment PROD = new PlatformEnvironment("production");
    private static final PlatformEnvironment SANDBOX = new PlatformEnvironment("sandbox");

    private static TenantLocation loc(String id, String owner, String tenant) {
        return new TenantLocation(id, owner, tenant, "RESTAURANT", null);
    }

    @Test
    void linkControllerHandlesOwnerProfilePromotionClearDeleteCleanupAndExceptionConflict() {
        PlatformLink linkedSandbox = new PlatformLink(SANDBOX, "https://prod.example", "", SECRET, false);
        TenantLocationService locations = mock(TenantLocationService.class);
        TenantDeletionPort deletionPort = mock(TenantDeletionPort.class);
        AdminExceptionStore exceptionStore = mock(AdminExceptionStore.class);
        TenantRegistrationPort registrationPort = mock(TenantRegistrationPort.class);
        SandboxPruningService pruningService = mock(SandboxPruningService.class);

        LinkController controller = new LinkController(
                SANDBOX, linkedSandbox, mock(LinkedLocationService.class),
                mock(PasswordEncoder.class), JSON, VERSION, locations, mock(ProductService.class),
                mock(TenantBackupRestorePort.class), deletionPort, mock(TenantRoutingResolver.class),
                exceptionStore, null, registrationPort, pruningService, FIXED_CLOCK, "Europe/Madrid");

        // 1. POST /internal/link/owner-profile syncs owner contact, refuses unsigned (401) and version mismatch (409)
        byte[] profileBody = ("{\"ownerUsername\":\"ana\",\"fullName\":\"Ana\",\"email\":\"ana@example.test\","
                + "\"emailVerifiedAt\":\"" + T0 + "\",\"language\":\"es\"}").getBytes(StandardCharsets.UTF_8);
        assertThat(controller.ownerProfile(profileBody, null, VERSION).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controller.ownerProfile(profileBody, LinkSignature.header(SECRET, T0, profileBody), "0.0.0").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        var profileResp = controller.ownerProfile(profileBody, LinkSignature.header(SECRET, T0, profileBody), VERSION);
        assertThat(profileResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(registrationPort).syncOwnerContact("ana", "Ana", "ana@example.test", T0, "es");

        // 2. POST /internal/link/promotion-recorded with blank bundleHash clears hash (Promotion Undo)
        when(locations.getLocation("bistro")).thenReturn(Optional.of(loc("1", "ana", "bistro")));
        when(locations.isOwnerOf("ana", "bistro")).thenReturn(true);
        byte[] clearBody = "{\"tenantId\":\"bistro\",\"ownerUsername\":\"ana\",\"bundleHash\":\"\"}".getBytes(StandardCharsets.UTF_8);
        var clearResp = controller.promotionRecorded(clearBody, LinkSignature.header(SECRET, T0, clearBody), VERSION);
        assertThat(clearResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(pruningService).clearPromotedBundleHash("bistro");

        // 3. POST /internal/link/delete-location purges pruning state & archives
        byte[] delBody = "{\"tenantId\":\"bistro\",\"ownerUsername\":\"ana\"}".getBytes(StandardCharsets.UTF_8);
        var delResp = controller.deleteLocation(delBody, LinkSignature.header(SECRET, T0, delBody), VERSION);
        assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(deletionPort).deleteTenantCompletely("bistro");
        verify(pruningService).deleteState("bistro");

        // 4. POST /internal/link/admin-exceptions/upsert returns 409 Conflict for not-yet-provisioned location
        when(locations.getLocation("futureloc")).thenReturn(Optional.empty());
        byte[] exBody = ("{\"id\":\"" + UUID.randomUUID() + "\",\"type\":\"LEGAL_HOLD\",\"targetType\":\"LOCATION\","
                + "\"targetId\":\"FutureLoc\",\"reason\":\"Hold\",\"createdBy\":\"admin\",\"createdAt\":\"" + T0 + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        var exResp = controller.mirrorAdminExceptionUpsert(exBody, LinkSignature.header(SECRET, T0, exBody), VERSION);
        assertThat(exResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        verify(exceptionStore, never()).upsertMirrored(any());
    }

    @Test
    void productionLocationStatusIncludesLegalHoldAndPruningExempt() {
        PlatformLink linkedProd = new PlatformLink(PROD, "https://sandbox.example", "", SECRET, false);
        TenantLocationService locations = mock(TenantLocationService.class);
        AdminExceptionService exceptionService = mock(AdminExceptionService.class);
        when(locations.getLocation("bistro")).thenReturn(Optional.of(loc("1", "ana", "bistro")));
        when(locations.isOwnerOf("ana", "bistro")).thenReturn(true);
        when(exceptionService.isUnderLegalHold("bistro", "ana")).thenReturn(true);
        when(exceptionService.isPruningExempt("bistro", "ana")).thenReturn(true);

        LinkController controller = new LinkController(
                PROD, linkedProd, mock(LinkedLocationService.class),
                mock(PasswordEncoder.class), JSON, VERSION, locations, mock(ProductService.class),
                mock(TenantBackupRestorePort.class), null, null, null, exceptionService, null, null, FIXED_CLOCK, "Europe/Madrid");

        byte[] payload = LinkSignature.locationStatusPayload("ana", "bistro");
        var resp = controller.locationStatus("ana", "bistro", LinkSignature.header(SECRET, T0, payload), VERSION);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        SandboxLinkPort.ProductionLocationStatus status = (SandboxLinkPort.ProductionLocationStatus) resp.getBody();
        assertThat(status).isNotNull();
        assertThat(status.legalHold()).isTrue();
        assertThat(status.pruningExempt()).isTrue();
    }

    @Test
    void platformExceptionsControllerRejectsMutationsOnLinkedSandbox() {
        PlatformLink linkedSandbox = new PlatformLink(SANDBOX, "https://prod.example", "", SECRET, false);
        PlatformExceptionsController controller = new PlatformExceptionsController(
                mock(AdminExceptionService.class), mock(LocationLifecycleService.class), mock(TenantLocationService.class),
                null, SANDBOX, linkedSandbox,
                new PlatformAdmins("brasatech"), null, mock(MessageSource.class), FIXED_CLOCK, "Europe/Madrid");
        var auth = UsernamePasswordAuthenticationToken.authenticated(
                "brasatech", null, AuthorityUtils.createAuthorityList("ROLE_OWNER"));

        assertThatThrownBy(() -> controller.createException(
                "LEGAL_HOLD", "LOCATION", "bistro", null, null, "Hold", null, auth, new RedirectAttributesModelMap()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThatThrownBy(() -> controller.removeException(
                UUID.randomUUID(), null, auth, new RedirectAttributesModelMap()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void contractLifecycleJobNotifiesSandboxDeletionSyncOnAutoClose() {
        BillingPort billing = mock(BillingPort.class);
        TenantLocationService locations = mock(TenantLocationService.class);
        TenantBackupRestorePort backups = mock(TenantBackupRestorePort.class);
        TenantRoutingResolver resolver = mock(TenantRoutingResolver.class);
        SandboxDeletionSyncService deletionSync = mock(SandboxDeletionSyncService.class);

        BillingAccount ended = new BillingAccount(
                "bistro", "ana", "RESTAURANT", T0.minus(90, ChronoUnit.DAYS), "PAST_DUE",
                null, null, 0L, 0L, false, null, null, 0L, 0, null, false,
                T0.minus(65, ChronoUnit.DAYS), T0.minus(65, ChronoUnit.DAYS), T0.minus(38, ChronoUnit.DAYS),
                T0.minus(31, ChronoUnit.DAYS), null, null);
        TenantLocation bistro = loc("1", "ana", "bistro");
        when(billing.findAll()).thenReturn(List.of(ended));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(bistro));
        when(billing.updateLocked(eq("bistro"), any())).thenAnswer(inv -> {
            UnaryOperator<BillingAccount> fn = inv.getArgument(1);
            return fn.apply(ended);
        });

        ContractLifecycleJob job = new ContractLifecycleJob(
                billing, locations, backups, mock(ContractLifecycleMailPort.class),
                resolver, PROD, true, true, FIXED_CLOCK, deletionSync);
        job.run(T0.plus(4, ChronoUnit.MINUTES));

        verify(deletionSync).enqueueDelete("bistro", "ana");
    }

    @Test
    void linkControllerInvalidateOwnerSessionsIsIdempotentAndAuthChecked() {
        PlatformLink linkedSandbox = new PlatformLink(SANDBOX, "https://prod.example", "", SECRET, false);
        AccountSessionInvalidator invalidator = mock(AccountSessionInvalidator.class);
        LinkController controller = new LinkController(
                SANDBOX, linkedSandbox, mock(LinkedLocationService.class),
                mock(PasswordEncoder.class), JSON, VERSION, mock(TenantLocationService.class),
                mock(ProductService.class), mock(TenantBackupRestorePort.class),
                null, null, null, null, null, null, invalidator, FIXED_CLOCK, "Europe/Madrid");

        byte[] body = "{\"ownerUsername\":\"ana\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(controller.invalidateOwnerSessions(body, null, VERSION).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controller.invalidateOwnerSessions(body, LinkSignature.header(SECRET, T0, body), "0.0.0").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        var ok = controller.invalidateOwnerSessions(body, LinkSignature.header(SECRET, T0, body), VERSION);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(invalidator).invalidate("ana", null, null);
    }

    @Test
    void productionSetupHashChecksModeSignatureVersionLocationAndOwnership() {
        PlatformLink linkedProd = new PlatformLink(PROD, "https://sandbox.example", "", SECRET, false);
        PlatformLink standaloneProd = new PlatformLink(PROD, "", "", "", true);
        PlatformLink linkedSandbox = new PlatformLink(SANDBOX, "https://prod.example", "", SECRET, false);
        TenantLocationService locations = mock(TenantLocationService.class);
        TenantBackupRestorePort backups = mock(TenantBackupRestorePort.class);

        when(locations.getLocation("bistro")).thenReturn(Optional.of(loc("1", "ana", "bistro")));
        when(locations.getLocation("missing")).thenReturn(Optional.empty());
        when(locations.isOwnerOf("ana", "bistro")).thenReturn(true);
        when(locations.isOwnerOf("bob", "bistro")).thenReturn(false);
        when(backups.computeProductionBundleHash("bistro")).thenReturn("hash-abc");

        LinkController prodController = new LinkController(
                PROD, linkedProd, mock(LinkedLocationService.class),
                mock(PasswordEncoder.class), JSON, VERSION, locations, mock(ProductService.class),
                backups, null, null, null, null, null, null, FIXED_CLOCK, "Europe/Madrid");
        LinkController standaloneController = new LinkController(
                PROD, standaloneProd, mock(LinkedLocationService.class),
                mock(PasswordEncoder.class), JSON, VERSION, locations, mock(ProductService.class),
                backups, null, null, null, null, null, null, FIXED_CLOCK, "Europe/Madrid");
        LinkController sandboxController = new LinkController(
                SANDBOX, linkedSandbox, mock(LinkedLocationService.class),
                mock(PasswordEncoder.class), JSON, VERSION, locations, mock(ProductService.class),
                backups, null, null, null, null, null, null, FIXED_CLOCK, "Europe/Madrid");

        byte[] anaBody = "{\"tenantId\":\"bistro\",\"ownerUsername\":\"ana\"}".getBytes(StandardCharsets.UTF_8);
        String anaSig = LinkSignature.header(SECRET, T0, anaBody);
        // 1. unsigned -> 401
        assertThat(prodController.productionSetupHash(anaBody, null, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        // 2. wrong version -> 409
        assertThat(prodController.productionSetupHash(anaBody, anaSig, "0.0.0").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        // 3. not linked production -> 404 (standalone production & linked sandbox)
        assertThat(standaloneController.productionSetupHash(anaBody, anaSig, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(sandboxController.productionSetupHash(anaBody, anaSig, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // 4. unknown location -> 404
        byte[] missingBody = "{\"tenantId\":\"missing\",\"ownerUsername\":\"ana\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(prodController.productionSetupHash(missingBody, LinkSignature.header(SECRET, T0, missingBody), VERSION)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // 5. other owner -> 403
        byte[] bobBody = "{\"tenantId\":\"bistro\",\"ownerUsername\":\"bob\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(prodController.productionSetupHash(bobBody, LinkSignature.header(SECRET, T0, bobBody), VERSION)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // 6. valid signed request -> 200 with bundleHash
        var ok = prodController.productionSetupHash(anaBody, anaSig, VERSION);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("bundleHash", "hash-abc");
    }

    @Test
    void stripeWebhookIgnoresSubscriptionEventsInSandboxAndPasswordRecoveryGuardsLinkedSandbox() throws Exception {
        StripeService stripeService = mock(StripeService.class);
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        Event subEvent = mock(Event.class);
        when(subEvent.getType()).thenReturn("customer.subscription.updated");
        when(stripeService.constructEvent(anyString(), any())).thenReturn(subEvent);

        StripeWebhookController webhook = new StripeWebhookController(
                stripeService, subscriptions, mock(TenantSignupService.class),
                mock(OrderCheckoutService.class), mock(OwnerSetupService.class),
                mock(TenantLocationService.class), JSON, SANDBOX);
        var resp = webhook.handleStripeWebhook("{\"data\":{\"object\":{\"id\":\"sub_123\"}}}", "sig");
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(subscriptions, never()).refreshSubscription(anyString());

        PlatformLink linkedSandbox = new PlatformLink(SANDBOX, "https://prod.example", "", SECRET, false);
        PasswordRecoveryController recovery = new PasswordRecoveryController(
                mock(PasswordRecoveryService.class), mock(PasswordEncoder.class),
                mock(AccountSessionInvalidator.class), linkedSandbox);
        assertThat(recovery.forgot(new ConcurrentModel())).isEqualTo("redirect:https://prod.example/forgot-password");
        assertThatThrownBy(() -> recovery.request("ana@example.test", new ConcurrentModel()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
