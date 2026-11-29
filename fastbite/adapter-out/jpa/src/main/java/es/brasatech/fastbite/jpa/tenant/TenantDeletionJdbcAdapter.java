package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantRegistrationRules;
import es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeServiceJpaImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

@Component
public class TenantDeletionJdbcAdapter implements TenantDeletionPort {

    private static final Logger log = LoggerFactory.getLogger(TenantDeletionJdbcAdapter.class);

    private static final List<String> PLATFORM_TENANT_TABLES = List.of(
            "tenant_locations",
            "tenant_billing",
            "tenant_lifecycle",
            "owner_onboarding",
            "location_appearance",
            "sandbox_provisioning",
            "location_promotions",
            "location_promotion_lease",
            "fiscal_issuers"
    );

    private final DataSource source;
    private final String uploadDirectory;
    private final TenantMigrationService migrationService;

    @Autowired
    public TenantDeletionJdbcAdapter(
            DataSource source,
            @Value("${image.upload.directory:uploads/images}") String uploadDirectory,
            @Autowired(required = false) TenantMigrationService migrationService) {
        this.source = Objects.requireNonNull(source, "source");
        this.uploadDirectory = Objects.requireNonNull(uploadDirectory, "uploadDirectory");
        this.migrationService = migrationService;
    }

    public TenantDeletionJdbcAdapter(DataSource source, String uploadDirectory) {
        this(source, uploadDirectory, null);
    }

    @Override
    public boolean hasFiscalOrPaidActivity(String tenantId) {
        String cleanTenant = TenantRegistrationRules.tenantId(tenantId);
        if (isProtectedCleanTenant(cleanTenant)) {
            return true;
        }
        String schema = "tenant_" + cleanTenant;
        return transaction(source, c -> {
            if (tableHasAnyRow(c, schema, "fiscal_tickets", null)) {
                return true;
            }
            if (tableHasAnyRow(c, schema, "verifactu_records", null)) {
                return true;
            }
            // OrderPaymentStatus ordinals: 0=UNPAID, 1=PAID, 2=REFUNDED, 3=NEEDS_REFUND
            return tableHasAnyRow(c, schema, "orders", "payment_status IN (1, 2, 3)");
        });
    }

    @Override
    public boolean hasOrdersInProgressToday(String tenantId, LocalDateTime todayStart, LocalDateTime tomorrowStart) {
        String cleanTenant = TenantRegistrationRules.tenantId(tenantId);
        String schema = "tenant_" + cleanTenant;
        return transaction(source, c -> {
            if (!tableExists(c, schema, "orders")) {
                return false;
            }
            // OrderStatus: 0=CREATED, 1=ACCEPTED, 2=PROCESSING, 3=DONE, 4=DELIVERED, 5=COMPLETE, 6=CANCELLED
            // OrderPaymentStatus: 0=UNPAID, 1=PAID; OrderChannel: 0=ONLINE
            String sql = "SELECT 1 FROM " + schema + ".orders"
                    + " WHERE created_at >= ? AND created_at < ?"
                    + " AND status NOT IN (5, 6)"
                    + " AND NOT (status = 4 AND payment_status = 1)"
                    + " AND NOT (service_type = 'TAKEAWAY' AND order_channel = 0 AND payment_status = 0 AND status = 0)"
                    + " LIMIT 1";
            try (var q = statement(c, sql, Timestamp.valueOf(todayStart), Timestamp.valueOf(tomorrowStart));
                 var r = q.executeQuery()) {
                return r.next();
            }
        });
    }

    @Override
    public boolean isProtectedTenant(String tenantId) {
        if (tenantId == null) {
            return true;
        }
        return isProtectedCleanTenant(TenantRegistrationRules.tenantId(tenantId));
    }

    @Override
    public boolean hasNonOwnerStaff(String tenantId) {
        String cleanTenant = TenantRegistrationRules.tenantId(tenantId);
        if (isProtectedCleanTenant(cleanTenant)) {
            return false;
        }
        String schema = "tenant_" + cleanTenant;
        return transaction(source, c -> {
            if (!tableExists(c, schema, "users") || !tableExists(c, schema, "user_roles")) {
                return false;
            }
            String sql = "SELECT 1 FROM " + schema + ".users u "
                    + "WHERE NOT EXISTS (SELECT 1 FROM " + schema + ".user_roles r "
                    + "WHERE r.user_id = u.id AND r.role = 'OWNER') LIMIT 1";
            try (var q = statement(c, sql); var r = q.executeQuery()) {
                return r.next();
            }
        });
    }

    @Override
    public void deleteTenantCompletely(String tenantId) {
        String cleanTenant = TenantRegistrationRules.tenantId(tenantId);
        if (isProtectedCleanTenant(cleanTenant)) {
            throw new IllegalArgumentException("Protected tenant cannot be deleted: " + cleanTenant);
        }
        String schema = "tenant_" + cleanTenant;
        transaction(source, c -> {
            for (String table : PLATFORM_TENANT_TABLES) {
                if (tableExists(c, "public", table)) {
                    update(c, "DELETE FROM public." + table + " WHERE tenant_id = ?", cleanTenant);
                }
            }
            update(c, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            return null;
        });

        deleteDirectoryQuietly(resolveTenantMediaPath(cleanTenant), "media", cleanTenant);
        deleteDirectoryQuietly(
                GuestPrivacyNoticeServiceJpaImpl.resolveTenantDocumentsPath(uploadDirectory, cleanTenant),
                "documents",
                cleanTenant);
    }

    @Override
    public void dropTenantDataKeepMapping(String tenantId) {
        String cleanTenant = TenantRegistrationRules.tenantId(tenantId);
        if (isProtectedCleanTenant(cleanTenant)) {
            throw new IllegalArgumentException("Protected tenant cannot be dropped: " + cleanTenant);
        }
        String schema = "tenant_" + cleanTenant;
        transaction(source, c -> {
            update(c, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            return null;
        });

        deleteDirectoryQuietly(resolveTenantMediaPath(cleanTenant), "media", cleanTenant);
        deleteDirectoryQuietly(
                GuestPrivacyNoticeServiceJpaImpl.resolveTenantDocumentsPath(uploadDirectory, cleanTenant),
                "documents",
                cleanTenant);
    }

    @Override
    public void provisionTenantSchema(String tenantId) {
        String cleanTenant = TenantRegistrationRules.tenantId(tenantId);
        if (isProtectedCleanTenant(cleanTenant)) {
            throw new IllegalArgumentException("Protected tenant cannot be re-provisioned here: " + cleanTenant);
        }
        if (migrationService == null) {
            throw new IllegalStateException("TenantMigrationService is not available to provision " + cleanTenant);
        }
        migrationService.provision(cleanTenant);
    }

    private static boolean isProtectedCleanTenant(String cleanTenant) {
        return "kebab".equals(cleanTenant) || "default".equals(cleanTenant) || "public".equals(cleanTenant);
    }

    private static boolean tableExists(Connection c, String schema, String table) throws SQLException {
        try (var q = statement(c,
                "SELECT 1 FROM information_schema.tables WHERE LOWER(table_schema) = LOWER(?) AND LOWER(table_name) = LOWER(?)",
                schema, table);
             var r = q.executeQuery()) {
            return r.next();
        }
    }

    private static boolean tableHasAnyRow(Connection c, String schema, String table, String whereClause) throws SQLException {
        if (!tableExists(c, schema, table)) {
            return false;
        }
        String sql = "SELECT 1 FROM " + schema + "." + table
                + (whereClause != null && !whereClause.isBlank() ? " WHERE " + whereClause : "")
                + " LIMIT 1";
        try (var q = statement(c, sql);
             var r = q.executeQuery()) {
            return r.next();
        }
    }

    private Path resolveTenantMediaPath(String cleanTenant) {
        Path root = Paths.get(uploadDirectory).toAbsolutePath().normalize();
        Path tenantPath = root.resolve(cleanTenant).normalize();
        if (!tenantPath.startsWith(root) || tenantPath.equals(root)) {
            throw new IllegalArgumentException("Invalid tenant media path for " + cleanTenant);
        }
        return tenantPath;
    }

    private static void deleteDirectoryQuietly(Path dir, String kind, String tenantId) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        if (Files.isSymbolicLink(dir)) {
            log.warn("Refusing to delete symbolic link {} directory for tenant {}: {}", kind, tenantId, dir);
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    if (exc != null) {
                        throw exc;
                    }
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("Could not remove {} directory for deleted tenant {}: {}", kind, tenantId, e.getMessage());
        }
    }
}
