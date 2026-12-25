package dev.jpm.toolchain;

import dev.jpm.api.log.Log;
import dev.jpm.build.Jars;
import dev.jpm.util.Fs;
import dev.jpm.util.Http;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * The native debug symbols of a JDK jpm installed ({@code jvm install --debug-symbols}): the vendor's separate archive
 * of {@code .debuginfo} files (or {@code .dSYM} bundles, {@code .pdb} files), unpacked next to the libraries they
 * describe, where gdb, lldb, perf and async-profiler look for them. Vendors publish them beside the JDK download, so
 * their address follows from the JDK's.
 */
public final class DebugSymbols {
    private DebugSymbols() {
    }

    /**
     * The line in a JDK's {@link Jdk#METADATA} file that records its debug symbols.
     */
    static final String MARKER = "debug-symbols ";

    /**
     * Where a vendor publishes the debug symbols of one JDK download.
     *
     * @param checksumUrl a file whose first word is the archive's checksum, or null when the vendor publishes none
     * @param algorithm   the checksum's {@link MessageDigest} algorithm
     */
    record Source(String url, String checksumUrl, String algorithm) {
    }

    /**
     * The debug symbols beside a JDK download, or null when the vendor does not publish them.
     */
    static Source source(String distribution, String jdkUrl) {
        int slash = jdkUrl.lastIndexOf('/');
        String dir = jdkUrl.substring(0, slash + 1);
        String file = jdkUrl.substring(slash + 1);
        return switch (distribution) {
            case "temurin", "semeru" -> {
                if (!file.contains("-jdk_")) yield null;
                String url = dir + file.replaceFirst("-jdk_", "-debugimage_");
                yield new Source(url, url + ".sha256.txt", "SHA-256");
            }
            case "sap_machine" -> {
                if (!file.matches(".*_bin\\.(tar\\.gz|zip)")) yield null;
                String base = dir + file.replaceFirst("_bin\\.(tar\\.gz|zip)$", "_bin-symbols");
                yield new Source(base + ".tar.gz", base + ".sha256.txt", "SHA-256");
            }
            case "microsoft" -> {
                if (!file.startsWith("microsoft-jdk-")) yield null;
                String url = dir + "microsoft-jdk-debugsymbols-" + file.substring("microsoft-jdk-".length());
                yield new Source(url, url + ".sha256sum.txt", "SHA-256");
            }
            case "corretto" -> file.startsWith("amazon-corretto-")
                    ? new Source(
                            dir + "amazon-corretto-debugsymbols-" + file.substring("amazon-corretto-".length()),
                            null,
                            null
                    )
                    : null;
            case "jetbrains" -> {
                if (!file.matches(".*\\.(tar\\.gz|zip)")) yield null;
                String url = dir + file.replaceFirst("\\.(tar\\.gz|zip)$", "_diz.$1");
                yield new Source(url, url + ".checksum", "SHA-512");
            }
            default -> null;
        };
    }

    /**
     * Adds the debug symbols to a JDK jpm installed. Where there are none to add (another tool installed the JDK, the
     * vendor does not publish them, or not for this build), says so in one line and leaves the JDK as it is.
     */
    public static void add(Jdk jdk) {
        String name = jdk.name();
        if (!jdk.managed()) {
            Log.info(name + " was not installed by jpm, so jpm does not add debug symbols to it (" + jdk.home() + ")");
            return;
        }
        if (jdk.debugSymbols()) {
            Log.step("Installed", "debug symbols of " + name + " are already there");
            return;
        }
        Path meta = Jdk.metadataFile(jdk.home());
        List<String> lines = meta == null ? List.of() : Fs.read(meta).lines().toList();
        String vendor = JavaSpec.displayName(jdk.distribution());
        Source src = lines.size() >= 3 ? source(jdk.distribution(), lines.get(2).strip()) : null;
        if (src == null) {
            Log.info(vendor + " publishes no debug symbols for jpm to add; " + name + " is installed without them");
            return;
        }
        if (!Http.exists(src.url())) {
            Log.info(vendor + " publishes no debug symbols for " + name + Log.dim(" (" + src.url() + ")")
                    + "; it is installed without them");
            return;
        }
        String expected = src.checksumUrl() == null
                ? null
                : Http.getString(src.checksumUrl()).strip().split("\\s+")[0].toLowerCase(Locale.ROOT);
        Path archive = Fs.home().resolve("downloads").resolve(src.url().substring(src.url().lastIndexOf('/') + 1));
        String label = "debug symbols of " + name;
        Log.step("Downloading", label + Log.dim(" (" + src.url() + ")"));
        String sha256 = Http.download(src.url(), archive, label);
        try {
            if (expected != null) {
                String got = src.algorithm().equals("SHA-256") ? sha256 : digest(archive, src.algorithm());
                if (!expected.equals(got)) {
                    throw new JpmException("Checksum mismatch for " + archive.getFileName()
                            + ":\n  expected " + expected + "\n  got      " + got)
                            .withHint("the download was deleted; try again");
                }
            } else {
                Log.warn("no checksum published for " + archive.getFileName() + "; not verified");
            }
            Path tmp = Jdk.managedRoot().resolve(".tmp-debug-" + jdk.folder().getFileName());
            Fs.deleteTree(tmp);
            Fs.mkdirs(tmp);
            try {
                try (Log.Progress ignored = Log.working("Unpacking", label)) {
                    Toolchain.extract(archive, tmp);
                }
                int files = merge(imageRoot(tmp), jdk.home());
                Fs.write(meta, String.join("\n", lines) + "\n" + MARKER + src.url() + "\n");
                Log.step("Installed", label + Log.dim(" (" + files + " files in " + jdk.home() + ")"));
            } finally {
                Fs.deleteTree(tmp);
            }
        } finally {
            try {
                Files.deleteIfExists(archive);
            } catch (IOException ignored) {
            }
        }
        Jdk.reset();
    }

    /**
     * The folder in an unpacked archive that mirrors the JDK's home: the first one, going down through folders that
     * only hold one folder, with a {@code bin}, {@code lib} or {@code jre} (or a macOS {@code Contents/Home}).
     */
    static Path imageRoot(Path dir) {
        Path d = dir;
        for (int depth = 0; depth < 6; depth++) {
            if (Files.isDirectory(d.resolve("Contents").resolve("Home"))) return d.resolve("Contents").resolve("Home");
            for (String s : List.of("bin", "lib", "jre"))
                if (Files.isDirectory(d.resolve(s))) return d;
            List<Path> subs;
            try (Stream<Path> s = Files.list(d)) {
                subs = s.filter(p -> !p.getFileName().toString().startsWith(".")).toList();
            } catch (IOException e) {
                throw JpmException.io("Could not read " + d, e);
            }
            if (subs.size() != 1 || !Files.isDirectory(subs.getFirst())) break;
            d = subs.getFirst();
        }
        throw new JpmException("The debug symbols archive has no bin or lib folder to put into the JDK");
    }

    /**
     * Moves every file under {@code from} to the same place under {@code home}, unpacking zipped symbols ({@code .diz},
     * which debuggers do not read) where they land.
     *
     * @return how many files the JDK got
     */
    static int merge(Path from, Path home) {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(from)) {
            s.filter(Files::isRegularFile).forEach(files::add);
        } catch (IOException e) {
            throw JpmException.io("Could not read " + from, e);
        }
        int count = 0;
        for (Path f : files) {
            Path target = home.resolve(from.relativize(f).toString());
            Fs.mkdirs(target.getParent());
            if (f.getFileName().toString().endsWith(".diz")) {
                Path unpacked = f.resolveSibling(f.getFileName() + ".d");
                Jars.extract(f, unpacked);
                count += merge(unpacked, target.getParent());
                continue;
            }
            try {
                Files.move(f, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw JpmException.io("Could not put " + target.getFileName() + " into " + home, e);
            }
            count++;
        }
        return count;
    }

    private static String digest(Path file, String algorithm) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance(algorithm);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException e) {
            throw JpmException.io("Could not read " + file, e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
