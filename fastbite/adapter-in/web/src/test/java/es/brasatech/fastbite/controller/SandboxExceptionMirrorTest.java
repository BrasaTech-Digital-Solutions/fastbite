package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.office.ProductService;
import es.brasatech.fastbite.application.platform.LinkSignature;
import es.brasatech.fastbite.application.platform.LinkedLocationService;
import es.brasatech.fastbite.application.platform.PendingSandboxExceptionSyncPort;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxExceptionSyncService;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.application.tenant.AdminExceptionStore;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SandboxExceptionMirrorTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final String VERSION = "admin-exceptions";
    private static final Instant NOW = Instant.parse("2026-11-27T12:00:00Z");

    @Test
    void linkedSandboxAcceptsSignedOwnerAndLocationMirrorAndRefusesForgedOrProductionCalls() {
        var sandboxEnv = new PlatformEnvironment("sandbox");
        var sandboxLink = new PlatformLink(sandboxEnv, "https://fastbite.example", "", SECRET, false);
        var store = new InMemoryExceptionStore();
        var locations = mock(TenantLocationService.class);
        when(locations.getLocation("sharedshop"))
                .thenReturn(Optional.of(new TenantLocation("1", "ana", "sharedshop", "RESTAURANT", null)));
        when(locations.getLocation("prodonly")).thenReturn(Optional.empty());

        var controller = new LinkController(
                sandboxEnv, sandboxLink, mock(LinkedLocationService.class), mock(PasswordEncoder.class),
                new ObjectMapper(), VERSION, locations, mock(ProductService.class),
                mock(TenantBackupRestorePort.class), null, null, store,
                Clock.fixed(NOW, ZoneOffset.UTC), "Europe/Madrid");

        UUID ownerExId = UUID.randomUUID();
        byte[] ownerPayload = ("""
                {"id":"%s","type":"LEGAL_HOLD","targetType":"OWNER","targetId":"ana",
                 "reason":"Legal dispute","createdBy":"admin","createdAt":"%s"}
                """).formatted(ownerExId, NOW).getBytes(StandardCharsets.UTF_8);

        // 1. Unsigned / forged signature is refused with 401
        assertThat(controller.mirrorAdminExceptionUpsert(ownerPayload, null, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controller.mirrorAdminExceptionUpsert(ownerPayload, "t=1,v1=forged", VERSION).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(store.findAll()).isEmpty();

        // 2. Wrong version is refused with 409
        String validSig = LinkSignature.header(SECRET, NOW, ownerPayload);
        assertThat(controller.mirrorAdminExceptionUpsert(ownerPayload, validSig, "other-version").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        // 3. Valid signed OWNER exception is mirrored idempotently by UUID
        assertThat(controller.mirrorAdminExceptionUpsert(ownerPayload, validSig, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(controller.mirrorAdminExceptionUpsert(ownerPayload, validSig, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(store.findAll()).hasSize(1);
        assertThat(store.findById(ownerExId)).isPresent();

        // 4. Signed removal mirrors cleanly
        byte[] removePayload = ("""
                {"id":"%s","removedBy":"admin","removedAt":"%s"}
                """).formatted(ownerExId, NOW.plusSeconds(60)).getBytes(StandardCharsets.UTF_8);
        String removeSig = LinkSignature.header(SECRET, NOW, removePayload);
        assertThat(controller.mirrorAdminExceptionRemove(removePayload, "bad-sig", VERSION).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controller.mirrorAdminExceptionRemove(removePayload, removeSig, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(store.findById(ownerExId).orElseThrow().removedBy()).isEqualTo("admin");

        // 5. LOCATION exception mirrored when location exists in sandbox, skipped when prod-only
        UUID sharedId = UUID.randomUUID();
        byte[] sharedPayload = ("""
                {"id":"%s","type":"PRUNING_EXEMPT","targetType":"LOCATION","targetId":"sharedshop",
                 "intValue":180,"reason":"Pilot","createdBy":"admin","createdAt":"%s"}
                """).formatted(sharedId, NOW).getBytes(StandardCharsets.UTF_8);
        assertThat(controller.mirrorAdminExceptionUpsert(sharedPayload, LinkSignature.header(SECRET, NOW, sharedPayload), VERSION).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(store.findById(sharedId)).isPresent();

        UUID prodOnlyId = UUID.randomUUID();
        byte[] prodOnlyPayload = ("""
                {"id":"%s","type":"PRUNING_EXEMPT","targetType":"LOCATION","targetId":"prodonly",
                 "reason":"Prod only","createdBy":"admin","createdAt":"%s"}
                """).formatted(prodOnlyId, NOW).getBytes(StandardCharsets.UTF_8);
        var prodOnlyResp = controller.mirrorAdminExceptionUpsert(prodOnlyPayload, LinkSignature.header(SECRET, NOW, prodOnlyPayload), VERSION);
        assertThat(prodOnlyResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(store.findById(prodOnlyId)).isEmpty();

        // 6. Production refuses mirror endpoints with 404 (sandbox never writes to production!)
        var prodEnv = new PlatformEnvironment("production");
        var prodLink = new PlatformLink(prodEnv, "https://sandbox.example", "", SECRET, false);
        var prodController = new LinkController(
                prodEnv, prodLink, mock(LinkedLocationService.class), mock(PasswordEncoder.class),
                new ObjectMapper(), VERSION, locations, mock(ProductService.class),
                mock(TenantBackupRestorePort.class), null, null, store,
                Clock.fixed(NOW, ZoneOffset.UTC), "Europe/Madrid");
        assertThat(prodController.mirrorAdminExceptionUpsert(ownerPayload, validSig, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(prodController.mirrorAdminExceptionRemove(removePayload, removeSig, VERSION).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void syncServiceMirrorsImmediatelyAndQueuesRetryOnFailure() {
        var prodEnv = new PlatformEnvironment("production");
        var prodLink = new PlatformLink(prodEnv, "https://sandbox.example", "", SECRET, false);
        var sandboxLink = mock(SandboxLinkPort.class);
        var pending = mock(PendingSandboxExceptionSyncPort.class);
        var store = new InMemoryExceptionStore();
        var sync = new SandboxExceptionSyncService(prodLink, sandboxLink, pending, store, Clock.fixed(NOW, ZoneOffset.UTC));

        AdminException ownerHold = new AdminException(
                UUID.randomUUID(), AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.OWNER,
                "ana", null, "Dispute", "admin", NOW, null, null, null);
        store.save(ownerHold);

        // Immediate success
        assertThat(sync.mirrorCreateNowOrEnqueue(ownerHold)).isTrue();
        verify(sandboxLink).mirrorExceptionCreate(ownerHold);
        verify(pending).markDone(ownerHold.id());

        // Failure on remove queues retry
        AdminException removed = new AdminException(
                ownerHold.id(), ownerHold.type(), ownerHold.targetType(), ownerHold.targetId(),
                null, ownerHold.reason(), ownerHold.createdBy(), ownerHold.createdAt(),
                null, "admin", NOW.plusSeconds(30));
        doThrow(new SandboxLinkPort.Unavailable("sandbox down"))
                .when(sandboxLink).mirrorExceptionRemove(eq(ownerHold.id()), eq("admin"), eq(NOW.plusSeconds(30)));
        assertThat(sync.mirrorRemoveNowOrEnqueue(removed)).isFalse();
        verify(pending).enqueue(eq(ownerHold.id()), eq(PendingSandboxExceptionSyncPort.Action.REMOVE), any(), eq(NOW), any());

        // Standalone production never calls sandboxLink
        var standaloneLink = new PlatformLink(prodEnv, "", "", "", true);
        var standaloneSync = new SandboxExceptionSyncService(standaloneLink, sandboxLink, pending, store, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(standaloneSync.mirrorCreateNowOrEnqueue(ownerHold)).isFalse();
        verify(sandboxLink, never()).mirrorExceptionCreate(argNotSame(ownerHold));
    }

    private static AdminException argNotSame(AdminException ex) {
        return argThat(other -> other != null && !other.id().equals(ex.id()));
    }

    private static final class InMemoryExceptionStore implements AdminExceptionStore {
        private final List<AdminException> items = new ArrayList<>();

        @Override
        public AdminException save(AdminException exception) {
            items.add(exception);
            return exception;
        }

        @Override
        public Optional<AdminException> findById(UUID id) {
            return items.stream().filter(e -> e.id().equals(id)).findFirst();
        }

        @Override
        public boolean markRemoved(UUID id, String removedBy, Instant removedAt) {
            for (int i = 0; i < items.size(); i++) {
                AdminException e = items.get(i);
                if (e.id().equals(id) && e.removedAt() == null) {
                    items.set(i, new AdminException(
                            e.id(), e.type(), e.targetType(), e.targetId(), e.intValue(),
                            e.reason(), e.createdBy(), e.createdAt(), e.expiresAt(), removedBy, removedAt));
                    return true;
                }
            }
            return false;
        }

        @Override public List<AdminException> findAll() { return List.copyOf(items); }
        @Override public List<AdminException> findActive(Instant now) { return items.stream().filter(e -> e.isActive(now)).toList(); }
        @Override public List<AdminException> findActiveForTarget(AdminExceptionTargetType t, String id, Instant now) { return List.of(); }
        @Override public List<AdminException> findActiveByType(AdminExceptionType t, Instant now) { return List.of(); }
    }
}
