package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.TenantRegistrationPort;
import es.brasatech.fastbite.application.tenant.TenantRegistrationRules;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.*;

@Component
public class TenantRegistrationJdbcAdapter implements TenantRegistrationPort {
    private final DataSource dataSource;
    private final PlatformEnvironment environment;

    public TenantRegistrationJdbcAdapter(DataSource dataSource) {
        this(dataSource, (PlatformEnvironment) null);
    }

    public TenantRegistrationJdbcAdapter(DataSource dataSource, PlatformEnvironment environment) {
        this.dataSource = dataSource;
        this.environment = environment;
    }

    @Autowired
    public TenantRegistrationJdbcAdapter(DataSource dataSource, ObjectProvider<PlatformEnvironment> environment) {
        this(dataSource, environment.getIfAvailable());
    }

    @Override
    public void requireAvailableUsername(String tenant, String username) {
        transaction(dataSource, connection -> {
            try (var query = statement(connection, "SELECT tenant_id FROM public.users WHERE username = ?", username);
                 var rows = query.executeQuery()) {
                if (rows.next() && !tenant.equals(rows.getString(1))) {
                    throw new IllegalArgumentException("Owner username is already registered.");
                }
            }
            return null;
        });
    }

    @Override
    public void createOwner(String tenant, String username, String encodedPassword, String fullName, String plan) {
        String schema = "tenant_" + TenantRegistrationRules.tenantId(tenant);
        transaction(dataSource, connection -> {
            // Recover a crash after these writes committed but before the lifecycle update.
            if (sameLocation(connection, tenant, username)) return null;
            String id = UUID.randomUUID().toString();
            for (String target : new String[]{"public", schema}) {
                update(connection, "INSERT INTO " + target + ".users (id, username, password, full_name, active, tenant_id) VALUES (?, ?, ?, ?, TRUE, ?)",
                        id, username, encodedPassword, fullName, tenant);
                for (String role : new String[]{"OWNER", "ADMIN"}) {
                    update(connection, "INSERT INTO " + target + ".user_roles (user_id, role) VALUES (?, ?)", id, role);
                }
            }
            insertLocation(connection, tenant, username, plan);
            return null;
        });
    }

    @Override
    public void createOwner(String tenant, String username, String encodedPassword, String fullName) {
        createOwner(tenant, username, encodedPassword, fullName, "RESTAURANT");
    }

    @Override
    public void requireActiveOwner(String username) {
        transaction(dataSource, connection -> {
            try (var query = statement(connection, "SELECT u.id FROM public.users u JOIN public.user_roles r ON r.user_id = u.id WHERE u.username = ? AND u.active = TRUE AND r.role = 'OWNER'", username);
                 var rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("An active owner account is required.");
            }
            return null;
        });
    }

    @Override
    public void createLocation(String tenant, String owner, String plan) {
        transaction(dataSource, connection -> {
            if (!sameLocation(connection, tenant, owner)) insertLocation(connection, tenant, owner, plan);
            return null;
        });
    }

    @Override
    public void syncOwnerContact(String username, String fullName, String email, Instant emailVerifiedAt, String language) {
        if (username == null || username.isBlank()) {
            return;
        }
        boolean hasName = fullName != null && !fullName.isBlank();
        boolean hasEmail = email != null && !email.isBlank();
        boolean hasLang = language != null && !language.isBlank();
        if (!hasName && !hasEmail && emailVerifiedAt == null && !hasLang) {
            return;
        }
        String ownerFilter = "id IN (SELECT user_id FROM public.user_roles WHERE role = 'OWNER')";
        transaction(dataSource, connection -> {
            if (hasEmail) {
                String cleanEmail = email.strip().toLowerCase(Locale.ROOT);
                // Production is the authority: clear any stale sandbox owner row holding this email first.
                update(connection,
                        "UPDATE public.users SET email = NULL, email_verified_at = NULL "
                                + "WHERE lower(email) = lower(?) AND username <> ? AND " + ownerFilter,
                        cleanEmail, username);
                if (emailVerifiedAt != null) {
                    update(connection,
                            "UPDATE public.users SET email = ?, email_verified_at = ? WHERE username = ? AND " + ownerFilter,
                            cleanEmail, emailVerifiedAt.toEpochMilli(), username);
                } else {
                    update(connection,
                            "UPDATE public.users SET email = ? WHERE username = ? AND " + ownerFilter,
                            cleanEmail, username);
                }
            } else if (emailVerifiedAt != null) {
                update(connection,
                        "UPDATE public.users SET email_verified_at = ? WHERE username = ? AND " + ownerFilter,
                        emailVerifiedAt.toEpochMilli(), username);
            }
            if (hasName) {
                update(connection,
                        "UPDATE public.users SET full_name = ? WHERE username = ? AND " + ownerFilter,
                        fullName.strip(), username);
            }
            if (hasLang) {
                // public.users.account_language is VARCHAR(2) (V29__Account_security.sql), storing FastBite's 2-letter locale (en/es/pt).
                String cleanLang = language.strip().toLowerCase(Locale.ROOT);
                if (cleanLang.length() > 2) {
                    cleanLang = cleanLang.substring(0, 2);
                }
                update(connection,
                        "UPDATE public.users SET account_language = ? WHERE username = ? AND " + ownerFilter,
                        cleanLang, username);
            }
            return null;
        });
    }

    private static boolean sameLocation(Connection connection, String tenant, String owner) throws SQLException {
        try (var closed = statement(connection, "SELECT closed_at FROM public.tenant_billing WHERE tenant_id = ? AND closed_at IS NOT NULL", tenant);
             var closedRows = closed.executeQuery()) {
            if (closedRows.next()) {
                throw new IllegalArgumentException("Restaurant identifier is permanently closed and cannot be reused.");
            }
        }
        try (var query = statement(connection, "SELECT owner_username FROM public.tenant_locations WHERE tenant_id = ?", tenant);
             var rows = query.executeQuery()) {
            if (!rows.next()) return false;
            if (!owner.equals(rows.getString(1))) throw new IllegalArgumentException("Restaurant belongs to another owner.");
            return true;
        }
    }

    private void insertLocation(Connection connection, String tenant, String owner, String plan) throws SQLException {
        String effectivePlan = (plan != null && !plan.isBlank()) ? plan.trim() : "RESTAURANT";
        update(connection, "INSERT INTO public.tenant_locations (id, owner_username, tenant_id, plan) VALUES (?, ?, ?, ?)",
                UUID.randomUUID().toString(), owner, tenant, effectivePlan);
        String initialBillingStatus = "FREE".equalsIgnoreCase(effectivePlan) ? "FREE" : "LOCAL_TRIAL";
        Instant trialStartedAt = (environment != null && environment.production()) ? null : Instant.now();
        BillingJdbcAdapter.createTrial(connection, tenant, initialBillingStatus, trialStartedAt);
    }
}
