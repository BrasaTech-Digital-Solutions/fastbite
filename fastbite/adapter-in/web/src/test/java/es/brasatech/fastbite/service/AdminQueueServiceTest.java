package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PendingSandboxDeletionPort;
import es.brasatech.fastbite.application.platform.PendingSandboxExceptionSyncPort;
import es.brasatech.fastbite.application.platform.PendingSandboxOwnerDeletionPort;
import es.brasatech.fastbite.application.platform.PendingSandboxSessionInvalidationPort;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxProvisioningPort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminQueueServiceTest {

    @Test
    void retryNowRunsInsideDeadlineAndAuditsBacklogChange() {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink linked = new PlatformLink(prod, "https://sandbox.example", "", "0123456789abcdef0123456789abcdef", false);

        PendingSandboxDeletionPort deletionPort = mock(PendingSandboxDeletionPort.class);
        SandboxDeletionSyncJob deletionJob = mock(SandboxDeletionSyncJob.class);
        AdminAuditPort auditPort = mock(AdminAuditPort.class);

        when(deletionPort.countPending()).thenReturn(3L, 1L);

        AdminQueueService service = new AdminQueueService(
                linked,
                deletionPort,
                mock(SandboxProvisioningPort.class),
                mock(PendingSandboxExceptionSyncPort.class),
                mock(PendingSandboxSessionInvalidationPort.class),
                mock(PendingSandboxOwnerDeletionPort.class),
                deletionJob,
                mock(SandboxProvisioningJob.class),
                mock(SandboxExceptionSyncJob.class),
                mock(SandboxSessionInvalidationJob.class),
                mock(SandboxOwnerDeletionSyncJob.class),
                auditPort,
                clock);

        AdminQueueService.RetryOutcome outcome = service.retryNow(AdminQueueService.QUEUE_DELETION, "brasatech");

        assertThat(outcome.beforeBacklog()).isEqualTo(3L);
        assertThat(outcome.afterBacklog()).isEqualTo(1L);

        ArgumentCaptor<Instant> deadlineCap = ArgumentCaptor.forClass(Instant.class);
        verify(deletionJob).run(deadlineCap.capture());
        assertThat(deadlineCap.getValue()).isEqualTo(now.plus(VerifactuSubmissionJob.TIME_BUDGET));

        verify(auditPort).record(
                eq("brasatech"),
                eq("RETRY_QUEUE_TRIGGER"),
                eq(null),
                eq("deletion"),
                eq("backlog=3"),
                eq("backlog=1"),
                anyString(),
                eq(now));
    }

    @Test
    void retryNowAuditsErrorInFinallyWhenJobThrows() {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink linked = new PlatformLink(prod, "https://sandbox.example", "", "0123456789abcdef0123456789abcdef", false);

        PendingSandboxDeletionPort deletionPort = mock(PendingSandboxDeletionPort.class);
        SandboxDeletionSyncJob deletionJob = mock(SandboxDeletionSyncJob.class);
        AdminAuditPort auditPort = mock(AdminAuditPort.class);

        when(deletionPort.countPending()).thenReturn(2L, 2L);
        doThrow(new IllegalStateException("sandbox timeout")).when(deletionJob).run(any());

        AdminQueueService service = new AdminQueueService(
                linked, deletionPort, mock(SandboxProvisioningPort.class),
                mock(PendingSandboxExceptionSyncPort.class), mock(PendingSandboxSessionInvalidationPort.class),
                mock(PendingSandboxOwnerDeletionPort.class), deletionJob,
                mock(SandboxProvisioningJob.class), mock(SandboxExceptionSyncJob.class),
                mock(SandboxSessionInvalidationJob.class), mock(SandboxOwnerDeletionSyncJob.class),
                auditPort, clock);

        assertThatThrownBy(() -> service.retryNow(AdminQueueService.QUEUE_DELETION, "brasatech"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("sandbox timeout");

        verify(auditPort).record(
                eq("brasatech"),
                eq("RETRY_QUEUE_TRIGGER"),
                eq(null),
                eq("deletion"),
                eq("backlog=2"),
                contains("ERROR: sandbox timeout"),
                anyString(),
                eq(now));
    }
}
