package es.brasatech.fastbite.application.tenant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * File-system (GCS-mounted in Cloud Run) cold storage for archived idle sandbox setups.
 * Uses a sibling prefix of {@code image.upload.directory} and refuses paths inside the public
 * image upload directory, path traversal, or symlinks.
 */
@Component
public class LocalSandboxArchiveStorage implements SandboxArchiveStoragePort {

    private static final Logger log = LoggerFactory.getLogger(LocalSandboxArchiveStorage.class);
    private static final int BUFFER_SIZE = 16 * 1024;

    private final Path archivesRoot;

    public LocalSandboxArchiveStorage(
            @Value("${image.upload.directory:uploads/images}") String imageUploadDir,
            @Value("${fastbite.sandbox.pruning.archives-directory:}") String archivesDir) {
        Path imagePath = Paths.get(Objects.requireNonNull(imageUploadDir, "imageUploadDir"))
                .toAbsolutePath().normalize();
        if (archivesDir != null && !archivesDir.isBlank()) {
            this.archivesRoot = Paths.get(archivesDir).toAbsolutePath().normalize();
        } else {
            this.archivesRoot = imagePath.resolveSibling("sandbox-archives").normalize();
        }
        if (this.archivesRoot.startsWith(imagePath) || this.archivesRoot.equals(imagePath)) {
            throw new IllegalStateException("Sandbox archives directory (" + this.archivesRoot
                    + ") must not be inside the public image upload directory (" + imagePath + ")");
        }
    }

    public Path getArchivesRoot() {
        return archivesRoot;
    }

    @Override
    public StoredArchive writeAndVerify(String tenantId, ArchiveWriter writer) throws IOException {
        String cleanTenant = TenantRegistrationRules.tenantId(tenantId);
        Path tenantDir = resolveTenantDir(cleanTenant);
        Files.createDirectories(tenantDir);
        if (Files.isSymbolicLink(tenantDir)) {
            throw new IOException("Refusing to write archive into symbolic link directory: " + tenantDir);
        }

        String fileName = UUID.randomUUID() + ".zip";
        Path target = tenantDir.resolve(fileName).normalize();
        if (!target.startsWith(tenantDir) || !target.getParent().equals(tenantDir)) {
            throw new IOException("Invalid archive target path");
        }

        long writtenBytes;
        String writtenSha256;
        try {
            MessageDigest writeDigest = sha256();
            CountingOutputStream counter;
            try (OutputStream raw = Files.newOutputStream(target);
                 CountingOutputStream cos = new CountingOutputStream(raw);
                 DigestOutputStream dos = new DigestOutputStream(cos, writeDigest)) {
                counter = cos;
                writer.write(dos);
                dos.flush();
            }
            writtenBytes = counter.count();
            writtenSha256 = HexFormat.of().formatHex(writeDigest.digest());
        } catch (IOException | RuntimeException e) {
            deleteQuietly(target);
            if (e instanceof IOException io) {
                throw io;
            }
            throw new IOException("Failed to write sandbox archive for " + cleanTenant + ": " + e.getMessage(), e);
        }

        if (writtenBytes <= 0) {
            deleteQuietly(target);
            throw new IOException("Sandbox archive for " + cleanTenant + " is empty");
        }

        // Mandatory read-back verification (size + SHA-256) before caller may drop the live copy.
        ReadBackResult readBack;
        try {
            readBack = readBack(target);
        } catch (IOException e) {
            deleteQuietly(target);
            throw new IOException("Sandbox archive read-back failed for " + cleanTenant + ": " + e.getMessage(), e);
        }
        if (readBack.sizeBytes() != writtenBytes || !writtenSha256.equals(readBack.sha256())) {
            deleteQuietly(target);
            throw new IOException("Sandbox archive read-back mismatch for " + cleanTenant
                    + " (expected size=" + writtenBytes + ", actual=" + readBack.sizeBytes() + ")");
        }

        String relativePath = cleanTenant + "/" + fileName;
        return new StoredArchive(relativePath, writtenBytes, writtenSha256);
    }

    @Override
    public boolean verifyArchive(String relativePath, Long expectedSizeBytes, String expectedSha256) {
        try {
            Path target = resolveSafeRelativePath(relativePath);
            if (!Files.exists(target) || Files.isSymbolicLink(target) || !Files.isRegularFile(target)) {
                return false;
            }
            ReadBackResult readBack = readBack(target);
            if (readBack.sizeBytes() <= 0) {
                return false;
            }
            if (expectedSizeBytes != null && readBack.sizeBytes() != expectedSizeBytes) {
                return false;
            }
            return expectedSha256 == null || expectedSha256.isBlank()
                    || expectedSha256.equalsIgnoreCase(readBack.sha256());
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Sandbox archive verification failed for '{}': {}", relativePath, e.getMessage());
            return false;
        }
    }

    @Override
    public InputStream openArchive(String relativePath) throws IOException {
        Path target = resolveSafeRelativePath(relativePath);
        if (!Files.exists(target) || Files.isSymbolicLink(target) || !Files.isRegularFile(target)) {
            throw new IOException("Sandbox archive not found: " + relativePath);
        }
        return Files.newInputStream(target);
    }

    @Override
    public boolean deleteArchive(String relativePath) throws IOException {
        if (relativePath == null || relativePath.isBlank()) {
            return true;
        }
        Path target = resolveSafeRelativePath(relativePath);
        if (Files.isSymbolicLink(target)) {
            throw new IOException("Refusing to delete symbolic link archive: " + relativePath);
        }
        Files.deleteIfExists(target);
        return true;
    }

    private Path resolveTenantDir(String cleanTenant) {
        Path tenantDir = archivesRoot.resolve(cleanTenant).normalize();
        if (!tenantDir.startsWith(archivesRoot) || tenantDir.equals(archivesRoot)) {
            throw new IllegalArgumentException("Invalid tenant archive directory");
        }
        return tenantDir;
    }

    private Path resolveSafeRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()
                || relativePath.contains("..")
                || relativePath.startsWith("/")
                || relativePath.startsWith("\\")) {
            throw new IllegalArgumentException("Invalid archive path");
        }
        Path resolved = archivesRoot.resolve(relativePath).normalize();
        if (!resolved.startsWith(archivesRoot) || resolved.equals(archivesRoot)) {
            throw new IllegalArgumentException("Archive path escapes storage root");
        }
        return resolved;
    }

    private record ReadBackResult(long sizeBytes, String sha256) {
    }

    private static ReadBackResult readBack(Path file) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
            throw new IOException("Archive file is missing or not a regular file");
        }
        MessageDigest digest = sha256();
        long total = 0;
        byte[] buf = new byte[BUFFER_SIZE];
        try (InputStream in = Files.newInputStream(file);
             DigestInputStream dis = new DigestInputStream(in, digest)) {
            int n;
            while ((n = dis.read(buf)) != -1) {
                total += n;
            }
        }
        return new ReadBackResult(total, HexFormat.of().formatHex(digest.digest()));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private long count;

        CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        long count() {
            return count;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            count += len;
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
