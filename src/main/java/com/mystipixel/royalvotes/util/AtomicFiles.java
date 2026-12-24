package com.mystipixel.royalvotes.util;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/** Whole-file writes that a crash or a full disk cannot turn into a half-written file. */
public final class AtomicFiles {

    private AtomicFiles() {
    }

    /**
     * Replace {@code target} with {@code content}: written to a temp file beside it, forced to disk, then
     * moved into place. With {@code keepBackup} the file being replaced is first copied to
     * {@code <name>.bak}, so the last state before this write survives one bad write or a bad hand edit.
     */
    public static void write(Path target, String content, boolean keepBackup) throws IOException {
        Path folder = target.toAbsolutePath().getParent();
        Files.createDirectories(folder);
        Path temp = folder.resolve(target.getFileName() + ".tmp");
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer bytes = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            // without this a power cut can leave the renamed file empty on some filesystems
            channel.force(true);
        }
        if (keepBackup && Files.isRegularFile(target)) {
            // a copy, not a move: there is never a moment with no data file on disk
            Files.copy(target, backupOf(target), StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static Path backupOf(Path target) {
        return target.resolveSibling(target.getFileName() + ".bak");
    }
}
