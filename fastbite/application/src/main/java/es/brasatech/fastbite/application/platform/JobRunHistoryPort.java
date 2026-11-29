package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.domain.tenant.JobRunRecord;

import java.time.Instant;
import java.util.List;

/**
 * Records and queries the last run status of every background job in {@code /internal/jobs/run}.
 */
public interface JobRunHistoryPort {

    void record(String jobName, Instant runAt, String status, String summary, String error, long durationMs);

    List<JobRunRecord> listAll();

    default long countFailed() {
        return listAll().stream().filter(JobRunRecord::failed).count();
    }
}
