package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.PlatformAdminQueryPort;
import es.brasatech.fastbite.domain.tenant.SubscriptionPlan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;

@Component
public class PlatformAdminQueryJdbcAdapter implements PlatformAdminQueryPort {

    private final DataSource source;
    private final boolean verifactuProductionEnabled;

    public PlatformAdminQueryJdbcAdapter(DataSource source) {
        this(source, true);
    }

    @Autowired
    public PlatformAdminQueryJdbcAdapter(
            DataSource source,
            @Value("${fastbite.verifactu.aeat.production-enabled:false}") boolean verifactuProductionEnabled) {
        this.source = Objects.requireNonNull(source, "source");
        this.verifactuProductionEnabled = verifactuProductionEnabled;
    }

    @Override
    public List<OwnerSummary> listAllOwners() {
        return transaction(source, c -> {
            List<OwnerSummary> owners = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT u.username, u.full_name, u.email, u.email_verified_at, u.active,
                           (SELECT MAX(s.last_access_time) FROM public.spring_session s WHERE s.principal_name = u.username) AS last_access
                    FROM public.users u
                    WHERE EXISTS (
                        SELECT 1 FROM public.user_roles ur
                        WHERE ur.user_id = u.id AND ur.role = 'OWNER'
                    )
                    ORDER BY u.username ASC
                    """);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    Object verified = r.getObject("email_verified_at");
                    long millis = r.getLong("last_access");
                    owners.add(new OwnerSummary(
                            r.getString("username"),
                            r.getString("full_name"),
                            r.getString("email"),
                            verified != null,
                            r.getBoolean("active"),
                            millis > 0 ? Instant.ofEpochMilli(millis) : null));
                }
            }
            return owners;
        });
    }

    @Override
    public Optional<OwnerSummary> findOwner(String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        String clean = username.strip();
        return transaction(source, c -> {
            try (var q = statement(c,
                    """
                    SELECT u.username, u.full_name, u.email, u.email_verified_at, u.active,
                           (SELECT MAX(s.last_access_time) FROM public.spring_session s WHERE s.principal_name = u.username) AS last_access
                    FROM public.users u
                    WHERE u.username = ?
                    """,
                    clean);
                 var r = q.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                Object verified = r.getObject("email_verified_at");
                long millis = r.getLong("last_access");
                return Optional.of(new OwnerSummary(
                        r.getString("username"),
                        r.getString("full_name"),
                        r.getString("email"),
                        verified != null,
                        r.getBoolean("active"),
                        millis > 0 ? Instant.ofEpochMilli(millis) : null));
            }
        });
    }

    @Override
    public Map<String, LocationMetadata> locationMetadataByTenant() {
        return transaction(source, c -> {
            Map<String, LocationMetadata> result = new LinkedHashMap<>();
            try (var q = statement(c,
                    """
                    SELECT tl.tenant_id, tl.created_at,
                           (SELECT MAX(s.last_access_time) FROM public.spring_session s WHERE s.principal_name = tl.owner_username) AS last_access
                    FROM public.tenant_locations tl
                    """);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    String tenantId = r.getString("tenant_id");
                    Timestamp createdTs = r.getTimestamp("created_at");
                    long millis = r.getLong("last_access");
                    result.put(tenantId, new LocationMetadata(
                            tenantId,
                            createdTs == null ? null : createdTs.toInstant(),
                            millis > 0 ? Instant.ofEpochMilli(millis) : null));
                }
            }
            return result;
        });
    }

    @Override
    public Optional<LocationMetadata> findLocationMetadata(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return Optional.empty();
        }
        String clean = tenantId.strip();
        return transaction(source, c -> {
            try (var q = statement(c,
                    """
                    SELECT tl.tenant_id, tl.created_at,
                           (SELECT MAX(s.last_access_time) FROM public.spring_session s WHERE s.principal_name = tl.owner_username) AS last_access
                    FROM public.tenant_locations tl
                    WHERE tl.tenant_id = ?
                    """,
                    clean);
                 var r = q.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                Timestamp createdTs = r.getTimestamp("created_at");
                long millis = r.getLong("last_access");
                return Optional.of(new LocationMetadata(
                        r.getString("tenant_id"),
                        createdTs == null ? null : createdTs.toInstant(),
                        millis > 0 ? Instant.ofEpochMilli(millis) : null));
            }
        });
    }

    @Override
    public Map<String, String> nifByTenant() {
        return transaction(source, c -> {
            Map<String, String> map = new LinkedHashMap<>();
            try (var q = statement(c,
                    """
                    SELECT tenant_id, tax_id
                    FROM public.fiscal_issuers
                    WHERE tax_id IS NOT NULL AND tax_id <> ''
                    """);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    map.put(r.getString("tenant_id"), r.getString("tax_id"));
                }
            }
            return map;
        });
    }

    @Override
    public PagedResult<DirectoryLocationItem> searchLocations(String query, int page, int pageSize) {
        int safeSize = Math.max(1, Math.min(pageSize, 100));
        int safePage = Math.max(1, page);
        int offset = (safePage - 1) * safeSize;
        String cleanQuery = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        boolean hasFilter = !cleanQuery.isEmpty();
        String like = hasFilter ? "%" + escapeLike(cleanQuery) + "%" : null;

        String whereClause = hasFilter
                ? """
                  WHERE LOWER(tl.tenant_id) LIKE ? ESCAPE '\\'
                     OR LOWER(tl.owner_username) LIKE ? ESCAPE '\\'
                     OR LOWER(COALESCE(u.email, '')) LIKE ? ESCAPE '\\'
                     OR LOWER(COALESCE(tl.custom_domain, '')) LIKE ? ESCAPE '\\'
                     OR EXISTS (
                         SELECT 1 FROM public.fiscal_issuers fi
                         WHERE fi.tenant_id = tl.tenant_id
                           AND LOWER(fi.tax_id) LIKE ? ESCAPE '\\'
                     )
                  """
                : "";

        return transaction(source, c -> {
            Object[] countParams = hasFilter ? new Object[]{like, like, like, like, like} : new Object[0];
            int total;
            try (var cq = statement(c,
                    """
                    SELECT COUNT(*)
                    FROM public.tenant_locations tl
                    LEFT JOIN public.users u ON u.username = tl.owner_username
                    """ + whereClause,
                    countParams);
                 var cr = cq.executeQuery()) {
                total = cr.next() ? cr.getInt(1) : 0;
            }
            if (total == 0) {
                return new PagedResult<>(List.of(), 0);
            }

            List<Object> params = new ArrayList<>();
            if (hasFilter) {
                params.add(like);
                params.add(like);
                params.add(like);
                params.add(like);
                params.add(like);
            }
            params.add(safeSize);
            params.add(offset);

            List<DirectoryLocationItem> items = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT tl.tenant_id,
                           tl.owner_username,
                           u.email AS owner_email,
                           tl.custom_domain,
                           (SELECT MIN(fi.tax_id) FROM public.fiscal_issuers fi WHERE fi.tenant_id = tl.tenant_id) AS nif,
                           tb.status AS billing_status,
                           tb.trial_started_at,
                           tb.closed_at,
                           tl.pending_delete_at,
                           sps.last_stage AS pruning_stage,
                           tl.created_at,
                           (SELECT MAX(s.last_access_time) FROM public.spring_session s WHERE s.principal_name = tl.owner_username) AS last_access
                    FROM public.tenant_locations tl
                    LEFT JOIN public.users u ON u.username = tl.owner_username
                    LEFT JOIN public.tenant_billing tb ON tb.tenant_id = tl.tenant_id
                    LEFT JOIN public.sandbox_pruning_state sps ON sps.tenant_id = tl.tenant_id
                    """ + whereClause + """
                    ORDER BY tl.tenant_id ASC
                    LIMIT ? OFFSET ?
                    """,
                    params.toArray());
                 var r = q.executeQuery()) {
                while (r.next()) {
                    Timestamp trialTs = r.getTimestamp("trial_started_at");
                    Timestamp closedTs = r.getTimestamp("closed_at");
                    Timestamp pendingTs = r.getTimestamp("pending_delete_at");
                    Timestamp createdTs = r.getTimestamp("created_at");
                    long millis = r.getLong("last_access");
                    items.add(new DirectoryLocationItem(
                            r.getString("tenant_id"),
                            r.getString("owner_username"),
                            r.getString("owner_email"),
                            r.getString("custom_domain"),
                            r.getString("nif"),
                            r.getString("billing_status"),
                            trialTs == null ? null : trialTs.toInstant(),
                            closedTs == null ? null : closedTs.toInstant(),
                            pendingTs == null ? null : pendingTs.toInstant(),
                            r.getString("pruning_stage"),
                            createdTs == null ? null : createdTs.toInstant(),
                            millis > 0 ? Instant.ofEpochMilli(millis) : null));
                }
            }
            return new PagedResult<>(items, total);
        });
    }

    @Override
    public PagedResult<DirectoryOwnerItem> searchOwners(String query, int page, int pageSize) {
        int safeSize = Math.max(1, Math.min(pageSize, 100));
        int safePage = Math.max(1, page);
        int offset = (safePage - 1) * safeSize;
        String cleanQuery = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        boolean hasFilter = !cleanQuery.isEmpty();
        String like = hasFilter ? "%" + escapeLike(cleanQuery) + "%" : null;

        String filterAnd = hasFilter
                ? """
                  AND (
                      LOWER(u.username) LIKE ? ESCAPE '\\'
                      OR LOWER(COALESCE(u.email, '')) LIKE ? ESCAPE '\\'
                      OR LOWER(COALESCE(u.full_name, '')) LIKE ? ESCAPE '\\'
                      OR EXISTS (
                          SELECT 1 FROM public.tenant_locations tl
                          WHERE tl.owner_username = u.username
                            AND (
                                LOWER(tl.tenant_id) LIKE ? ESCAPE '\\'
                                OR LOWER(COALESCE(tl.custom_domain, '')) LIKE ? ESCAPE '\\'
                                OR EXISTS (
                                    SELECT 1 FROM public.fiscal_issuers fi
                                    WHERE fi.tenant_id = tl.tenant_id
                                      AND LOWER(fi.tax_id) LIKE ? ESCAPE '\\'
                                )
                            )
                      )
                  )
                  """
                : "";

        return transaction(source, c -> {
            Object[] countParams = hasFilter ? new Object[]{like, like, like, like, like, like} : new Object[0];
            int total;
            try (var cq = statement(c,
                    """
                    SELECT COUNT(*)
                    FROM public.users u
                    WHERE EXISTS (SELECT 1 FROM public.user_roles ur WHERE ur.user_id = u.id AND ur.role = 'OWNER')
                    """ + filterAnd,
                    countParams);
                 var cr = cq.executeQuery()) {
                total = cr.next() ? cr.getInt(1) : 0;
            }
            if (total == 0) {
                return new PagedResult<>(List.of(), 0);
            }

            List<Object> params = new ArrayList<>();
            if (hasFilter) {
                for (int i = 0; i < 6; i++) {
                    params.add(like);
                }
            }
            params.add(safeSize);
            params.add(offset);

            List<DirectoryOwnerItem> items = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT u.username,
                           u.full_name,
                           u.email,
                           u.email_verified_at,
                           u.active,
                           (SELECT COUNT(*) FROM public.tenant_locations tl WHERE tl.owner_username = u.username) AS loc_count,
                           (SELECT MAX(s.last_access_time) FROM public.spring_session s WHERE s.principal_name = u.username) AS last_access,
                           pod.erase_after
                    FROM public.users u
                    LEFT JOIN public.pending_owner_deletions pod
                           ON pod.owner_username = u.username AND pod.erased_at IS NULL
                    WHERE EXISTS (SELECT 1 FROM public.user_roles ur WHERE ur.user_id = u.id AND ur.role = 'OWNER')
                    """ + filterAnd + """
                    ORDER BY u.username ASC
                    LIMIT ? OFFSET ?
                    """,
                    params.toArray());
                 var r = q.executeQuery()) {
                while (r.next()) {
                    Object verified = r.getObject("email_verified_at");
                    long millis = r.getLong("last_access");
                    Timestamp eraseTs = r.getTimestamp("erase_after");
                    items.add(new DirectoryOwnerItem(
                            r.getString("username"),
                            r.getString("full_name"),
                            r.getString("email"),
                            verified != null,
                            r.getBoolean("active"),
                            r.getInt("loc_count"),
                            millis > 0 ? Instant.ofEpochMilli(millis) : null,
                            eraseTs == null ? null : eraseTs.toInstant()));
                }
            }
            return new PagedResult<>(items, total);
        });
    }

    @Override
    public HomeCounts homeCounts(boolean production, boolean collaborationActive, Instant now) {
        return transaction(source, c -> {
            long owners = queryLong(c,
                    """
                    SELECT COUNT(*) FROM public.users u
                    WHERE EXISTS (SELECT 1 FROM public.user_roles ur WHERE ur.user_id = u.id AND ur.role = 'OWNER')
                    """);
            long totalLocations = queryLong(c, "SELECT COUNT(*) FROM public.tenant_locations");
            long hidden = queryLong(c, "SELECT COUNT(*) FROM public.tenant_locations WHERE pending_delete_at IS NOT NULL");

            long trial = 0;
            long paid = 0;
            long closedOrArchived = 0;
            long sandboxActive = 0;
            long trialsEndingSoon = 0;
            long verifactuHolds = 0;
            long pruningWouldDo = 0;

            if (production) {
                closedOrArchived = queryLong(c,
                        """
                        SELECT COUNT(*) FROM public.tenant_locations tl
                        JOIN public.tenant_billing tb ON tb.tenant_id = tl.tenant_id
                        WHERE tl.pending_delete_at IS NULL AND tb.closed_at IS NOT NULL
                        """);
                paid = queryLong(c,
                        """
                        SELECT COUNT(*) FROM public.tenant_locations tl
                        JOIN public.tenant_billing tb ON tb.tenant_id = tl.tenant_id
                        WHERE tl.pending_delete_at IS NULL AND tb.closed_at IS NULL AND tb.status = 'active'
                        """);
                trial = queryLong(c,
                        """
                        SELECT COUNT(*) FROM public.tenant_locations tl
                        JOIN public.tenant_billing tb ON tb.tenant_id = tl.tenant_id
                        WHERE tl.pending_delete_at IS NULL AND tb.closed_at IS NULL
                          AND tb.status IN ('LOCAL_TRIAL', 'trialing') AND tb.trial_started_at IS NOT NULL
                        """);
                Instant trialStartMin = now.minus(SubscriptionPlan.TRIAL_DAYS, ChronoUnit.DAYS);
                Instant trialStartMax = now.plus(7, ChronoUnit.DAYS).minus(SubscriptionPlan.TRIAL_DAYS, ChronoUnit.DAYS);
                trialsEndingSoon = queryLong(c,
                        """
                        SELECT COUNT(*) FROM public.tenant_locations tl
                        JOIN public.tenant_billing tb ON tb.tenant_id = tl.tenant_id
                        WHERE tl.pending_delete_at IS NULL AND tb.closed_at IS NULL
                          AND tb.status IN ('LOCAL_TRIAL', 'trialing')
                          AND tb.trial_started_at > ? AND tb.trial_started_at <= ?
                        """,
                        Timestamp.from(trialStartMin), Timestamp.from(trialStartMax));
                if (!collaborationActive) {
                    verifactuHolds = queryLong(c,
                            """
                            SELECT COUNT(*) FROM public.tenant_locations tl
                            LEFT JOIN public.tenant_billing tb ON tb.tenant_id = tl.tenant_id
                            WHERE tb.closed_at IS NULL
                            """);
                } else if (verifactuProductionEnabled) {
                    verifactuHolds = queryLong(c,
                            """
                            SELECT COUNT(*) FROM public.tenant_locations tl
                            LEFT JOIN public.tenant_billing tb ON tb.tenant_id = tl.tenant_id
                            WHERE tb.closed_at IS NULL
                              AND NOT EXISTS (
                                  SELECT 1 FROM public.fiscal_issuers fi
                                  JOIN public.verifactu_authorizations va
                                    ON va.valid_nif = fi.tax_id AND va.status = 'VALID'
                                  WHERE fi.tenant_id = tl.tenant_id
                              )
                            """);
                } else {
                    verifactuHolds = queryLong(c,
                            """
                            SELECT COUNT(*) FROM public.tenant_locations tl
                            LEFT JOIN public.tenant_billing tb ON tb.tenant_id = tl.tenant_id
                            WHERE tb.closed_at IS NULL
                              AND NOT EXISTS (
                                  SELECT 1 FROM public.fiscal_issuers fi
                                  JOIN public.verifactu_authorizations va
                                    ON va.nif = fi.tax_id
                                   AND va.revoked_at IS NULL
                                   AND va.valid_from IS NOT NULL
                                   AND va.signed_pdf_path IS NOT NULL
                                   AND va.signed_pdf_sha256 IS NOT NULL
                                   AND va.evidence_pdf_path IS NOT NULL
                                   AND va.evidence_pdf_sha256 IS NOT NULL
                                   AND (
                                       (va.valid_nif = fi.tax_id AND va.status = 'VALID')
                                       OR (
                                           va.status = 'TEST_ENVIRONMENT'
                                           AND NOT EXISTS (
                                               SELECT 1 FROM public.verifactu_authorizations newer
                                               WHERE newer.nif = fi.tax_id
                                                 AND (newer.created_at > va.created_at
                                                      OR (newer.created_at = va.created_at AND newer.attempt > va.attempt))
                                           )
                                       )
                                   )
                                  WHERE fi.tenant_id = tl.tenant_id
                              )
                            """);
                }
            } else {
                closedOrArchived = queryLong(c,
                        """
                        SELECT COUNT(*) FROM public.tenant_locations tl
                        JOIN public.sandbox_pruning_state sps ON sps.tenant_id = tl.tenant_id
                        WHERE tl.pending_delete_at IS NULL AND sps.last_stage = 'ARCHIVED'
                        """);
                long pruningHidden = queryLong(c,
                        """
                        SELECT COUNT(*) FROM public.tenant_locations tl
                        JOIN public.sandbox_pruning_state sps ON sps.tenant_id = tl.tenant_id
                        WHERE tl.pending_delete_at IS NULL AND sps.last_stage = 'HIDDEN'
                        """);
                hidden += pruningHidden;
                sandboxActive = Math.max(0L, totalLocations - hidden - closedOrArchived);
                pruningWouldDo = queryLong(c,
                        """
                        SELECT COUNT(*) FROM public.sandbox_pruning_state
                        WHERE dry_run_would_action IS NOT NULL AND dry_run_would_action <> 'NONE'
                        """);
            }

            return new HomeCounts(
                    owners, totalLocations, trial, paid, hidden, closedOrArchived,
                    sandboxActive, trialsEndingSoon, verifactuHolds, pruningWouldDo);
        });
    }

    private static long queryLong(Connection c, String sql, Object... args) throws SQLException {
        try (var q = statement(c, sql, args); var r = q.executeQuery()) {
            return r.next() ? r.getLong(1) : 0L;
        }
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
