package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.office.ProductService;
import es.brasatech.fastbite.application.platform.LinkSignature;
import es.brasatech.fastbite.application.platform.LinkedLocationService;
import es.brasatech.fastbite.application.platform.OwnerDeletionPort;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OwnerDeletionLinkControllerTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final String VERSION = "1.0.0";
    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");

    private TenantLocationService tenantLocationService;
    private InMemoryWatermarkOwnerDeletionPort ownerDeletionPort;
    private LinkController controller;

    @BeforeEach
    void setUp() {
        PlatformEnvironment sandbox = new PlatformEnvironment("sandbox");
        PlatformLink linkedSandbox = new PlatformLink(sandbox, "https://prod.example", "", SECRET, false);
        tenantLocationService = mock(TenantLocationService.class);
        TenantDeletionPort deletionPort = mock(TenantDeletionPort.class);
        when(deletionPort.isProtectedTenant(anyString())).thenReturn(false);

        ownerDeletionPort = new InMemoryWatermarkOwnerDeletionPort();
        controller = new LinkController(
                sandbox,
                linkedSandbox,
                mock(LinkedLocationService.class),
                mock(PasswordEncoder.class),
                new ObjectMapper(),
                VERSION,
                tenantLocationService,
                mock(ProductService.class),
                mock(TenantBackupRestorePort.class),
                deletionPort,
                null, null, null, null, null, null,
                Clock.fixed(NOW, ZoneOffset.UTC),
                "Europe/Madrid");
        controller.setOwnerDeletionPort(ownerDeletionPort);
    }

    @Test
    void undoThenOlderHideReturnsIgnoredStaleHideAndLocationIsNotPendingDelete() {
        TenantLocation activeLoc = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null);
        when(tenantLocationService.getLocationsByOwner("alice")).thenReturn(List.of(activeLoc));

        ResponseEntity<Map<String, String>> undoRes = callOwnerDeletion("{\"ownerUsername\":\"alice\",\"action\":\"UNDO\",\"seq\":10}");
        assertThat(undoRes.getStatusCode().value()).isEqualTo(200);
        assertThat(undoRes.getBody()).containsEntry("status", "undo");

        ResponseEntity<Map<String, String>> staleHideRes = callOwnerDeletion(
                "{\"ownerUsername\":\"alice\",\"action\":\"HIDE\",\"seq\":5,\"eraseAfter\":\"" + NOW.plus(7, ChronoUnit.DAYS) + "\"}");
        assertThat(staleHideRes.getStatusCode().value()).isEqualTo(200);
        assertThat(staleHideRes.getBody()).containsEntry("status", "ignored_stale_hide");
        verify(tenantLocationService, never()).markPendingDelete(anyString(), anyString(), any(), any());
    }

    @Test
    void hideThenOlderUndoReturnsIgnoredStaleUndoAndLocationStaysPendingDelete() {
        TenantLocation activeLoc = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null);
        TenantLocation hiddenLoc = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null, null, false, false, null,
                NOW, NOW.plus(7, ChronoUnit.DAYS));
        when(tenantLocationService.getLocationsByOwner("alice"))
                .thenReturn(List.of(activeLoc))
                .thenReturn(List.of(hiddenLoc));

        ResponseEntity<Map<String, String>> hideRes = callOwnerDeletion(
                "{\"ownerUsername\":\"alice\",\"action\":\"HIDE\",\"seq\":10,\"eraseAfter\":\"" + NOW.plus(7, ChronoUnit.DAYS) + "\"}");
        assertThat(hideRes.getStatusCode().value()).isEqualTo(200);
        assertThat(hideRes.getBody()).containsEntry("status", "hide");
        verify(tenantLocationService).markPendingDelete(anyString(), anyString(), any(), any());

        ResponseEntity<Map<String, String>> staleUndoRes = callOwnerDeletion("{\"ownerUsername\":\"alice\",\"action\":\"UNDO\",\"seq\":5}");
        assertThat(staleUndoRes.getStatusCode().value()).isEqualTo(200);
        assertThat(staleUndoRes.getBody()).containsEntry("status", "ignored_stale_undo");
        verify(tenantLocationService, never()).clearPendingDelete(anyString());
    }

    private ResponseEntity<Map<String, String>> callOwnerDeletion(String jsonBody) {
        byte[] content = jsonBody.getBytes(StandardCharsets.UTF_8);
        String sig = LinkSignature.header(SECRET, NOW, content);
        return controller.propagateOwnerDeletion(content, sig, VERSION);
    }

    private static final class InMemoryWatermarkOwnerDeletionPort implements OwnerDeletionPort {
        private final Map<String, Long> watermarks = new HashMap<>();

        @Override
        public void recordSandboxUndoWatermark(String ownerUsername, long seq, Instant now) {
            watermarks.merge(ownerUsername, seq, Math::max);
        }

        @Override
        public long findSandboxUndoWatermark(String ownerUsername) {
            return watermarks.getOrDefault(ownerUsername, 0L);
        }

        @Override public boolean ownerExists(String ownerUsername) { return false; }
        @Override public Optional<PendingOwnerDeletion> findPending(String ownerUsername) { return Optional.empty(); }
        @Override public List<PendingOwnerDeletion> listPending() { return List.of(); }
        @Override public void scheduleDeletion(String o, String r, String re, Instant rq, Instant e) {}
        @Override public boolean cancelDeletion(String o, Instant n) { return false; }
        @Override public List<PendingOwnerDeletion> dueForErase(Instant n, int l) { return List.of(); }
        @Override public boolean claimForErase(String o, String t, Instant n, Instant l) { return false; }
        @Override public void releaseClaim(String o, String t) {}
        @Override public boolean eraseClaimedOwnerAccount(String o, String t, Instant e) { return false; }
        @Override public void eraseOwnerAccount(String o) {}
    }
}
