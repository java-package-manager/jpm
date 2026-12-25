package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.build.NativeExtensions;
import dev.jpm.toolchain.Foojay;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.util.Reasons;
import dev.jpm.util.Releases;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

public final class NativeExtensionCache implements NativeExtensions {
    static final String FAILED = ".failed";
    private static final String NO_GRAALVM = "no-graalvm-";
    static final String RELEASE = "release-";

    private final Path root;
    private final boolean enabled;
    private final boolean downloads;
    private final NativeImage image;

    public NativeExtensionCache(Path root, boolean enabled, boolean downloads, NativeImage image) {
        this.root = root;
        this.enabled = enabled;
        this.downloads = downloads;
        this.image = image;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public Optional<Path> build(
            String extension,
            String version,
            List<Path> classpath,
            String mainClass,
            JavaSpec java,
            List<String> options
    ) {
        if (!enabled) return Optional.empty();
        Path base = base(extension, version);
        Path noGraalvm = base.resolve(NO_GRAALVM + safe(javaLabel(java)) + "-" + platform() + FAILED);
        boolean failedBefore = Files.exists(noGraalvm);
        Jdk graalvm;
        try {
            graalvm = image.graalvm(java, !failedBefore);
        } catch (JpmException e) {
            if (failedBefore) return Optional.empty();
            return fail(noGraalvm, extension, mainClass, e.summary());
        }
        if (graalvm == null) {
            if (failedBefore) return Optional.empty();
            return fail(noGraalvm, extension, mainClass, "no GraalVM for Java " + javaLabel(java));
        }
        Path dir = base.resolve(safe(graalvm.distribution() + "-" + graalvm.version()) + "-" + platform());
        String name = name(mainClass, options);
        Path binary = Jdk.windowsExe(dir.resolve(name));
        if (Files.isRegularFile(binary)) return Optional.of(binary);
        Path failed = dir.resolve(name + FAILED);
        if (Files.exists(failed)) {
            Log.debug("Not building " + mainClass + " of " + extension + " natively again: " + Fs.read(failed).strip());
            return Optional.empty();
        }
        Path tmp = dir.resolve(".tmp-" + UUID.randomUUID());
        try {
            Fs.mkdirs(tmp);
            Log.step(
                    "Native",
                    extension + " " + mainClass + " with " + graalvm.id() + Log.dim(" (this takes a while)")
            );
            int code = image.run(graalvm, options, classpath, mainClass, tmp.resolve("image"));
            Path built = Jdk.windowsExe(tmp.resolve("image"));
            if (code != 0) return fail(failed, extension, mainClass, "native-image exited with " + code);
            if (!Files.isRegularFile(built)) return fail(failed, extension, mainClass, "native-image wrote no binary");
            Fs.replace(built, binary);
            Log.step("Built", extension + " " + mainClass + " natively");
            return Optional.of(binary);
        } catch (JpmException | IOException e) {
            return fail(
                    failed,
                    extension,
                    mainClass,
                    e instanceof IOException io ? Reasons.reason(io) : e.getMessage()
            );
        } finally {
            Fs.deleteTree(tmp);
        }
    }

    @Override
    public Optional<Path> download(String extension, String version, String mainClass, Release release) {
        if (!enabled || !downloads || release == null) return Optional.empty();
        Path base = base(extension, version);
        Optional<Path> cached = downloaded(base, mainClass);
        if (cached.isPresent()) return cached;
        if (Fs.offline()) {
            Log.debug("Not looking for " + release.asset() + " of " + extension + ": offline");
            return Optional.empty();
        }
        String sums;
        try {
            sums = Releases.readIfFound(release.url() + "/" + Releases.SUMS);
        } catch (JpmException e) {
            Log.warn("Could not read the release of " + extension + " (" + e.summary() + "); it is built from source");
            return Optional.empty();
        }
        if (sums == null) {
            Log.debug("No " + Releases.SUMS + " in " + release.url() + ": " + extension + " is built from source");
            return Optional.empty();
        }
        String expected = Releases.checksum(sums, release.asset());
        if (expected == null || !expected.matches("[0-9a-f]{64}")) {
            Log.debug(release.url() + "/" + Releases.SUMS + " lists no " + release.asset() + ": " + extension
                    + " is built from source");
            return Optional.empty();
        }
        Path binary;
        try {
            binary = fetch(base, extension, release, expected, Jdk.windowsExe(Path.of(safe(mainClass))));
        } catch (Releases.ChecksumMismatch e) {
            Log.debug(release.url() + "/" + release.asset() + " does not match " + Releases.SUMS);
            throw new JpmException("The binary of " + mainClass + " in the release of " + extension
                    + " does not match the"
                    + " release's " + Releases.SUMS + " (expected " + e.expected() + ", got " + e.actual()
                    + "); it was deleted")
                    .withHint("tell the extension's author; " + DOWNLOADS + "=0 builds it from source instead");
        } catch (JpmException | IOException e) {
            Log.warn("Could not download the binary of " + mainClass + " of " + extension
                    + " (" + (e instanceof IOException io ? Reasons.reason(io) : e.getMessage())
                    + "); it is built from source");
            return Optional.empty();
        }
        Log.step(
                "Downloaded",
                extension + " " + mainClass
                        + " natively" + Log.dim(" (from its release, checked against " + Releases.SUMS + ")")
        );
        return Optional.of(binary);
    }

    @Override
    public Path program(String extension, String version, Release release) {
        if (release == null)
            throw new JpmException(extension
                    + " runs a program from its GitHub release, but is not locked to a tag of a"
                    + " GitHub repository")
                    .withHint("use a released version of it, not a branch or a commit");
        String what = release.asset() + " of " + extension;
        if (!downloads)
            throw new JpmException("Cannot run " + what + ": " + DOWNLOADS + "=0 turns off programs from releases")
                    .withHint("unset " + DOWNLOADS + "; the extension has no other way to run");
        Path base = base(extension, version);
        Path name = Path.of(safe(release.asset()));
        Optional<Path> cached = binaries(base, true, name);
        if (cached.isPresent()) return cached.get();
        if (Fs.offline())
            throw new JpmException(what + " is not downloaded yet, and jpm is offline")
                    .withHint("run `jpm install` once with a connection");
        String sums;
        try {
            sums = Releases.readIfFound(release.url() + "/" + Releases.SUMS);
        } catch (JpmException e) {
            throw e.withMessage("Could not read the release of " + extension + ": " + e.getMessage());
        }
        if (sums == null)
            throw new JpmException("The release of " + extension + " has no " + Releases.SUMS
                    + ", so jpm cannot check " + release.asset())
                    .withHint("tell the extension's author; jpm looked in " + release.url());
        String expected = Releases.checksum(sums, release.asset());
        if (expected == null || !expected.matches("[0-9a-f]{64}"))
            throw new JpmException("The release of " + extension + " has no " + release.asset() + ", so it does not run"
                    + " on this platform")
                    .withHint(
                            "tell the extension's author; " + release.url() + "/" + Releases.SUMS + " does not list it"
                    );
        Path program;
        try {
            program = fetch(base, extension, release, expected, name);
        } catch (Releases.ChecksumMismatch e) {
            throw new JpmException(
                    what + " does not match the release's " + Releases.SUMS + " (expected " + e.expected()
                            + ", got " + e.actual() + "); it was deleted",
                    e
            )
                    .withHint("tell the extension's author");
        } catch (JpmException e) {
            throw e.withMessage("Could not download " + what + ": " + e.getMessage());
        } catch (IOException e) {
            throw JpmException.io("Could not download " + what, e);
        }
        Log.step(
                "Downloaded",
                extension + " " + release.asset()
                        + Log.dim(" (from its release, checked against " + Releases.SUMS + ")")
        );
        return program;
    }

    private static Path fetch(Path base, String extension, Release release, String expected, Path name)
            throws IOException {
        Path dir = base.resolve(RELEASE + expected.substring(0, 16) + "-" + platform());
        Path binary = dir.resolve(name);
        Path tmp = dir.resolve(".tmp-" + UUID.randomUUID());
        try {
            Releases.downloadVerified(release.url(), release.asset(), expected, tmp, extension + " " + release.asset());
            if (!tmp.toFile().setExecutable(true)) Log.debug("Could not make " + tmp + " executable");
            Fs.replace(tmp, binary);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException e) {
                Log.debug("Could not delete " + tmp + ": " + e.getMessage());
            }
        }
        Log.debug("Downloaded " + release.url() + "/" + release.asset() + " to " + binary);
        return binary;
    }

    @Override
    public Optional<Path> find(String extension, String version, String mainClass, List<String> options) {
        if (!enabled) return Optional.empty();
        Path base = base(extension, version);
        if (!Files.isDirectory(base)) return Optional.empty();
        Optional<Path> downloaded = downloads ? downloaded(base, mainClass) : Optional.empty();
        if (downloaded.isPresent()) return downloaded;
        return binaries(base, false, Jdk.windowsExe(Path.of(name(mainClass, options))));
    }

    private Optional<Path> downloaded(Path base, String mainClass) {
        return binaries(base, true, Jdk.windowsExe(Path.of(safe(mainClass))));
    }

    private static Optional<Path> binaries(Path base, boolean released, Path name) {
        if (!Files.isDirectory(base)) return Optional.empty();
        String suffix = "-" + platform();
        try (Stream<Path> dirs = Files.list(base)) {
            return dirs.filter(d -> {
                String n = d.getFileName().toString();
                return Files.isDirectory(d) && n.endsWith(suffix) && n.startsWith(RELEASE) == released;
            })
                    .map(d -> d.resolve(name))
                    .filter(Files::isRegularFile)
                    .max(Comparator.comparing(NativeExtensionCache::modified));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    static String name(String mainClass, List<String> options) {
        if (options.isEmpty()) return safe(mainClass);
        Hash h = new Hash();
        for (String o : options) h.add(o);
        return safe(mainClass) + "-" + h.hex().substring(0, 12);
    }

    private Path base(String extension, String version) {
        return root.resolve(safe(extension)).resolve(safe(version));
    }

    private static Optional<Path> fail(Path marker, String extension, String mainClass, String reason) {
        Log.warn(
                "Could not build " + mainClass + " of " + extension + " natively (" + reason + "); it runs on the JVM"
        );
        try {
            Fs.write(marker, reason + "\n");
        } catch (JpmException e) {
            Log.debug("Could not remember the failed native build: " + e.getMessage());
        }
        return Optional.empty();
    }

    private static long modified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    static String platform() {
        return Foojay.os() + "-" + Foojay.arch();
    }

    private static String javaLabel(JavaSpec java) {
        String version = java.version() == null ? "any" : java.version();
        return java.distribution() == null ? version : java.distribution() + "-" + version;
    }

    static String safe(String s) {
        String t = s.replaceAll("[^A-Za-z0-9._-]", "_");
        if (t.startsWith(".")) t = "_" + t.substring(1);
        return t.equals(s) ? t : t + "-" + Hash.sha256(s).substring(0, 8);
    }
}
