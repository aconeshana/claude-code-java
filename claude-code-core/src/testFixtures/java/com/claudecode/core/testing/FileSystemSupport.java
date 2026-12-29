package com.claudecode.core.testing;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Exercise the filesystem capabilities of the test account, including Windows without Developer Mode. */
public final class FileSystemSupport {
    private FileSystemSupport() {}

    public static boolean supportsSymlinks(Path directory) throws IOException {
        Path probe = directory.resolve("link-probe-" + UUID.randomUUID());
        try {
            Files.createSymbolicLink(probe, Path.of("."));
        } catch (UnsupportedOperationException _) {
            return false;
        } catch (FileSystemException denied) {
            if (File.separatorChar != '\\') throw denied;
            return false;
        }
        Files.delete(probe);
        return true;
    }

    public static void requireSymlinks(Path directory) throws IOException {
        Assumptions.assumeTrue(supportsSymlinks(directory),
            "This filesystem or account cannot create symbolic links");
    }

    public static void assertPrivateFile(Path file) throws IOException {
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file));
            return;
        }
        var view = Files.getFileAttributeView(file, AclFileAttributeView.class);
        assertNotNull(view);
        var entries = view.getAcl();
        assertEquals(1, entries.size(), () -> "Expected an owner-only ACL on " + file + ", got " + entries);
        assertEquals(AclEntryType.ALLOW, entries.getFirst().type());
        assertEquals(view.getOwner(), entries.getFirst().principal());
    }
}
