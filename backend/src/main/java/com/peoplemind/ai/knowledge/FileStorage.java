package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.common.config.StorageProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Private document file store on the {@code document_storage} volume. Storage keys are generated
 * ({@code <tenantId>/<uuid>}) and validated against the same pattern as the database constraint; the uploaded
 * file name is never part of a path. Files are written atomically with owner-only permissions.
 */
@Component
public class FileStorage {

    static final Pattern KEY = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/"
            + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    private final Path root;

    public FileStorage(StorageProperties props) {
        this.root = Path.of(props.path()).toAbsolutePath().normalize();
    }

    /** Stores the bytes under a new key and returns the key. */
    public String store(UUID tenantId, byte[] content) {
        String key = tenantId + "/" + UUID.randomUUID();
        Path target = resolve(key);
        try {
            Files.createDirectories(target.getParent());
            Path tmp = Files.createTempFile(target.getParent(), ".upload-", ".tmp");
            try {
                Files.write(tmp, content);
                setOwnerOnly(tmp);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            return key;
        } catch (FileAlreadyExistsException e) {
            throw new IllegalStateException("storage key collision", e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Reads a stored file. The key must belong to {@code tenantId} (defence in depth: the key comes from a
     * tenant-scoped row, but a key of another tenant is refused even if a row were ever wrong).
     */
    public byte[] read(UUID tenantId, String key) {
        if (tenantId == null || key == null || !key.startsWith(tenantId + "/")) {
            throw new IllegalArgumentException("storage key does not belong to the tenant");
        }
        try {
            return Files.readAllBytes(resolve(key));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public boolean exists(String key) {
        return Files.isRegularFile(resolve(key));
    }

    public void delete(String key) {
        try {
            Files.deleteIfExists(resolve(key));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Path resolve(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("invalid storage key");
        }
        Path p = root.resolve(key).normalize();
        if (!p.startsWith(root)) {
            throw new IllegalArgumentException("invalid storage key");
        }
        return p;
    }

    private static void setOwnerOnly(Path p) {
        try {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // non-POSIX file systems (developer machines); the container volume is POSIX
        }
    }
}
