package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SandboxPruningJobTest {

    @Test
    void scheduledInProcessRunPassesSameTimeBudgetDeadlineAsInternalJobsRun() {
        SandboxPruningService pruning = mock(SandboxPruningService.class);
        when(pruning.runBatch(eq(SandboxPruningService.DEFAULT_BATCH_SIZE), any()))
                .thenReturn(SandboxPruningService.RunSummary.EMPTY);
        Instant now = Instant.parse("2026-07-01T10:00:00Z");
        SandboxPruningJob job = new SandboxPruningJob(pruning, true, Clock.fixed(now, ZoneOffset.UTC));

        job.scheduled();

        ArgumentCaptor<Instant> deadlineCaptor = ArgumentCaptor.forClass(Instant.class);
        verify(pruning).runBatch(eq(SandboxPruningService.DEFAULT_BATCH_SIZE), deadlineCaptor.capture());
        assertThat(deadlineCaptor.getValue()).isEqualTo(now.plus(VerifactuSubmissionJob.TIME_BUDGET));
    }
}
