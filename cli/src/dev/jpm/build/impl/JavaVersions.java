package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.util.Checksums;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class JavaVersions {
    private static final Map<Path, Map<String, Integer>> KNOWN = new ConcurrentHashMap<>();

    private JavaVersions() {
    }

    public static void find(Collection<Path> jars) {
        Path file = file();
        Map<String, Integer> known = known(file);
        int before = known.size();
        jars.parallelStream().forEach(JavaVersions::of);
        Checksums.open().save();
        if (known.size() == before) return;
        Map<String, Integer> all = new TreeMap<>(read(file));
        all.putAll(known);
        StringBuilder text = new StringBuilder();
        all.forEach((sha, version) -> text.append(sha).append(' ').append(version).append('\n'));
        try {
            Fs.write(file, text.toString());
        } catch (JpmException e) {
            Log.debug("the Java versions of jars are not kept: " + e.getMessage());
        }
    }

    public static int of(Path jar) {
        Map<String, Integer> known = known(file());
        String sha = Checksums.open().of(jar);
        Integer version = known.get(sha);
        if (version != null) return version;
        try {
            version = scan(jar);
        } catch (IOException e) {
            Log.debug("cannot tell the Java version of " + jar + ": " + e.getMessage());
            return 0;
        }
        known.put(sha, version);
        return version;
    }

    public static int scan(Path jar) throws IOException {
        int highest = 0;
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            var en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (!n.endsWith(".class") || n.startsWith("META-INF/") || n.endsWith("module-info.class")) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    byte[] h = in.readNBytes(8);
                    if (h.length == 8 && (h[0] & 0xff) == 0xCA && (h[1] & 0xff) == 0xFE)
                        highest = Math.max(highest, ((h[6] & 0xff) << 8 | (h[7] & 0xff)) - 44);
                }
            }
        }
        return highest;
    }

    private static Path file() {
        return Fs.home().resolve("cache").resolve("java-versions.txt");
    }

    private static Map<String, Integer> known(Path file) {
        return KNOWN.computeIfAbsent(file, f -> new ConcurrentHashMap<>(read(f)));
    }

    private static Map<String, Integer> read(Path file) {
        Map<String, Integer> out = new TreeMap<>();
        if (!Files.isRegularFile(file)) return out;
        try {
            for (String line : Fs.read(file).split("\n"))
                if (line.matches("[0-9a-f]{64} \\d{1,5}"))
                    out.put(line.substring(0, 64), Integer.parseInt(line.substring(65)));
        } catch (JpmException e) {
            Log.debug(e.getMessage());
        }
        return out;
    }
}
