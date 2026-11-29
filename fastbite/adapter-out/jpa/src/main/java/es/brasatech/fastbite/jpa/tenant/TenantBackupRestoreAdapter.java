package es.brasatech.fastbite.jpa.tenant;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.domain.tenant.TenantContext;
import es.brasatech.fastbite.jpa.fiscal.FiscalProfileEntity;
import es.brasatech.fastbite.jpa.customization.*;
import es.brasatech.fastbite.jpa.discount.DiscountRuleEntity;
import es.brasatech.fastbite.jpa.discount.DiscountRuleJpaRepository;
import es.brasatech.fastbite.jpa.group.GroupEntity;
import es.brasatech.fastbite.jpa.group.GroupJpaRepository;
import es.brasatech.fastbite.jpa.order.OrderEntity;
import es.brasatech.fastbite.jpa.order.OrderJpaRepository;
import es.brasatech.fastbite.jpa.payment.PaymentConfigEntity;
import es.brasatech.fastbite.jpa.payment.PaymentConfigJpaRepository;
import es.brasatech.fastbite.jpa.product.ProductEntity;
import es.brasatech.fastbite.jpa.product.ProductJpaRepository;
import es.brasatech.fastbite.jpa.table.TableEntity;
import es.brasatech.fastbite.jpa.table.TableJpaRepository;
import es.brasatech.fastbite.jpa.user.UserEntity;
import es.brasatech.fastbite.jpa.user.UserJpaRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

@Component
@RequiredArgsConstructor
@Slf4j
public class TenantBackupRestoreAdapter implements TenantBackupRestorePort {

    // Backups use Jackson 2 independently of Spring MVC's Jackson 3 mapper.
    private final ObjectMapper objectMapper = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();
    private final PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager entityManager;

    @Value("${image.upload.directory}")
    private String uploadDirectory;

    @Value("${fastbite.orders.time-zone:Europe/Madrid}")
    private java.time.ZoneId ordersTimeZone;

    /** Written into every archive; production bundles are only imported by the same version. */
    @Value("${fastbite.version:dev}")
    private String version;

    private final GroupJpaRepository groupJpaRepository;
    private final ProductJpaRepository productJpaRepository;
    private final CustomizationJpaRepository customizationJpaRepository;
    private final CustomizationOptionJpaRepository customizationOptionJpaRepository;
    private final TableJpaRepository tableJpaRepository;
    private final DiscountRuleJpaRepository discountRuleJpaRepository;
    private final OrderJpaRepository orderJpaRepository;
    private final UserJpaRepository userJpaRepository;
    private final PaymentConfigJpaRepository paymentConfigJpaRepository;
    private final DynamicDemoTemplateRegistry dynamicDemoTemplateRegistry;
    private final es.brasatech.fastbite.application.tenant.AppearancePort appearance;
    private final es.brasatech.fastbite.application.fiscal.FiscalTicketRepository tickets;
    private final es.brasatech.fastbite.application.tenant.FreePlanLock freePlanLock;

    /** A theme id as the theme catalog names them; anything else in an archive is ignored. */
    private static final java.util.regex.Pattern THEME_ID = java.util.regex.Pattern.compile("[a-z][a-z0-9-]{0,63}");

    @Override
    public void exportBackup(String tenantId, OutputStream outputStream) {
        exportArchive(tenantId, outputStream, false);
    }

    @Override
    public void exportProductionBundle(String tenantId, OutputStream outputStream) {
        exportArchive(tenantId, outputStream, true);
    }

    @Override
    public String computeProductionBundleHash(String tenantId) {
        Path tempZip = null;
        try {
            tempZip = Files.createTempFile("fastbite-bundle-hash-", ".zip");
            try (OutputStream out = Files.newOutputStream(tempZip)) {
                exportProductionBundle(tenantId, out);
            }
            try (InputStream in = Files.newInputStream(tempZip)) {
                return computeProductionBundleHash(in);
            }
        } catch (IOException e) {
            log.warn("Could not export bundle to compute hash for {}: {}", tenantId, e.getMessage());
            return null;
        } finally {
            if (tempZip != null) {
                try {
                    Files.deleteIfExists(tempZip);
                } catch (IOException ignored) {
                }
            }
        }
    }

    @Override
    public String computeProductionBundleHash(InputStream bundleZipStream) {
        if (bundleZipStream == null) {
            return null;
        }
        try {
            ObjectMapper canonicalMapper = JsonMapper.builder()
                    .addModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .build();
            byte[] dataJsonBytes = null;
            TreeMap<String, byte[]> entryDigests = new TreeMap<>();
            byte[] buffer = new byte[16 * 1024];
            try (ZipInputStream zis = new ZipInputStream(bundleZipStream)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        continue;
                    }
                    String name = entry.getName();
                    if ("data.json".equals(name)) {
                        dataJsonBytes = zis.readAllBytes();
                    } else if (name != null && !name.isBlank()) {
                        // Stream media/document bytes directly into a per-entry SHA-256 digest so large files stay off-heap.
                        MessageDigest entryDigest = MessageDigest.getInstance("SHA-256");
                        int read;
                        while ((read = zis.read(buffer)) != -1) {
                            entryDigest.update(buffer, 0, read);
                        }
                        entryDigests.put(name, entryDigest.digest());
                    }
                    zis.closeEntry();
                }
            }
            if (dataJsonBytes == null) {
                return null;
            }
            JsonNode root = canonicalMapper.readTree(dataJsonBytes);
            JsonNode canonicalRoot = canonicalizeJson(root, canonicalMapper);
            byte[] canonicalJson = canonicalMapper.writeValueAsBytes(canonicalRoot);

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("data.json\0".getBytes(StandardCharsets.UTF_8));
            digest.update(canonicalJson);
            digest.update((byte) '\n');
            for (Map.Entry<String, byte[]> e : entryDigests.entrySet()) {
                digest.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(e.getValue());
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            log.warn("Could not compute deterministic production bundle hash: {}", e.getMessage());
            return null;
        }
    }

    private static JsonNode canonicalizeJson(JsonNode node, ObjectMapper mapper) throws IOException {
        if (node == null || node.isValueNode()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode sorted = mapper.createObjectNode();
            TreeMap<String, JsonNode> fields = new TreeMap<>();
            var it = node.fields();
            while (it.hasNext()) {
                var f = it.next();
                fields.put(f.getKey(), canonicalizeJson(f.getValue(), mapper));
            }
            for (var entry : fields.entrySet()) {
                sorted.set(entry.getKey(), entry.getValue());
            }
            return sorted;
        }
        if (node.isArray()) {
            List<JsonNode> items = new ArrayList<>();
            boolean allHaveId = node.size() > 1;
            for (JsonNode child : node) {
                JsonNode canonicalChild = canonicalizeJson(child, mapper);
                items.add(canonicalChild);
                if (allHaveId && (!canonicalChild.isObject()
                        || !canonicalChild.hasNonNull("id")
                        || !canonicalChild.get("id").isTextual())) {
                    allHaveId = false;
                }
            }
            ArrayNode result = mapper.createArrayNode();
            if (allHaveId) {
                // Sort entity tables (products, groups, customizations, tables, etc.) by their stable id
                // while preserving any explicit order field inside each entity.
                items.sort(java.util.Comparator.comparing(item -> item.get("id").asText()));
            }
            for (JsonNode item : items) {
                result.add(item);
            }
            return result;
        }
        return node;
    }

    private record ExportPayload(byte[] jsonBytes, Path activeNoticeFile) {}

    private void exportArchive(String tenantId, OutputStream outputStream, boolean productionBundleOnly) {
        tenantMediaPath(tenantId); // Validate before starting any database/file operation.
        // Kept with the platform, outside the restaurant's schema: read it before entering it
        String locationTheme = appearance.locationTheme(tenantId);
        ExportPayload payload = inTenantTransaction(tenantId, true,
                () -> gatherExportPayload(tenantId, productionBundleOnly, locationTheme));
        writeZipArchive(tenantId, outputStream, payload);
    }

    private ExportPayload gatherExportPayload(String tenantId, boolean productionBundleOnly, String locationTheme) {
        // 1. Gather all database entities inside the transaction
        TenantBackupData backupData = new TenantBackupData();
        backupData.setFormatVersion(3);
        backupData.setAppVersion(version);
        backupData.setProductionBundle(productionBundleOnly);
        // The look chosen in the sandbox goes to production with the menu
        backupData.setLocationTheme(locationTheme);
        backupData.setGroups(groupJpaRepository.findAll());
        backupData.setProducts(productJpaRepository.findAll());
        backupData.setCustomizations(customizationJpaRepository.findAll());
        backupData.setCustomizationOptions(customizationOptionJpaRepository.findAll());
        backupData.setTables(tableJpaRepository.findAll());
        backupData.setDiscountRules(discountRuleJpaRepository.findAll());
        if (productionBundleOnly) {
            // Strictly exclude test orders, staff/test credentials, payment configurations, and order counters
            backupData.setOrders(java.util.List.of());
            backupData.setUsers(java.util.List.of());
            backupData.setPaymentConfigs(java.util.List.of());
            backupData.setOrderCounter(null);
            // Production bundles strip table overrides and reset occupancy
            if (backupData.getTables() != null) {
                for (TableEntity table : backupData.getTables()) {
                    entityManager.detach(table);
                    table.setQrTrusted(null);
                    table.setQrTrustedBy(null);
                    table.setQrTrustedAt(null);
                    table.setOrderIds(new java.util.ArrayList<>());
                    table.setStatus(es.brasatech.fastbite.domain.table.TableStatus.AVAILABLE);
                }
            }
        } else {
            backupData.setOrders(orderJpaRepository.findAll());
            backupData.setUsers(userJpaRepository.findAll().stream()
                    .filter(user -> !isPlatformSchema(tenantId) || isDemoStaff(user)).toList());
            backupData.setPaymentConfigs(paymentConfigJpaRepository.findAll());
            List<?> counters = entityManager.createNativeQuery("SELECT business_day, last_number FROM order_counter WHERE id = 1").getResultList();
            if (!counters.isEmpty()) {
                Object[] row = (Object[]) counters.getFirst();
                backupData.setOrderCounter(new OrderCounterBackup(java.time.LocalDate.parse(row[0].toString()), ((Number) row[1]).intValue()));
            }
        }
        backupData.setRestaurantSettings(entityManager.find(es.brasatech.fastbite.jpa.settings.RestaurantSettingsEntity.class, 1));
        // Production bundles carry it too, as a draft the owner confirms during production onboarding
        backupData.setFiscalProfile(entityManager.find(FiscalProfileEntity.class, 1));
        List<es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity> activeNotices = entityManager.createQuery(
                "SELECT n FROM GuestPrivacyNotice n WHERE n.active = true ORDER BY n.version DESC",
                es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity.class).setMaxResults(1).getResultList();
        es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity activeNotice = activeNotices.isEmpty() ? null : activeNotices.getFirst();
        Path activeNoticeFile = null;
        if (activeNotice != null) {
            Path tenantDocs = es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeServiceJpaImpl.resolveTenantDocumentsPath(uploadDirectory, tenantId);
            Path candidate = tenantDocs.resolve(activeNotice.getStoragePath()).normalize();
            if (candidate.startsWith(tenantDocs) && Files.isRegularFile(candidate) && !Files.isSymbolicLink(candidate)) {
                activeNoticeFile = candidate;
                backupData.setGuestPrivacyNotice(activeNotice);
            }
        }

        byte[] jsonBytes;
        try {
            jsonBytes = objectMapper.writerWithDefaultPrettyPrinter()
                    .without(com.fasterxml.jackson.core.JsonGenerator.Feature.AUTO_CLOSE_TARGET)
                    .writeValueAsBytes(backupData);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to serialize backup data to JSON", e);
        }
        return new ExportPayload(jsonBytes, activeNoticeFile);
    }

    private void writeZipArchive(String tenantId, OutputStream outputStream, ExportPayload payload) {
        try (ZipOutputStream zos = new ZipOutputStream(outputStream)) {
            // Entry 1: Data JSON
            ZipEntry dataEntry = new ZipEntry("data.json");
            zos.putNextEntry(dataEntry);
            zos.write(payload.jsonBytes());
            zos.closeEntry();

            // Entry 2: Media subfolder (streamed outside transaction; skips missing files)
            Path tenantMediaPath = tenantMediaPath(tenantId);
            if (Files.exists(tenantMediaPath) && Files.isDirectory(tenantMediaPath)) {
                try (var files = Files.walk(tenantMediaPath)) {
                    for (Path file : files.toList()) {
                        if (Files.isSymbolicLink(file)) throw new IOException("Backup media contains a symbolic link");
                        if (!Files.isRegularFile(file)) continue;
                        String relativePath = "media/" + tenantMediaPath.relativize(file).toString().replace("\\", "/");
                        InputStream in;
                        try {
                            in = Files.newInputStream(file);
                        } catch (NoSuchFileException e) {
                            log.warn("Media file disappeared before export could read it: {}", file);
                            continue;
                        }
                        try (in) {
                            zos.putNextEntry(new ZipEntry(relativePath));
                            in.transferTo(zos);
                            zos.closeEntry();
                        }
                    }
                }
            }
            if (payload.activeNoticeFile() != null) {
                try (InputStream in = Files.newInputStream(payload.activeNoticeFile())) {
                    zos.putNextEntry(new ZipEntry("documents/privacy-active.pdf"));
                    in.transferTo(zos);
                    zos.closeEntry();
                } catch (NoSuchFileException e) {
                    log.warn("Active privacy notice file disappeared before export: {}", payload.activeNoticeFile());
                }
            }
        } catch (Exception e) {
            log.error("Failed to export backup for tenant: " + tenantId, e);
            throw new RuntimeException("Export backup failed", e);
        }
    }

    @Override
    public List<DemoTemplateDescriptor> getAvailableTemplates(java.util.Locale locale) {
        return dynamicDemoTemplateRegistry.discoverTemplates(locale);
    }

    @Override
    public RestoreResult importDemoTemplate(String tenantId, String templateId) {
        String effectiveId = (templateId == null || templateId.isBlank()) ? "kebab" : templateId.trim();
        java.io.InputStream is = dynamicDemoTemplateRegistry.openTemplateStream(effectiveId)
                .orElseThrow(() -> new IllegalArgumentException("Requested demo template '" + effectiveId + "' not found."));
        try (is) {
            return importDemoTemplate(tenantId, is);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Failed to read template: " + effectiveId, e);
        }
    }

    /** Which archives must come from the version running here. */
    private enum VersionCheck {
        /** Production bundles: promoting needs the sandbox and production on the same version. */
        BUNDLES,
        /** Demo templates are part of the image, whatever version made them. */
        NEVER
    }

    /** A backup of any version is restored; a production bundle restored this way is still checked. */
    @Override
    public RestoreResult importRestore(String tenantId, InputStream inputStream) {
        return restoreArchive(tenantId, inputStream, false, VersionCheck.BUNDLES);
    }

    /**
     * Promotes a sandbox location to production. The bundle must come from the version running
     * here: the sandbox and production always run the same one, and data from another version
     * could break the promoted location.
     */
    @Override
    public RestoreResult importProductionBundle(String tenantId, InputStream inputStream) {
        return restoreArchive(tenantId, inputStream, true, VersionCheck.BUNDLES, true);
    }

    @Override
    public RestoreResult restorePromotionSnapshot(String tenantId, InputStream inputStream) {
        return restoreArchive(tenantId, inputStream, true, VersionCheck.NEVER, true);
    }

    @Override
    public RestoreResult importDemoTemplate(String tenantId, InputStream inputStream) {
        return restoreArchive(tenantId, inputStream, true, VersionCheck.NEVER);
    }

    private RestoreResult restoreArchive(String tenantId, InputStream inputStream, boolean templateOnly, VersionCheck check) {
        return restoreArchive(tenantId, inputStream, templateOnly, check, false);
    }

    /** @param bundleExpected the archive is imported as a production bundle, even if it is not marked as one */
    private RestoreResult restoreArchive(String tenantId, InputStream inputStream, boolean templateOnly, VersionCheck check,
            boolean bundleExpected) {
        Path destination = tenantMediaPath(tenantId);
        try (BackupMediaReplacement media = new BackupMediaReplacement(destination)) {
            TenantBackupData backupData = readArchive(inputStream, media.stagedMedia());
            boolean bundle = bundleExpected || backupData.isProductionBundle();
            if (check == VersionCheck.BUNDLES && bundle && !version.equals(backupData.getAppVersion())) {
                throw new TenantBackupRestorePort.VersionMismatch(backupData.getAppVersion(), version);
            }
            if (templateOnly) {
                // A public template must never introduce sample credentials or old customer orders.
                backupData.setUsers(java.util.List.of());
                backupData.setOrders(java.util.List.of());
                backupData.setOrderCounter(null);
                if (!bundle) {
                    backupData.setGuestPrivacyNotice(null);
                    backupData.setActivePrivacyPdfBytes(null);
                }
            }
            java.util.concurrent.atomic.AtomicBoolean locked = new java.util.concurrent.atomic.AtomicBoolean(false);
            inTenantTransaction(tenantId, false, () -> {
                if (bundle) {
                    Map<String, TableEntity> existingTables = tableJpaRepository.findAll().stream()
                            .collect(Collectors.toMap(TableEntity::getId, Function.identity(), (a, b) -> a));
                    if (backupData.getTables() != null) {
                        for (TableEntity table : backupData.getTables()) {
                            TableEntity existing = existingTables.get(table.getId());
                            if (existing != null) {
                                table.setQrTrusted(existing.getQrTrusted());
                                table.setQrTrustedBy(existing.getQrTrustedBy());
                                table.setQrTrustedAt(existing.getQrTrustedAt());
                                table.setOrderIds(existing.getOrderIds() != null ? new ArrayList<>(existing.getOrderIds()) : new ArrayList<>());
                                table.setStatus(existing.getStatus() != null ? existing.getStatus() : es.brasatech.fastbite.domain.table.TableStatus.AVAILABLE);
                            } else {
                                table.setQrTrusted(null);
                                table.setQrTrustedBy(null);
                                table.setQrTrustedAt(null);
                                table.setOrderIds(new ArrayList<>());
                                table.setStatus(es.brasatech.fastbite.domain.table.TableStatus.AVAILABLE);
                            }
                        }
                    }
                    cleanForBundle(tenantId, backupData.getTables());
                } else {
                    if (templateOnly && backupData.getTables() != null) {
                        for (TableEntity table : backupData.getTables()) {
                            table.setQrTrusted(null);
                            table.setQrTrustedBy(null);
                            table.setQrTrustedAt(null);
                        }
                    }
                    cleanDatabase(tenantId);
                }
                boolean fiscalLocked = restoreDatabase(tenantId, backupData, bundle);
                locked.set(fiscalLocked);
                entityManager.flush();
                media.install();
            });
            media.committed();
            String theme = backupData.getLocationTheme();
            // Backups, promotion bundles, and promotion undo snapshots carry their theme (including null = inherit owner default);
            // a demo template keeps the one chosen with it.
            if (check != VersionCheck.NEVER || bundle) {
                if (theme != null && !theme.isBlank()) {
                    if (THEME_ID.matcher(theme).matches()) {
                        appearance.saveLocationTheme(tenantId, theme);
                    }
                } else if (bundle && backupData.getFormatVersion() >= 3 && appearance.locationTheme(tenantId) != null) {
                    appearance.saveLocationTheme(tenantId, null);
                }
            }
            log.info("Successfully restored backup data for tenant: {}", tenantId);
            return RestoreResult.of(locked.get());
        } catch (TenantBackupRestorePort.VersionMismatch e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Restore backup failed", e);
        }
    }

    @Override
    public es.brasatech.fastbite.application.tenant.TenantBackupRestorePort.BackupPreview previewBackup(String tenantId, InputStream inputStream) {
        try (BackupMediaReplacement media = new BackupMediaReplacement(tenantMediaPath(tenantId))) {
            var data = readArchive(inputStream, media.stagedMedia());
            return new es.brasatech.fastbite.application.tenant.TenantBackupRestorePort.BackupPreview(
                    data.getProducts()==null?0:data.getProducts().size(), data.getOrders()==null?0:data.getOrders().size(), data.getUsers()==null?0:data.getUsers().size());
        } catch (Exception e) { throw new IllegalArgumentException("This file is not a supported FastBite backup. Choose an exported ZIP and try again."); }
    }

    @Override
    public TenantBackupRestorePort.PromotionPreview previewPromotion(String tenantId, Path bundlePath) {
        if (bundlePath == null || !Files.exists(bundlePath)) {
            throw new TenantBackupRestorePort.UnreadableBundle("Promotion bundle not found on disk");
        }
        TenantBackupData data;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(bundlePath.toFile())) {
            java.util.zip.ZipEntry entry = zip.getEntry("data.json");
            if (entry == null) {
                throw new TenantBackupRestorePort.UnreadableBundle("Promotion bundle does not contain data.json");
            }
            try (InputStream in = zip.getInputStream(entry)) {
                data = objectMapper.readValue(in, TenantBackupData.class);
            }
        } catch (TenantBackupRestorePort.UnreadableBundle e) {
            throw e;
        } catch (Exception e) {
            throw new TenantBackupRestorePort.UnreadableBundle("Failed to read promotion bundle: " + e.getMessage(), e);
        }
        if (data == null) {
            throw new TenantBackupRestorePort.UnreadableBundle("Invalid promotion bundle data");
        }
        if (!version.equals(data.getAppVersion())) {
            throw new TenantBackupRestorePort.VersionMismatch(data.getAppVersion(), version);
        }
        return inTenantTransaction(tenantId, true, () -> computePromotionPreview(tenantId, data));
    }

    private TenantBackupRestorePort.PromotionPreview computePromotionPreview(String tenantId, TenantBackupData incomingData) {
        // Products
        List<ProductEntity> currentProducts = productJpaRepository.findAll();
        List<ProductEntity> incomingProducts = incomingData.getProducts() != null ? incomingData.getProducts() : List.of();
        Map<String, ProductEntity> currentProdMap = currentProducts.stream().collect(Collectors.toMap(ProductEntity::getId, p -> p, (a, b) -> a));
        Map<String, ProductEntity> incomingProdMap = incomingProducts.stream().collect(Collectors.toMap(ProductEntity::getId, p -> p, (a, b) -> a));

        int prodAdded = 0, prodChanged = 0, prodUnchanged = 0;
        int pricesOverwritten = 0;
        List<String> prodRemovedNames = new ArrayList<>();
        List<TenantBackupRestorePort.PromotionPreview.ProductChange> productChanges = new ArrayList<>();

        for (ProductEntity p : currentProducts) {
            if (!incomingProdMap.containsKey(p.getId())) {
                prodRemovedNames.add(p.getName());
            }
        }
        for (ProductEntity inc : incomingProducts) {
            if (!currentProdMap.containsKey(inc.getId())) {
                prodAdded++;
            } else {
                ProductEntity cur = currentProdMap.get(inc.getId());
                boolean priceChanged = cur.getPrice() == null
                        ? inc.getPrice() != null
                        : (inc.getPrice() == null || cur.getPrice().compareTo(inc.getPrice()) != 0);
                boolean allergensChanged = !java.util.Objects.equals(cur.getAllergens(), inc.getAllergens());
                boolean descChanged = !java.util.Objects.equals(cur.getDescription(), inc.getDescription());
                boolean nameChanged = !java.util.Objects.equals(cur.getName(), inc.getName());
                boolean customChanged = !java.util.Objects.equals(cur.getCustomizations(), inc.getCustomizations());
                boolean imageChanged = !java.util.Objects.equals(cur.getImage(), inc.getImage());
                boolean activeChanged = cur.isActive() != inc.isActive();
                if (priceChanged) {
                    pricesOverwritten++;
                }
                if (priceChanged || allergensChanged || descChanged || nameChanged || customChanged || imageChanged || activeChanged) {
                    prodChanged++;
                    productChanges.add(new TenantBackupRestorePort.PromotionPreview.ProductChange(
                            cur.getId(), inc.getName() != null ? inc.getName() : cur.getName(),
                            cur.getPrice(), inc.getPrice(), allergensChanged, descChanged, customChanged));
                } else {
                    prodUnchanged++;
                }
            }
        }
        var productsDiff = new TenantBackupRestorePort.PromotionPreview.EntityDiff(prodAdded, prodChanged, prodRemovedNames.size(), prodUnchanged, prodRemovedNames);

        // Groups
        var groupsDiff = diffEntities(groupJpaRepository.findAll(), incomingData.getGroups() != null ? incomingData.getGroups() : List.of(),
                GroupEntity::getId, GroupEntity::getName);

        // Customizations
        var customizationsDiff = diffEntities(customizationJpaRepository.findAll(), incomingData.getCustomizations() != null ? incomingData.getCustomizations() : List.of(),
                CustomizationEntity::getId, CustomizationEntity::getName);

        // Tables
        var tablesDiff = diffEntities(tableJpaRepository.findAll(), incomingData.getTables() != null ? incomingData.getTables() : List.of(),
                TableEntity::getId, TableEntity::getName);

        // Discounts
        var discountsDiff = diffEntities(discountRuleJpaRepository.findAll(), incomingData.getDiscountRules() != null ? incomingData.getDiscountRules() : List.of(),
                DiscountRuleEntity::getId, DiscountRuleEntity::getName);

        // Theme
        String curTheme = appearance.locationTheme(tenantId);
        String incTheme = incomingData.getLocationTheme();
        var themeDiff = new TenantBackupRestorePort.PromotionPreview.ThemeDiff(curTheme, incTheme);

        // Settings
        es.brasatech.fastbite.jpa.settings.RestaurantSettingsEntity curSettings = entityManager.find(es.brasatech.fastbite.jpa.settings.RestaurantSettingsEntity.class, 1);
        es.brasatech.fastbite.jpa.settings.RestaurantSettingsEntity incSettings = incomingData.getRestaurantSettings();
        boolean settingsReplaced = false;
        if (incSettings != null) {
            if (curSettings == null) {
                settingsReplaced = true;
            } else {
                com.fasterxml.jackson.databind.JsonNode curTree = objectMapper.valueToTree(curSettings);
                com.fasterxml.jackson.databind.JsonNode incTree = objectMapper.valueToTree(incSettings);
                settingsReplaced = !curTree.equals(incTree);
            }
        }

        return new TenantBackupRestorePort.PromotionPreview(
                null, productsDiff, groupsDiff, customizationsDiff, tablesDiff, discountsDiff,
                themeDiff, settingsReplaced, productChanges, pricesOverwritten, 0L);
    }

    private <E> TenantBackupRestorePort.PromotionPreview.EntityDiff diffEntities(
            List<E> current, List<E> incoming, Function<E, String> idFn, Function<E, String> nameFn) {
        Map<String, E> curMap = current.stream().collect(Collectors.toMap(idFn, e -> e, (a, b) -> a));
        Map<String, E> incMap = incoming.stream().collect(Collectors.toMap(idFn, e -> e, (a, b) -> a));
        int added = 0, changed = 0, unchanged = 0;
        List<String> removedNames = new ArrayList<>();
        for (E cur : current) {
            if (!incMap.containsKey(idFn.apply(cur))) {
                removedNames.add(nameFn.apply(cur));
            }
        }
        for (E inc : incoming) {
            if (!curMap.containsKey(idFn.apply(inc))) {
                added++;
            } else {
                E cur = curMap.get(idFn.apply(inc));
                if (!java.util.Objects.equals(nameFn.apply(cur), nameFn.apply(inc))) {
                    changed++;
                } else {
                    unchanged++;
                }
            }
        }
        return new TenantBackupRestorePort.PromotionPreview.EntityDiff(added, changed, removedNames.size(), unchanged, removedNames);
    }

    private boolean restoreDatabase(String tenantId, TenantBackupData backupData, boolean bundle) {
        // Rewrite product image URLs to match the new tenant ID
        if (backupData.getProducts() != null) {
            for (var prod : backupData.getProducts()) {
                if (prod.getImage() != null) {
                    prod.setImage(rewriteImageUrl(prod.getImage(), tenantId));
                }
            }
        }

        // Resolve parent references for child/translation entities to prevent TransientPropertyValueException
        org.hibernate.Session session = entityManager.unwrap(org.hibernate.Session.class);

        if (backupData.getCustomizationOptions() != null) {
            for (var opt : backupData.getCustomizationOptions()) {
                if (opt.getCustomization() != null && opt.getCustomization().getId() != null) {
                    opt.setCustomization(session.getReference(es.brasatech.fastbite.jpa.customization.CustomizationEntity.class, opt.getCustomization().getId()));
                }
            }
        }

        // Backups made before translations moved into each row carry them as separate rows
        applyLegacyTranslations(backupData.getGroups(), backupData.getGroupTranslations(), "group",
                GroupEntity::getId, GroupEntity::setTranslations);
        applyLegacyTranslations(backupData.getProducts(), backupData.getProductTranslations(), "product",
                ProductEntity::getId, ProductEntity::setTranslations);
        applyLegacyTranslations(backupData.getCustomizations(), backupData.getCustomizationTranslations(), "customization",
                CustomizationEntity::getId, CustomizationEntity::setTranslations);
        List<CustomizationOptionEntity> options = new ArrayList<>(backupData.getCustomizationOptions());
        backupData.getCustomizations().forEach(c -> options.addAll(c.getOptions()));
        applyLegacyTranslations(options, backupData.getCustomizationOptionTranslations(), "customizationOption",
                CustomizationOptionEntity::getId, CustomizationOptionEntity::setTranslations);
        applyLegacyTranslations(backupData.getDiscountRules(), backupData.getDiscountRuleTranslations(), "discountRule",
                DiscountRuleEntity::getId, DiscountRuleEntity::setTranslations);
        applyLegacyTranslations(backupData.getTables(), backupData.getTableTranslations(), "table",
                TableEntity::getId, TableEntity::setTranslations);

        // Populate database (ordered to satisfy dependencies using Hibernate replicate)
        replicateAll(backupData.getGroups());
        replicateAll(backupData.getProducts());
        replicateAll(backupData.getCustomizations());
        replicateAll(backupData.getTables());
        replicateAll(backupData.getDiscountRules());
        replicateAll(backupData.getOrders());
        if (backupData.getUsers() != null) {
            for (UserEntity user : backupData.getUsers()) {
                if (isPlatformSchema(tenantId)) {
                    // Older demo archives can contain platform owners: never restore those through a restaurant.
                    if (!isDemoStaff(user)) continue;
                    if (userJpaRepository.existsById(user.getId()) || userJpaRepository.findByUsername(user.getUsername()).isPresent()) {
                        throw new IllegalArgumentException("Backup staff account conflicts with a protected platform account");
                    }
                }
                // Restored accounts belong to the destination restaurant, not the source archive.
                user.setTenantId(tenantId);
                replicateAll(List.of(user));
            }
        }
        replicateAll(backupData.getPaymentConfigs());
        boolean forceTakeaway = freePlanLock.locked(tenantId);
        if (backupData.getFormatVersion() >= 2) entityManager.createNativeQuery("DELETE FROM restaurant_settings").executeUpdate();
        if (backupData.getRestaurantSettings() != null) {
            if (forceTakeaway) {
                backupData.getRestaurantSettings().setTakeaway(true);
            }
            entityManager.merge(backupData.getRestaurantSettings());
        } else if (forceTakeaway) {
            var existingSettings = entityManager.find(es.brasatech.fastbite.jpa.settings.RestaurantSettingsEntity.class, 1);
            if (existingSettings != null && !existingSettings.isTakeaway()) {
                existingSettings.setTakeaway(true);
                entityManager.merge(existingSettings);
            }
        }
        boolean fiscalProfileLocked = false;
        boolean hasRealTickets = tickets.anyRealTicket();
        boolean openedInProduction = bundle && isLocationOpened(tenantId);
        if (hasRealTickets || openedInProduction) {
            FiscalProfileEntity existing = entityManager.find(FiscalProfileEntity.class, FiscalProfileEntity.ID);
            if (existing != null && backupData.getFiscalProfile() != null) {
                FiscalProfileEntity incoming = backupData.getFiscalProfile();
                boolean existingHasTaxId = existing.getTaxId() != null && !existing.getTaxId().isBlank();
                if (hasRealTickets) {
                    if (!java.util.Objects.equals(incoming.getTaxId(), existing.getTaxId())
                            || !java.util.Objects.equals(incoming.getSeriesPrefix(), existing.getSeriesPrefix())) {
                        fiscalProfileLocked = true;
                    }
                    incoming.setId(FiscalProfileEntity.ID);
                    incoming.setTaxId(existing.getTaxId());
                    incoming.setSeriesPrefix(existing.getSeriesPrefix());
                } else if (existingHasTaxId) {
                    if (!java.util.Objects.equals(incoming.getTaxId(), existing.getTaxId())) {
                        fiscalProfileLocked = true;
                    }
                    incoming.setId(FiscalProfileEntity.ID);
                    incoming.setTaxId(existing.getTaxId());
                } else {
                    incoming.setId(FiscalProfileEntity.ID);
                }
                entityManager.merge(incoming);
            } else if (existing != null && openedInProduction) {
                // Keep production's fiscal profile intact when opened and incoming bundle carries no fiscal profile.
                fiscalProfileLocked = true;
            } else if (!hasRealTickets) {
                if (backupData.getFormatVersion() >= 3) entityManager.createNativeQuery("DELETE FROM fiscal_profile").executeUpdate();
                if (backupData.getFiscalProfile() != null) entityManager.merge(backupData.getFiscalProfile());
            }
        } else {
            // Archives from before fiscal profiles leave the destination's profile as it is
            if (backupData.getFormatVersion() >= 3) entityManager.createNativeQuery("DELETE FROM fiscal_profile").executeUpdate();
            if (backupData.getFiscalProfile() != null) entityManager.merge(backupData.getFiscalProfile());
        }
        restoreGuestPrivacyNotice(tenantId, backupData.getGuestPrivacyNotice(), backupData.getActivePrivacyPdfBytes());
        entityManager.flush();
        if (!bundle) {
            restoreOrderCounter(backupData.getOrderCounter());
        }
        return fiscalProfileLocked;

    }

    private boolean isLocationOpened(String tenantId) {
        try {
            List<?> rows = entityManager.createNativeQuery("SELECT opened FROM public.owner_onboarding WHERE tenant_id = ?1")
                    .setParameter(1, tenantId)
                    .getResultList();
            return !rows.isEmpty() && Boolean.TRUE.equals(rows.getFirst());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void restoreGuestPrivacyNotice(String tenantId,
            es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity incoming, byte[] pdfBytes) {
        if (incoming == null || pdfBytes == null || pdfBytes.length == 0) {
            return;
        }
        es.brasatech.fastbite.application.settings.GuestPrivacyNoticeService.validatePdf(pdfBytes);
        String incomingSha256 = es.brasatech.fastbite.application.settings.GuestPrivacyNoticeService.sha256Hex(pdfBytes);
        List<es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity> currentActive = entityManager.createQuery(
                "SELECT n FROM GuestPrivacyNotice n WHERE n.active = true ORDER BY n.version DESC",
                es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity.class).setMaxResults(1).getResultList();
        if (!currentActive.isEmpty() && incomingSha256.equalsIgnoreCase(currentActive.getFirst().getSha256())) {
            return;
        }
        int nextVersion = ((Number) entityManager.createNativeQuery(
                "SELECT COALESCE(MAX(version), 0) + 1 FROM guest_privacy_notices").getSingleResult()).intValue();
        java.time.Instant uploadedAt = incoming.getUploadedAt() != null ? incoming.getUploadedAt() : java.time.Instant.now();
        Path tenantDocs = es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeServiceJpaImpl.resolveTenantDocumentsPath(uploadDirectory, tenantId);
        String relativePath = "privacy/privacy-v" + nextVersion + "-" + uploadedAt.toEpochMilli() + ".pdf";
        Path targetFile = tenantDocs.resolve(relativePath).normalize();
        if (Files.exists(targetFile)) {
            relativePath = "privacy/privacy-v" + nextVersion + "-" + uploadedAt.toEpochMilli()
                    + "-" + Math.abs(System.nanoTime() % 100_000) + ".pdf";
            targetFile = tenantDocs.resolve(relativePath).normalize();
        }
        try {
            Files.createDirectories(targetFile.getParent());
            Files.write(targetFile, pdfBytes, java.nio.file.StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write restored privacy notice PDF", e);
        }
        entityManager.createNativeQuery("UPDATE guest_privacy_notices SET active = FALSE WHERE active = TRUE").executeUpdate();
        es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity restored = new es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity();
        restored.setVersion(nextVersion);
        restored.setFileName(es.brasatech.fastbite.application.settings.GuestPrivacyNoticeService.sanitizeFileName(incoming.getFileName()));
        restored.setStoragePath(relativePath);
        restored.setFileSize(pdfBytes.length);
        restored.setSha256(incomingSha256);
        String uploader = incoming.getUploadedBy();
        restored.setUploadedBy((uploader == null || uploader.isBlank()) ? "owner" : (uploader.length() > 100 ? uploader.substring(0, 100) : uploader));
        restored.setUploadedAt(uploadedAt);
        restored.setActive(true);
        entityManager.persist(restored);
    }

    @Override
    public void cleanTenantData(String tenantId) {
        Path destination = tenantMediaPath(tenantId);
        try (BackupMediaReplacement media = new BackupMediaReplacement(destination)) {
            inTenantTransaction(tenantId, false, () -> {
                cleanDatabase(tenantId);
                media.install();
            });
            media.committed();
        } catch (IOException e) {
            throw new IllegalStateException("Clean tenant media failed", e);
        }
    }

    private void cleanForBundle(String tenantId, List<TableEntity> incomingTables) {
        try {
            entityManager.createNativeQuery("DELETE FROM group_products").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM groups").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM product_customizations").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM products").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM customization_options").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM customizations").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM discount_rules").executeUpdate();

            if (incomingTables == null || incomingTables.isEmpty()) {
                entityManager.createNativeQuery("DELETE FROM table_orders").executeUpdate();
                entityManager.createNativeQuery("DELETE FROM dining_tables").executeUpdate();
            } else {
                List<String> incomingIds = incomingTables.stream().map(TableEntity::getId).toList();
                entityManager.createNativeQuery("DELETE FROM table_orders WHERE table_id NOT IN (:ids)")
                        .setParameter("ids", incomingIds)
                        .executeUpdate();
                entityManager.createNativeQuery("DELETE FROM dining_tables WHERE id NOT IN (:ids)")
                        .setParameter("ids", incomingIds)
                        .executeUpdate();
            }

            entityManager.flush();
            entityManager.clear();
        } catch (Exception e) {
            log.error("Failed to clean bundle data for tenant: " + tenantId, e);
            throw new RuntimeException("Clean bundle data failed", e);
        }
    }

    private void cleanDatabase(String tenantId) {
        try {

            // 1. Delete all database records (reverse dependency order using native queries to handle element collections)
            entityManager.createNativeQuery("DELETE FROM table_orders").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM dining_tables").executeUpdate();
            
            entityManager.createNativeQuery("DELETE FROM cart_item_customizations").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM cart_items").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM orders").executeUpdate();
            
            entityManager.createNativeQuery("DELETE FROM group_products").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM groups").executeUpdate();
            
            entityManager.createNativeQuery("DELETE FROM product_customizations").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM products").executeUpdate();
            
            entityManager.createNativeQuery("DELETE FROM customization_options").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM customizations").executeUpdate();
            
            entityManager.createNativeQuery("DELETE FROM discount_rules").executeUpdate();
            
            if (isPlatformSchema(tenantId)) {
                String staff = "SELECT u.id FROM users u WHERE LOWER(u.tenant_id) IN ('kebab', 'default') "
                        + "AND NOT EXISTS (SELECT 1 FROM user_roles r WHERE r.user_id = u.id AND r.role = 'OWNER')";
                entityManager.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (" + staff + ")").executeUpdate();
                entityManager.createNativeQuery("DELETE FROM users WHERE id IN (" + staff + ")").executeUpdate();
            } else {
                entityManager.createNativeQuery("DELETE FROM user_roles").executeUpdate();
                entityManager.createNativeQuery("DELETE FROM users").executeUpdate();
            }
            
            entityManager.createNativeQuery("DELETE FROM payment_modes").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM money_denominations").executeUpdate();
            entityManager.createNativeQuery("DELETE FROM payment_configs").executeUpdate();

            entityManager.flush();
            entityManager.clear();


        } catch (Exception e) {
            log.error("Failed to clean data for tenant: " + tenantId, e);
            throw new RuntimeException("Clean tenant data failed", e);
        }
    }

    private <T> T inTenantTransaction(String tenantId, boolean readOnly, Supplier<T> work) {
        String originalTenant = TenantContext.getCurrentTenant();
        TenantContext.setCurrentTenant(tenantId);
        try {
            // Tenant must be selected before Hibernate opens its session. Suspend any caller's session.
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            transaction.setReadOnly(readOnly);
            return transaction.execute(status -> work.get());
        } finally {
            if (originalTenant == null) TenantContext.clear();
            else TenantContext.setCurrentTenant(originalTenant);
        }
    }

    private void inTenantTransaction(String tenantId, boolean readOnly, Runnable work) {
        inTenantTransaction(tenantId, readOnly, () -> {
            work.run();
            return null;
        });
    }

    private static boolean isPlatformSchema(String tenantId) {
        return "default".equalsIgnoreCase(tenantId);
    }

    private static boolean isDemoStaff(UserEntity user) {
        return isPlatformSchema(user.getTenantId())
                && (user.getRoles() == null || !user.getRoles().contains(es.brasatech.fastbite.domain.user.Role.OWNER));
    }

    private Path tenantMediaPath(String tenantId) {
        if (tenantId == null || !tenantId.matches("[a-zA-Z0-9_]+")) {
            throw new IllegalArgumentException("Invalid backup tenant identifier");
        }
        Path root = Paths.get(uploadDirectory).toAbsolutePath().normalize();
        Path path = root.resolve(tenantId).normalize();
        for (Path parent = path; parent != null; parent = parent.getParent()) {
            if (Files.isSymbolicLink(parent)) throw new IllegalArgumentException("Media path contains a symbolic link");
        }
        if (!path.startsWith(root) || path.equals(root)) throw new IllegalArgumentException("Invalid media path");
        return path;
    }

    private TenantBackupData readArchive(InputStream input, Path stagedMedia) throws IOException {
        TenantBackupData data = null;
        ByteArrayOutputStream privacyPdfOut = null;
        long remaining = 256L * 1024 * 1024;
        java.util.Set<Path> files = new java.util.HashSet<>();
        try (ZipInputStream zip = new ZipInputStream(input)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = entry.getName().replace("\\", "/");
                ByteArrayOutputStream json = null;
                OutputStream target;
                if ("data.json".equalsIgnoreCase(name) || name.endsWith("/data.json")) {
                    if (data != null) throw new IOException("Duplicate data.json");
                    json = new ByteArrayOutputStream();
                    target = json;
                } else if ("documents/privacy-active.pdf".equalsIgnoreCase(name) && !entry.isDirectory()) {
                    if (privacyPdfOut != null) throw new IOException("Duplicate documents/privacy-active.pdf");
                    privacyPdfOut = new ByteArrayOutputStream();
                    target = privacyPdfOut;
                } else if (name.startsWith("media/") && !entry.isDirectory()) {
                    Path file = stagedMedia.resolve(name.substring(6)).normalize();
                    if (!file.startsWith(stagedMedia) || file.equals(stagedMedia) || !files.add(file)) {
                        throw new IOException("Invalid or duplicate backup media path");
                    }
                    Files.createDirectories(file.getParent());
                    target = Files.newOutputStream(file);
                } else {
                    target = OutputStream.nullOutputStream();
                }
                try (OutputStream out = target) {
                    byte[] buffer = new byte[8192];
                    for (int read; (read = zip.read(buffer)) != -1;) {
                        remaining -= read;
                        if (remaining < 0) throw new IOException("Backup exceeds 256 MiB expanded limit");
                        out.write(buffer, 0, read);
                    }
                }
                if (json != null) {
                    data = objectMapper.readValue(json.toByteArray(), TenantBackupData.class);
                    if (data == null || data.getFormatVersion() < 1 || data.getFormatVersion() > 3) {
                        throw new IOException("Invalid or unsupported backup format");
                    }
                }
                zip.closeEntry();
            }
        }
        if (data == null) throw new IOException("Invalid backup file: data.json not found");
        if (privacyPdfOut != null) {
            data.setActivePrivacyPdfBytes(privacyPdfOut.toByteArray());
        }
        return data;
    }

    private void replicateAll(List<?> entities) {
        if (entities == null) return;
        org.hibernate.Session session = entityManager.unwrap(org.hibernate.Session.class);
        for (Object entity : entities) {
            session.replicate(entity, org.hibernate.ReplicationMode.OVERWRITE);
        }
    }

    private void restoreOrderCounter(OrderCounterBackup saved) {
        java.time.LocalDate today = java.time.LocalDate.now(ordersTimeZone);
        int highestOrder = ((Number) entityManager.createNativeQuery("SELECT COALESCE(MAX(order_number), 0) FROM orders WHERE created_at >= :start AND created_at < :end")
                .setParameter("start", today.atStartOfDay()).setParameter("end", today.plusDays(1).atStartOfDay()).getSingleResult()).intValue();
        int restoredCounter = saved != null && today.equals(saved.businessDay()) ? saved.lastNumber() : 0;
        // Keep numbers already issued today in the destination; older backups must never rewind them.
        entityManager.createNativeQuery("UPDATE order_counter SET last_number = GREATEST(CASE WHEN business_day = :today THEN last_number ELSE 0 END, :restored), business_day = :today WHERE id = 1")
                .setParameter("today", today).setParameter("restored", Math.max(highestOrder, restoredCounter)).executeUpdate();
    }

    public record OrderCounterBackup(java.time.LocalDate businessDay, int lastNumber) {}

    // Inner DTO helper for serialization
    @lombok.Data
    public static class TenantBackupData {
        // Older demo/translation archives have no explicit version.
        private int formatVersion = 1;
        /** The FastBite version that exported it; absent in archives made before it was recorded. */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String appVersion;
        /** A production bundle, for promoting a sandbox location, rather than a backup. */
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        private boolean productionBundle;
        private List<GroupEntity> groups = new ArrayList<>();
        private List<ProductEntity> products = new ArrayList<>();
        private List<CustomizationEntity> customizations = new ArrayList<>();
        private List<CustomizationOptionEntity> customizationOptions = new ArrayList<>();
        private List<TableEntity> tables = new ArrayList<>();
        private List<DiscountRuleEntity> discountRules = new ArrayList<>();
        private List<OrderEntity> orders = new ArrayList<>();
        private List<UserEntity> users = new ArrayList<>();
        private List<PaymentConfigEntity> paymentConfigs = new ArrayList<>();
        private es.brasatech.fastbite.jpa.settings.RestaurantSettingsEntity restaurantSettings;
        /** The location's own theme, when it has one; archives made before it was recorded have none. */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String locationTheme;
        private FiscalProfileEntity fiscalProfile;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private es.brasatech.fastbite.jpa.legal.GuestPrivacyNoticeEntity guestPrivacyNotice;
        @com.fasterxml.jackson.annotation.JsonIgnore
        private byte[] activePrivacyPdfBytes;
        private OrderCounterBackup orderCounter;

        // Legacy: translations as separate rows, only present in backups made before translations
        // moved into each entity. Read on restore, never written.
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<Map<String, Object>> groupTranslations = new ArrayList<>();
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<Map<String, Object>> productTranslations = new ArrayList<>();
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<Map<String, Object>> customizationTranslations = new ArrayList<>();
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<Map<String, Object>> customizationOptionTranslations = new ArrayList<>();
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<Map<String, Object>> discountRuleTranslations = new ArrayList<>();
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<Map<String, Object>> tableTranslations = new ArrayList<>();
    }

    /** Merges legacy translation rows ({parentKey: {id}, language, name, description}) into their parent entities. */
    private static <E> void applyLegacyTranslations(List<E> entities, List<Map<String, Object>> rows, String parentKey,
                                                    Function<E, String> id,
                                                    BiConsumer<E, Map<String, Map<String, String>>> setTranslations) {
        if (entities == null || rows == null || rows.isEmpty()) {
            return;
        }
        Map<String, Map<String, Map<String, String>>> byParent = new HashMap<>();
        for (Map<String, Object> row : rows) {
            if (row.get(parentKey) instanceof Map<?, ?> parent && row.get("language") instanceof String language) {
                Map<String, String> fields = byParent.computeIfAbsent(String.valueOf(parent.get("id")), k -> new HashMap<>())
                        .computeIfAbsent(language, k -> new HashMap<>());
                for (String field : List.of("name", "description")) {
                    if (row.get(field) instanceof String value && !value.isBlank()) {
                        fields.put(field, value);
                    }
                }
            }
        }
        for (E entity : entities) {
            Map<String, Map<String, String>> translations = byParent.get(id.apply(entity));
            if (translations != null) {
                setTranslations.accept(entity, translations);
            }
        }
    }

    private String rewriteImageUrl(String originalUrl, String newTenantId) {
        if (originalUrl == null) return null;
        if (originalUrl.startsWith("/user-images/")) {
            String remainder = originalUrl.substring("/user-images/".length());
            int nextSlash = remainder.indexOf('/');
            if (nextSlash != -1) {
                return "/user-images/" + newTenantId + remainder.substring(nextSlash);
            }
        }
        if (originalUrl.startsWith("media/")) {
            return "/user-images/" + newTenantId + "/" + originalUrl.substring("media/".length());
        }
        return originalUrl;
    }
}
