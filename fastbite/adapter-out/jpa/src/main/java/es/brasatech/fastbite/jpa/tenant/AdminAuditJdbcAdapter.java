package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.domain.tenant.AdminAuditEntry;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

@Component
public class AdminAuditJdbcAdapter implements AdminAuditPort {

    private final DataSource source;

    public AdminAuditJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public void record(AdminAuditEntry entry) {
        Objects.requireNonNull(entry, "entry");
        transaction(source, c -> {
            update(c,
                    """
                    INSERT INTO public.admin_audit_log
                        (id, admin_username, action_type, target_owner, target_tenant,
                         summary_old, summary_new, reason, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    entry.id() != null ? entry.id() : UUID.randomUUID(),
                    clip(entry.adminUsername(), 160),
                    clip(entry.actionType(), 64),
                    clip(entry.targetOwner(), 160),
                    clip(entry.targetTenant(), 160),
                    clip(entry.summaryOld(), 1000),
                    clip(entry.summaryNew(), 1000),
                    clip(entry.reason(), 500),
                    Timestamp.from(entry.createdAt()));
            return null;
        });
    }

    @Override
    public List<AdminAuditEntry> listRecent(String adminFilter, String ownerFilter, String tenantFilter, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        StringBuilder sql = new StringBuilder(
                """
                SELECT id, admin_username, action_type, target_owner, target_tenant,
                       summary_old, summary_new, reason, created_at
                FROM public.admin_audit_log
                WHERE 1=1
                """);
        List<Object> params = new ArrayList<>();
        if (adminFilter != null && !adminFilter.isBlank()) {
            sql.append(" AND LOWER(admin_username) LIKE ? ESCAPE '\\'");
            params.add("%" + escapeLike(adminFilter.strip().toLowerCase(Locale.ROOT)) + "%");
        }
        if (ownerFilter != null && !ownerFilter.isBlank()) {
            sql.append(" AND LOWER(COALESCE(target_owner, '')) LIKE ? ESCAPE '\\'");
            params.add("%" + escapeLike(ownerFilter.strip().toLowerCase(Locale.ROOT)) + "%");
        }
        if (tenantFilter != null && !tenantFilter.isBlank()) {
            sql.append(" AND LOWER(COALESCE(target_tenant, '')) LIKE ? ESCAPE '\\'");
            params.add("%" + escapeLike(tenantFilter.strip().toLowerCase(Locale.ROOT)) + "%");
        }
        sql.append(" ORDER BY created_at DESC LIMIT ?");
        params.add(safeLimit);

        return transaction(source, c -> {
            List<AdminAuditEntry> rows = new ArrayList<>();
            try (var q = statement(c, sql.toString(), params.toArray());
                 var r = q.executeQuery()) {
                while (r.next()) {
                    rows.add(new AdminAuditEntry(
                            UUID.fromString(r.getString("id")),
                            r.getString("admin_username"),
                            r.getString("action_type"),
                            r.getString("target_owner"),
                            r.getString("target_tenant"),
                            r.getString("summary_old"),
                            r.getString("summary_new"),
                            r.getString("reason"),
                            r.getTimestamp("created_at").toInstant()));
                }
            }
            return rows;
        });
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String clip(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
