package dev.jpm.build;

import dev.jpm.build.impl.Minifier;
import dev.jpm.build.impl.Relocator;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Writes reproducible jars.
 */
public final class Jars {
    private Jars() {}

    /**
     * 1980-02-01 00:00, the conventional reproducible-build timestamp. It is set as a local date and time,
     * which zip stores as it is: a time in milliseconds would be converted with the machine's time zone, so
     * the same build would give other bytes in another time zone.
     */
    private static final LocalDateTime TIME = LocalDateTime.of(1980, 2, 1, 0, 0);

    /**
     * Changes when the bytes jpm writes for the same entries change, so that jars jpm keeps between builds
     * (a module's jar, a Git dependency's) are written again.
     */
    public static final String FORMAT = "2";

    private static JarEntry entry(String name) {
        JarEntry e = new JarEntry(name);
        e.setTimeLocal(TIME);
        return e;
    }

    /**
     * Writes a jar from directories (merged in order, earlier wins) with the given manifest attributes.
     * A jar that is already there with the same bytes is left alone: on Windows a jar that a running
     * process has open, like the reload agent of {@code jpm dev}, can't be replaced.
     */
    public static void write(Path jar, List<Path> dirs, Map<String, String> attrs) {
        Map<String, Path> entries = new TreeMap<>();
        for (Path d : dirs) {
            for (Path f : Fs.files(d, null)) {
                String name = Fs.slash(d.relativize(f));
                if (name.equals("META-INF/MANIFEST.MF")) continue;
                entries.putIfAbsent(name, f);
            }
        }
        Fs.mkdirs(jar.getParent());
        Path tmp = jar.resolveSibling(jar.getFileName() + ".tmp");
        try (OutputStream os = Files.newOutputStream(tmp); JarOutputStream out = new JarOutputStream(os)) {
            Manifest mf = new Manifest();
            mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
            mf.getMainAttributes().putValue("Created-By", "jpm");
            for (Map.Entry<String, String> e : attrs.entrySet())
                mf.getMainAttributes().putValue(e.getKey(), e.getValue());
            JarEntry me = entry("META-INF/MANIFEST.MF");
            out.putNextEntry(me);
            mf.write(out);
            out.closeEntry();
            Set<String> dirsWritten = new HashSet<>();
            dirsWritten.add("META-INF/");
            for (Map.Entry<String, Path> e : entries.entrySet()) {
                String name = e.getKey();
                for (int i = name.indexOf('/'); i >= 0; i = name.indexOf('/', i + 1)) {
                    String dir = name.substring(0, i + 1);
                    if (dirsWritten.add(dir)) {
                        JarEntry de = entry(dir);
                        out.putNextEntry(de);
                        out.closeEntry();
                    }
                }
                JarEntry je = entry(name);
                out.putNextEntry(je);
                Files.copy(e.getValue(), out);
                out.closeEntry();
            }
        } catch (IOException e) {
            throw JpmException.io("Could not write " + jar, e);
        }
        try {
            if (Files.isRegularFile(jar) && Files.mismatch(tmp, jar) == -1) {
                Files.delete(tmp);
                return;
            }
            Files.move(tmp, jar, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw JpmException.io("Could not write " + jar, e);
        }
    }

    /**
     * Merges jars and class directories into one flat jar, the way shadow jars are made: the first copy of
     * a file wins, except service files (META-INF/services/*), whose lines are joined. Their manifests,
     * signatures (which no longer match) and module descriptors (the merged jar is not those modules) are
     * left out. Entries are written in name order with fixed times, so the same inputs give the same jar.
     * Returns how many entries were written.
     */
    public static int merge(Path jar, List<Path> inputs, Map<String, String> attrs) {
        return merge(jar, inputs, attrs, new Relocator(Map.of()));
    }

    /**
     * Like {@link #merge(Path, List, Map)}, with every entry (the app's own included) relocated.
     */
    public static int merge(Path jar, List<Path> inputs, Map<String, String> attrs, Relocator relocator) {
        return merge(jar, inputs, attrs, relocator, null);
    }

    /**
     * Like {@link #merge(Path, List, Map, Relocator)}, dropping the classes {@code minifier} finds unused
     * (when it is not null) before the jar is written.
     */
    public static int merge(
            Path jar, List<Path> inputs, Map<String, String> attrs, Relocator relocator, Minifier minifier) {
        Map<String, byte[]> entries = new TreeMap<>();
        Map<String, Integer> origins = new HashMap<>();
        Map<String, String> originals = new HashMap<>();
        Map<String, LinkedHashSet<String>> services = new TreeMap<>();
        for (int index = 0; index < inputs.size(); index++) {
            Path in = inputs.get(index);
            boolean own = index == 0;
            int origin = index;
            forEachEntry(in, (original, raw) -> {
                if (original.endsWith("/") || original.equals("META-INF/MANIFEST.MF")) return;
                String name = relocator.isEmpty() ? original : relocator.entryName(original);
                byte[] bytes = relocator.entry(original, raw);
                String upper = name.toUpperCase(Locale.ROOT);
                if (upper.startsWith("META-INF/")
                        && !upper.substring(9).contains("/")
                        && (upper.endsWith(".SF")
                                || upper.endsWith(".RSA")
                                || upper.endsWith(".DSA")
                                || upper.endsWith(".EC")))
                    return;
                if (!own && (name.equals("module-info.class") || name.endsWith("/module-info.class"))) return;
                if (name.startsWith("META-INF/services/") && name.indexOf('/', 18) < 0) {
                    LinkedHashSet<String> lines = services.computeIfAbsent(name, k -> new LinkedHashSet<>());
                    for (String line : new String(bytes, StandardCharsets.UTF_8).split("\r?\n")) {
                        String t = line.strip();
                        if (!t.isEmpty() && !t.startsWith("#")) lines.add(t);
                    }
                    return;
                }
                if (entries.putIfAbsent(name, bytes) == null) {
                    origins.put(name, origin);
                    originals.put(name, original);
                }
            });
        }
        for (Map.Entry<String, LinkedHashSet<String>> e : services.entrySet()) {
            entries.put(e.getKey(), (String.join("\n", e.getValue()) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        if (minifier != null) minifier.apply(entries, origins, originals);
        Fs.mkdirs(jar.getParent());
        Path tmp = jar.resolveSibling(jar.getFileName() + ".tmp");
        try (OutputStream os = Files.newOutputStream(tmp); JarOutputStream out = new JarOutputStream(os)) {
            Manifest mf = new Manifest();
            mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
            mf.getMainAttributes().putValue("Created-By", "jpm");
            for (Map.Entry<String, String> e : attrs.entrySet())
                mf.getMainAttributes().putValue(e.getKey(), e.getValue());
            JarEntry me = entry("META-INF/MANIFEST.MF");
            out.putNextEntry(me);
            mf.write(out);
            out.closeEntry();
            Set<String> dirsWritten = new HashSet<>();
            dirsWritten.add("META-INF/");
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                String name = e.getKey();
                for (int i = name.indexOf('/'); i >= 0; i = name.indexOf('/', i + 1)) {
                    String dir = name.substring(0, i + 1);
                    if (dirsWritten.add(dir)) {
                        JarEntry de = entry(dir);
                        out.putNextEntry(de);
                        out.closeEntry();
                    }
                }
                JarEntry je = entry(name);
                out.putNextEntry(je);
                out.write(e.getValue());
                out.closeEntry();
            }
        } catch (IOException e) {
            throw JpmException.io("Could not write " + jar, e);
        }
        try {
            Files.move(tmp, jar, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw JpmException.io("Could not write " + jar, e);
        }
        return entries.size();
    }

    private static void forEachEntry(Path in, BiConsumer<String, byte[]> each) {
        try {
            if (Files.isDirectory(in)) {
                for (Path f : Fs.files(in, null)) each.accept(Fs.slash(in.relativize(f)), Files.readAllBytes(f));
                return;
            }
            try (ZipFile zf = new ZipFile(in.toFile())) {
                var en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    if (ze.isDirectory()) continue;
                    try (InputStream is = zf.getInputStream(ze)) {
                        each.accept(ze.getName(), is.readAllBytes());
                    }
                }
            }
        } catch (IOException e) {
            throw JpmException.archive("Could not read", in, e);
        }
    }

    /**
     * Copies a jar, dropping entries that match {@code drop} and adding files from {@code overlay}.
     */
    public static void rewrite(Path in, Path outJar, Predicate<String> drop, Path overlay) {
        Fs.mkdirs(outJar.getParent());
        Map<String, Path> add = new LinkedHashMap<>();
        for (Path f : Fs.files(overlay, null)) add.put(Fs.slash(overlay.relativize(f)), f);
        Path tmp = outJar.resolveSibling(outJar.getFileName() + ".tmp");
        try (ZipFile zf = new ZipFile(in.toFile());
                OutputStream os = Files.newOutputStream(tmp);
                JarOutputStream out = new JarOutputStream(os)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (add.containsKey(n) || drop.test(n)) continue;
                if (n.startsWith("META-INF/")
                        && (n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC")))
                    continue;
                ZipEntry ne = entry(n);
                out.putNextEntry(ne);
                if (!e.isDirectory())
                    try (InputStream is = zf.getInputStream(e)) {
                        is.transferTo(out);
                    }
                out.closeEntry();
            }
            for (Map.Entry<String, Path> e : add.entrySet()) {
                ZipEntry ne = entry(e.getKey());
                out.putNextEntry(ne);
                Files.copy(e.getValue(), out);
                out.closeEntry();
            }
        } catch (IOException e) {
            throw JpmException.archive("Could not rewrite", in, e);
        }
        try {
            Files.move(tmp, outJar, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw JpmException.io("Could not write " + outJar, e);
        }
    }

    /**
     * Unpacks a jar into a folder, skipping entries that would land outside it.
     */
    public static void extract(Path jar, Path dir) {
        dir = dir.toAbsolutePath().normalize();
        Fs.mkdirs(dir);
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                Path target = dir.resolve(e.getName()).normalize();
                if (!target.startsWith(dir)) continue;
                if (e.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    try (InputStream is = zf.getInputStream(e)) {
                        Files.copy(is, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } catch (IOException e) {
            throw JpmException.archive("Could not extract", jar, e);
        }
    }

    /**
     * Main-Class from a jar's manifest, or null.
     */
    public static String mainClass(Path jar) {
        try (JarFile jf = new JarFile(jar.toFile())) {
            Manifest mf = jf.getManifest();
            return mf == null ? null : mf.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS);
        } catch (IOException e) {
            return null;
        }
    }
}
