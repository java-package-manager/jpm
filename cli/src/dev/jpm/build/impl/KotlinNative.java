package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.maven.MavenRepo;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

final class KotlinNative {
    private static final List<String> NETWORK = List.of(
            "http.proxyHost",
            "http.proxyPort",
            "https.proxyHost",
            "https.proxyPort",
            "http.nonProxyHosts",
            "javax.net.ssl.trustStore",
            "javax.net.ssl.trustStoreType"
    );

    private KotlinNative() {
    }

    private static boolean windows() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    }

    static boolean mac() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac");
    }

    static String host() {
        String arch = switch (System.getProperty("os.arch")) {
            case "amd64", "x86_64" -> "X64";
            case "aarch64", "arm64" -> "Arm64";
            default -> null;
        };
        if (arch == null) return null;
        if (mac()) return "macos" + arch;
        if (windows()) return "mingw" + arch;
        return System.getProperty("os.name").equals("Linux") ? "linux" + arch : null;
    }

    static boolean apple(String target) {
        return target.matches("(macos|ios|tvos|watchos).*");
    }

    static Path compiler(Path home) {
        Path lib = home.resolve("konan").resolve("lib");
        Path embeddable = lib.resolve("kotlin-native-compiler-embeddable.jar");
        return Files.exists(embeddable) ? embeddable : lib.resolve("kotlin-native.jar");
    }

    static List<Path> classpath(Path home) {
        Path trove = home.resolve("konan").resolve("lib").resolve("trove4j.jar");
        return Files.exists(trove) ? List.of(compiler(home), trove) : List.of(compiler(home));
    }

    static synchronized Path install(MavenRepo repo, String version) {
        String host = host(), classifier = switch (String.valueOf(host)) {
            case "linuxX64" -> "linux-x86_64";
            case "macosX64" -> "macos-x86_64";
            case "macosArm64" -> "macos-aarch64";
            case "mingwX64" -> "windows-x86_64";
            default -> throw new JpmException("Kotlin/Native has no compiler for " + System.getProperty("os.name")
                    + " on " + System.getProperty("os.arch"))
                    .withHint("it runs on Linux and Windows on x64, and on macOS");
        };
        Path root = Fs.home().resolve("kotlin-native"), home = root.resolve(version + "-" + classifier);
        if (Files.exists(compiler(home))) return home;
        String label = "Kotlin/Native " + version;
        Log.step("Downloading", label);
        Path archive = repo.fetch(
                "org.jetbrains.kotlin",
                "kotlin-native-prebuilt",
                version,
                classifier,
                windows() ? "zip" : "tar.gz"
        );
        if (archive == null)
            throw new JpmException("Could not find " + label + " for " + classifier + " in the project's repositories")
                    .withHint("Kotlin publishes it as org.jetbrains.kotlin:kotlin-native-prebuilt");
        Path tmp = root.resolve(".tmp-" + version + "-" + ProcessHandle.current().pid());
        Fs.deleteTree(tmp);
        Fs.mkdirs(tmp);
        try (Log.Progress ignored = Log.working("Unpacking", label)) {
            Toolchain.extract(archive, tmp);
            Path top;
            try (Stream<Path> entries = Files.list(tmp)) {
                top = entries.filter(Files::isDirectory)
                        .findFirst()
                        .orElseThrow(() -> new JpmException(archive + " is not a Kotlin/Native distribution"));
            }
            if (!Files.exists(compiler(home))) {
                Fs.deleteTree(home);
                Files.move(top, home);
            }
            Files.deleteIfExists(archive);
        } catch (IOException e) {
            throw JpmException.io("Could not install " + label + " into " + home, e);
        } finally {
            Fs.deleteTree(tmp);
        }
        Log.step("Installed", label + Log.dim(" (" + home + ")"));
        return home;
    }

    static Map<String, String> environment() {
        String set = System.getenv("KONAN_DATA_DIR");
        return set != null && !set.isBlank()
                ? Map.of()
                : Map.of("KONAN_DATA_DIR", Fs.home().resolve("konan").toString());
    }

    static List<String> proxy(Map<String, String> env) {
        String set = env.getOrDefault("HTTPS_PROXY", env.getOrDefault("https_proxy", "")).strip();
        if (set.isEmpty()) return List.of();
        try {
            URI proxy = URI.create(set.contains("://") ? set : "http://" + set);
            if (proxy.getHost() == null) return List.of();
            int port = proxy.getPort() < 0 ? 80 : proxy.getPort();
            return List.of("-Dhttps.proxyHost=" + proxy.getHost(), "-Dhttps.proxyPort=" + port);
        } catch (IllegalArgumentException e) {
            Log.debug("cannot read HTTPS_PROXY: " + e.getMessage());
            return List.of();
        }
    }

    static List<String> properties() {
        List<String> out = new ArrayList<>();
        if (System.getProperty("https.proxyHost") == null) out.addAll(proxy(System.getenv()));
        for (String name : NETWORK) {
            String value = System.getProperty(name);
            if (value != null) out.add("-D" + name + "=" + value);
        }
        return out;
    }
}
