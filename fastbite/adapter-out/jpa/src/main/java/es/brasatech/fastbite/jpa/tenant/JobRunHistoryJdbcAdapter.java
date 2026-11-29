package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.JobRunHistoryPort;
import es.brasatech.fastbite.domain.tenant.JobRunRecord;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

@Component
public class JobRunHistoryJdbcAdapter implements JobRunHistoryPort {

    private final DataSource source;

    public JobRunHistoryJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public void record(String jobName, Instant runAt, String status, String summary, String error, long durationMs) {
        String cleanName = clip(Objects.requireNonNull(jobName, "jobName"), 64);
        String cleanStatus = clip(status == null ? "OK" : status, 24);
        String cleanSummary = clip(summary, 500);
        String cleanError = clip(error, 1000);
        Timestamp runTs = Timestamp.from(runAt);
        long safeDuration = Math.max(0L, durationMs);
        transaction(source, c -> {
            boolean isPostgres = c.getMetaData().getDatabaseProductName()
                    .toLowerCase(Locale.ROOT).contains("postgres");
            if (isPostgres) {
                update(c,
                        """
                        INSERT INTO public.job_last_runs
                            (job_name, last_run_at, last_status, last_summary, last_error, duration_ms)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (job_name) DO UPDATE SET
                            last_run_at = EXCLUDED.last_run_at,
                            last_status = EXCLUDED.last_status,
                            last_summary = EXCLUDED.last_summary,
                            last_error = EXCLUDED.last_error,
                            duration_ms = EXCLUDED.duration_ms
                        """,
                        cleanName, runTs, cleanStatus, cleanSummary, cleanError, safeDuration);
            } else {
                int updated = update(c,
                        """
                        UPDATE public.job_last_runs
                        SET last_run_at = ?, last_status = ?, last_summary = ?, last_error = ?, duration_ms = ?
                        WHERE job_name = ?
                        """,
                        runTs, cleanStatus, cleanSummary, cleanError, safeDuration, cleanName);
                if (updated == 0) {
                    update(c,
                            """
                            INSERT INTO public.job_last_runs
                                (job_name, last_run_at, last_status, last_summary, last_error, duration_ms)
                            VALUES (?, ?, ?, ?, ?, ?)
                            """,
                            cleanName, runTs, cleanStatus, cleanSummary, cleanError, safeDuration);
                }
            }
            return null;
        });
    }

    @Override
    public List<JobRunRecord> listAll() {
        return transaction(source, c -> {
            List<JobRunRecord> rows = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT job_name, last_run_at, last_status, last_summary, last_error, duration_ms
                    FROM public.job_last_runs
                    ORDER BY job_name ASC
                    """);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    rows.add(new JobRunRecord(
                            r.getString("job_name"),
                            r.getTimestamp("last_run_at").toInstant(),
                            r.getString("last_status"),
                            r.getString("last_summary"),
                            r.getString("last_error"),
                            r.getLong("duration_ms")));
                }
            }
            return rows;
        });
    }

    private static String clip(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
