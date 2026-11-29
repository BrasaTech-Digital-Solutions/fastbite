package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.PlatformAdminQueryPort;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;

@Component
public class PlatformAdminQueryJdbcAdapter implements PlatformAdminQueryPort {

    private final DataSource source;

    public PlatformAdminQueryJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public List<OwnerSummary> listAllOwners() {
        return transaction(source, c -> {
            Map<String, Instant> lastAccess = loadLastSessionAccess(c);
            List<OwnerSummary> owners = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT u.username, u.full_name, u.email, u.email_verified_at, u.active
                    FROM public.users u
                    WHERE EXISTS (
                        SELECT 1 FROM public.user_roles ur
                        WHERE ur.user_id = u.id AND ur.role = 'OWNER'
                    )
                    ORDER BY u.username ASC
                    """);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    String username = r.getString("username");
                    Object verified = r.getObject("email_verified_at");
                    owners.add(new OwnerSummary(
                            username,
                            r.getString("full_name"),
                            r.getString("email"),
                            verified != null,
                            r.getBoolean("active"),
                            lastAccess.get(username)));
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
        return transaction(source, c -> {
            Map<String, Instant> lastAccess = loadLastSessionAccess(c);
            try (var q = statement(c,
                    """
                    SELECT username, full_name, email, email_verified_at, active
                    FROM public.users
                    WHERE username = ?
                    """,
                    username.strip());
                 var r = q.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                String found = r.getString("username");
                Object verified = r.getObject("email_verified_at");
                return Optional.of(new OwnerSummary(
                        found,
                        r.getString("full_name"),
                        r.getString("email"),
                        verified != null,
                        r.getBoolean("active"),
                        lastAccess.get(found)));
            }
        });
    }

    @Override
    public Map<String, LocationMetadata> locationMetadataByTenant() {
        return transaction(source, c -> {
            Map<String, Instant> lastAccessByOwner = loadLastSessionAccess(c);
            Map<String, LocationMetadata> result = new LinkedHashMap<>();
            try (var q = statement(c,
                    """
                    SELECT tenant_id, owner_username, created_at
                    FROM public.tenant_locations
                    """);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    String tenantId = r.getString("tenant_id");
                    String owner = r.getString("owner_username");
                    Timestamp createdTs = r.getTimestamp("created_at");
                    Instant createdAt = createdTs == null ? null : createdTs.toInstant();
                    Instant lastActivity = lastAccessByOwner.get(owner);
                    result.put(tenantId, new LocationMetadata(tenantId, createdAt, lastActivity));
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
        return Optional.ofNullable(locationMetadataByTenant().get(tenantId.strip()));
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
            } catch (Exception ignored) {
                // Table may be absent in lightweight tests
            }
            return map;
        });
    }

    private static Map<String, Instant> loadLastSessionAccess(Connection c) {
        Map<String, Instant> map = new LinkedHashMap<>();
        try (var q = statement(c,
                """
                SELECT principal_name, MAX(last_access_time) AS last_access
                FROM public.spring_session
                WHERE principal_name IS NOT NULL
                GROUP BY principal_name
                """);
             var r = q.executeQuery()) {
            while (r.next()) {
                String principal = r.getString("principal_name");
                long millis = r.getLong("last_access");
                if (principal != null && millis > 0) {
                    map.put(principal, Instant.ofEpochMilli(millis));
                }
            }
        } catch (Exception ignored) {
            // SPRING_SESSION may not exist in H2 unit tests
        }
        return map;
    }
}
