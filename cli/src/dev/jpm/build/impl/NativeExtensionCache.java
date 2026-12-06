package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.build.NativeExtensions;
import dev.jpm.toolchain.Foojay;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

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

    private final Path root;
    private final boolean enabled;
    private final NativeImage image;

    public NativeExtensionCache(Path root, boolean enabled, NativeImage image) {
        this.root = root;
        this.enabled = enabled;
        this.image = image;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public Optional<Path> build(String extension, String version, List<Path> classpath, String mainClass, JavaSpec java,
                                List<String> options) {
        if (!enabled) return Optional.empty();
        Path base = base(extension, version);
        Path noGraalvm = base.resolve(NO_GRAALVM + safe(javaLabel(java)) + "-" + platform() + FAILED);
        boolean failedBefore = Files.exists(noGraalvm);
        Jdk graalvm;
        try {
            graalvm = image.graalvm(java, !failedBefore);
        } catch (JpmException e) {
            if (failedBefore) return Optional.empty();
            return fail(noGraalvm, extension, mainClass, e.getMessage());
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
            Log.step("Native", extension + " " + mainClass + " with " + graalvm.id() + Log.dim(" (this takes a while)"));
            int code = image.run(graalvm, options, classpath, mainClass, tmp.resolve("image"));
            Path built = Jdk.windowsExe(tmp.resolve("image"));
            if (code != 0) return fail(failed, extension, mainClass, "native-image exited with " + code);
            if (!Files.isRegularFile(built)) return fail(failed, extension, mainClass, "native-image wrote no binary");
            Fs.replace(built, binary);
            Log.step("Built", extension + " " + mainClass + " natively");
            return Optional.of(binary);
        } catch (JpmException | IOException e) {
            return fail(failed, extension, mainClass, e.getMessage());
        } finally {
            Fs.deleteTree(tmp);
        }
    }

    @Override
    public Optional<Path> find(String extension, String version, String mainClass, List<String> options) {
        if (!enabled) return Optional.empty();
        Path base = base(extension, version);
        if (!Files.isDirectory(base)) return Optional.empty();
        String suffix = "-" + platform();
        try (Stream<Path> dirs = Files.list(base)) {
            return dirs.filter(d -> Files.isDirectory(d) && d.getFileName().toString().endsWith(suffix))
                    .map(d -> Jdk.windowsExe(d.resolve(name(mainClass, options))))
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
        Log.warn("Could not build " + mainClass + " of " + extension + " natively (" + reason + "); it runs on the JVM");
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
