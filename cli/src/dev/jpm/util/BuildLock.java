package dev.jpm.util;

import dev.jpm.api.log.Log;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Lets one jpm at a time write a build folder (ADR 0031). The lock is a file next to the folder, never in it, so that
 * deleting the folder leaves the lock alone; the operating system frees it when jpm ends, however it ends. A thread
 * may take a lock it has again, and so may a jpm started by a script the holder runs ({@link #childEnv}), since the
 * holder waits for that script.
 */
public final class BuildLock {
    /**
     * The environment variable with the lock files that the jpm which started this process holds, joined with the
     * platform's path separator.
     */
    public static final String HELD = "JPM_HELD_LOCKS";

    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private BuildLock() {
    }

    /**
     * Runs {@code work} while holding {@code file}, waiting first for the jpm that holds it; {@code what} names what
     * that one builds, for the message. Where a lock file cannot be made or locked, as on some network file systems,
     * the work runs without it.
     */
    public static <T> T hold(Path file, String what, Supplier<T> work) {
        Path key = real(file);
        if (inherited(System.getenv(HELD), key)) return work.get();
        ReentrantLock own = LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
        own.lock();
        try {
            if (own.getHoldCount() > 1) return work.get();
            try (FileChannel channel = open(key); FileLock ignored = channel == null ? null : lock(channel, key, what)) {
                return work.get();
            } catch (IOException e) {
                throw JpmException.io("Could not close the lock " + key, e);
            }
        } finally {
            own.unlock();
        }
    }

    /**
     * What a process that the current thread starts and waits for needs in its environment, so that a jpm in it does
     * not wait for the locks held here.
     */
    public static Map<String, String> childEnv() {
        Map<String, String> out = new TreeMap<>();
        List<String> mine = LOCKS.entrySet().stream().filter(e -> e.getValue().isHeldByCurrentThread()).map(e -> e.getKey().toString()).sorted().toList();
        if (mine.isEmpty()) return out;
        String before = System.getenv(HELD);
        String all = String.join(File.pathSeparator, mine);
        out.put(HELD, before == null || before.isEmpty() ? all : before + File.pathSeparator + all);
        return out;
    }

    static boolean inherited(String held, Path file) {
        return held != null && List.of(held.split(File.pathSeparator)).contains(file.toString());
    }

    private static Path real(Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        try {
            return Files.createDirectories(absolute.getParent()).toRealPath().resolve(absolute.getFileName());
        } catch (IOException e) {
            return absolute;
        }
    }

    private static FileChannel open(Path file) {
        try {
            return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        } catch (IOException e) {
            Log.debug("building without the lock " + file + ": " + e.getMessage());
            return null;
        }
    }

    private static FileLock lock(FileChannel channel, Path file, String what) {
        try {
            FileLock free = channel.tryLock();
            if (free != null) return free;
            Log.step("Waiting", "for another jpm that is building " + what);
            return channel.lock();
        } catch (IOException e) {
            Log.debug("building without the lock " + file + ": " + e.getMessage());
            return null;
        }
    }
}
