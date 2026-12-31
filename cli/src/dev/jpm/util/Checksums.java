package dev.jpm.util;

import dev.jpm.api.log.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The SHA-256 of files in jpm's home, remembered between runs for as long as a file looks unchanged (ADR 0017): its size
 * and modification time, and where the system has them, its inode and change time, which programs cannot set.
 */
public final class Checksums {
    private static final Map<Path, Checksums> BY_HOME = new ConcurrentHashMap<>();
    private static final long SETTLED_SECONDS = 3;
    private final Path home;
    private final Path file;
    private final Map<String, String> known = new ConcurrentHashMap<>();
    private final AtomicBoolean changed = new AtomicBoolean();

    private Checksums(Path home) {
        this.home = home;
        this.file = home.resolve("cache").resolve("checksums.txt");
        known.putAll(read(file));
    }

    /**
     * The checksums remembered in the current {@link Fs#home()}.
     */
    public static Checksums open() {
        return BY_HOME.computeIfAbsent(Fs.home(), Checksums::new);
    }

    /**
     * The SHA-256 of a file, read only when it is not remembered or the file looks changed.
     */
    public String of(Path jar) {
        if (!jar.startsWith(home)) return Hash.cached(jar);
        String name = Fs.slash(home.relativize(jar));
        Look look;
        try {
            look = Look.at(jar);
        } catch (IOException e) {
            throw JpmException.io("Could not read " + jar, e);
        }
        String line = known.get(name);
        if (line != null && line.length() > 65 && line.substring(65).equals(look.text())) return line.substring(0, 64);
        String sha = Hash.cached(jar);
        if (look.settled() && name.indexOf('\t') < 0 && name.indexOf('\n') < 0) {
            known.put(name, sha + " " + look.text());
            changed.set(true);
        }
        return sha;
    }

    /**
     * Writes what was found since the last time, without the files that are gone.
     */
    public void save() {
        if (!changed.getAndSet(false)) return;
        Map<String, String> all = new TreeMap<>(read(file));
        all.putAll(known);
        StringBuilder text = new StringBuilder();
        all.forEach((name, line) -> {
            if (Files.exists(home.resolve(name))) text.append(line).append('\t').append(name).append('\n');
        });
        try {
            Fs.write(file, text.toString());
        } catch (JpmException e) {
            Log.debug("the checksums are not remembered: " + e.getMessage());
        }
    }

    /**
     * What tells a file from a changed one: its size, times and, where the system has it, its inode.
     */
    record Look(String text, Instant newest) {
        static Look at(Path file) throws IOException {
            if (file.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                Map<String, Object> a = Files.readAttributes(file, "unix:size,lastModifiedTime,ctime,ino");
                Instant modified = ((FileTime) a.get("lastModifiedTime")).toInstant();
                Instant changed = ((FileTime) a.get("ctime")).toInstant();
                return new Look(
                        a.get("size") + " " + modified + " " + changed + " " + a.get("ino"),
                        modified.isAfter(changed) ? modified : changed
                );
            }
            BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
            Instant modified = a.lastModifiedTime().toInstant();
            return new Look(a.size() + " " + modified, modified);
        }

        /**
         * Whether it changed long enough ago that another change cannot look the same.
         */
        boolean settled() {
            return newest.isBefore(Instant.now().minusSeconds(SETTLED_SECONDS));
        }
    }

    private static Map<String, String> read(Path file) {
        Map<String, String> out = new TreeMap<>();
        if (!Files.isRegularFile(file)) return out;
        try {
            for (String line : Fs.read(file).split("\n")) {
                int tab = line.indexOf('\t');
                if (tab > 65 && line.charAt(64) == ' ' && line.substring(0, 64).matches("[0-9a-f]{64}"))
                    out.put(line.substring(tab + 1), line.substring(0, tab));
            }
        } catch (JpmException e) {
            Log.debug(e.getMessage());
        }
        return out;
    }
}
