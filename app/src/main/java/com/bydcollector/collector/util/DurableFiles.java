package com.bydcollector.collector.util;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;

/** Checked file commits; callers serialize access to each target. */
public final class DurableFiles {
    private DurableFiles() { }

    public static boolean exists(File target) {
        return target.exists() || new File(target.getPath() + ".bak").exists();
    }

    public static FileInputStream openRead(File target) throws IOException {
        recoverLegacy(target);
        // A previous rename may have succeeded while directory sync reported failure.
        syncFile(target);
        syncDirectory(target.getAbsoluteFile().getParentFile());
        return new FileInputStream(target);
    }

    public static void write(File target, byte[] bytes) throws IOException {
        ensureDirectory(target.getAbsoluteFile().getParentFile());
        recoverLegacy(target);
        File temporary = File.createTempFile("." + target.getName() + "-", ".pending", target.getAbsoluteFile().getParentFile());
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(bytes);
                output.flush();
                output.getFD().sync();
            }
            move(temporary, target);
            if (target.length() != bytes.length || !Arrays.equals(Files.readAllBytes(target.toPath()), bytes))
                throw new IOException("Committed file differs from requested contents: " + target);
        } catch (IOException | RuntimeException error) {
            // A pending file may be the only copy after an interrupted commit; retain it.
            throw new IOException("Cannot commit file " + target + " (pending=" + temporary + ")", error);
        }
    }

    public static void ensureDirectory(File directory) throws IOException {
        if (directory == null) return;
        // Existing directories are anchors: shell can use /data/local/tmp but cannot read /data/local.
        // Only a directory created here requires committing its entry in the parent.
        if (directory.isDirectory()) return;
        if (directory.exists()) throw new IOException("Not a directory: " + directory);
        File parent = directory.getAbsoluteFile().getParentFile();
        // An existing ancestor is the filesystem anchor, not a directory created by us.
        // In shell context /data/local/tmp is writable while its parent is not readable.
        if (parent != null && !parent.isDirectory()) ensureDirectory(parent);
        if (!directory.mkdir() && !directory.isDirectory()) throw new IOException("Cannot create directory: " + directory);
        syncDirectory(directory.getAbsoluteFile().getParentFile());
    }

    public static void move(File source, File target) throws IOException {
        try { Os.rename(source.getAbsolutePath(), target.getAbsolutePath()); }
        catch (ErrnoException error) { throw new IOException("Cannot rename " + source + " to " + target, error); }
        File from = source.getAbsoluteFile().getParentFile();
        File to = target.getAbsoluteFile().getParentFile();
        syncDirectory(to);
        if (!from.equals(to)) syncDirectory(from);
    }

    public static void syncFile(File file) throws IOException {
        try (FileInputStream input = new FileInputStream(file)) { input.getFD().sync(); }
    }

    public static void syncDirectory(File directory) throws IOException {
        if (!directory.isDirectory()) throw new IOException("Not a directory: " + directory);
        FileDescriptor descriptor;
        try { descriptor = Os.open(directory.getAbsolutePath(), OsConstants.O_RDONLY, 0); }
        catch (ErrnoException error) { throw new IOException("Cannot open directory for sync: " + directory, error); }
        IOException failure = null;
        try { Os.fsync(descriptor); }
        catch (ErrnoException error) { failure = new IOException("Cannot sync directory: " + directory, error); }
        try { Os.close(descriptor); }
        catch (ErrnoException error) {
            if (failure == null) failure = new IOException("Cannot close directory: " + directory, error);
            else failure.addSuppressed(error);
        }
        if (failure != null) throw failure;
    }

    private static void recoverLegacy(File target) throws IOException {
        File backup = new File(target.getPath() + ".bak");
        if (backup.exists()) {
            if (!backup.isFile()) throw new IOException("Invalid AtomicFile backup: " + backup);
            if (target.exists()) retainInterrupted(target);
            move(backup, target);
        }
        File pending = new File(target.getPath() + ".new");
        if (pending.exists()) retainInterrupted(pending);
    }

    private static void retainInterrupted(File file) throws IOException {
        move(file, new File(file.getPath() + ".interrupted-" + UUID.randomUUID()));
    }
}
