package es.brasatech.fastbite.application.tenant;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Cold storage for archived idle sandbox setups (ZIP format identical to "Download configuration").
 * Stored under a dedicated prefix outside the public image upload directory.
 */
public interface SandboxArchiveStoragePort {

    @FunctionalInterface
    interface ArchiveWriter {
        void write(OutputStream out) throws IOException;
    }

    record StoredArchive(String relativePath, long sizeBytes, String sha256) {
    }

    /**
     * Writes an archive for {@code tenantId}, then reads it back from storage and verifies both
     * byte size and SHA-256 checksum. If writing or read-back verification fails, any partial file
     * is deleted and an {@link IOException} is thrown so the live sandbox copy is never dropped.
     */
    StoredArchive writeAndVerify(String tenantId, ArchiveWriter writer) throws IOException;

    /**
     * Reads back an existing archive and verifies it exists, is readable, and matches the expected
     * size and SHA-256 checksum (when provided).
     */
    boolean verifyArchive(String relativePath, Long expectedSizeBytes, String expectedSha256);

    /**
     * Opens an existing archive for reading.
     */
    InputStream openArchive(String relativePath) throws IOException;

    /**
     * Deletes an archive from cold storage. Returns {@code true} if a file was deleted or already absent.
     */
    boolean deleteArchive(String relativePath) throws IOException;
}
