package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.build.NativeExtensions;
import dev.jpm.testing.Logs;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An extension that declares {@code "native": true} has every {@code java:<class>} it runs built natively when it is
 * installed, and a call runs the built binary instead of the JVM (ADR 0024). native-image is never run: the fake
 * writes a shell script.
 */
class NativeExtensionRunsTest {
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final List<Path> CLASSPATH = List.of(Path.of("fmt.jar"), Path.of("dep.jar"));

    private static final class FakeImage implements NativeExtensions.NativeImage {
        final List<String> built = new ArrayList<>();
        final List<JavaSpec> javas = new ArrayList<>();

        @Override
        public Jdk graalvm(JavaSpec java, boolean install) {
            javas.add(java);
            return new Jdk(Path.of("/graalvm-21"), 21, "21.0.5", true, "graalvm_community", true);
        }

        @Override
        public int run(Jdk graalvm, List<Path> classpath, String mainClass, Path out) {
            built.add(mainClass + " " + classpath);
            Fs.write(Jdk.windowsExe(out), "#!/bin/sh\necho \"native " + mainClass + " $*\"\n");
            assertTrue(Jdk.windowsExe(out).toFile().setExecutable(true));
            return 0;
        }
    }

    private static final String EXTENSION = """
            "commands": {
              "fmt": { "run": ["java:fmt.Main"] },
              "fmt check": { "run": ["java:fmt.Main", "--check"] },
              "fmt doctor": { "run": ["bin/doctor"] }
            },
            "checks": { "style": {}, "own": { "run": ["java:fmt.Check"] } },
            "after": { "test": ["java:fmt.After"], "build": ["bin/after"] },
            "resolve": ["java:fmt.Resolve"]
            """;

    private static InstalledExtension ext(Path dir, boolean nativeImage) {
        Manifest m = Manifest.parse(dir.resolve("fmt/project.jsonc"), "{ \"name\": \"fmt\", \"version\": \"1.0.0\", \"java\": \"21\","
                + " \"extension\": { \"id\": \"me/fmt\", " + (nativeImage ? "\"native\": true, " : "") + EXTENSION + " } }");
        DepKey key = DepKey.parse("github:me/fmt");
        Graph.Pkg pkg = new Graph.Pkg(key.toString(), Graph.Kind.GIT);
        pkg.commit = COMMIT;
        GitModule module = new GitModule(key, COMMIT, m, m, "", Map.of());
        return new InstalledExtension(m.extension, "project", key, "1.0.0", pkg, null, null, module, 0);
    }

    private static Supplier<List<Path>> counting(AtomicInteger calls) {
        return () -> {
            calls.incrementAndGet();
            return CLASSPATH;
        };
    }

    @Test
    void installBuildsEveryJavaClassItRunsOnce(@TempDir Path dir) {
        FakeImage image = new FakeImage();
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, image);
        InstalledExtension e = ext(dir, true);
        AtomicInteger classpaths = new AtomicInteger();
        Logs.quietly(() -> e.buildNative(natives, counting(classpaths)));
        assertEquals(List.of("fmt.Main " + CLASSPATH, "fmt.Check " + CLASSPATH, "fmt.After " + CLASSPATH, "fmt.Resolve " + CLASSPATH),
                image.built, "every distinct java: class of its commands, checks, after and resolve, with its classpath");
        assertEquals(JavaSpec.parse("21"), image.javas.get(0), "with the extension's own Java version");
        Logs.quietly(() -> e.buildNative(natives, counting(classpaths)));
        assertEquals(4, image.built.size(), "a binary already built is kept");
        assertTrue(natives.find("me/fmt", COMMIT, "fmt.Resolve").isPresent(), "kept by the extension's id and locked commit");
    }

    @Test
    void onlyAnExtensionThatDeclaresNativeIsBuilt(@TempDir Path dir) {
        FakeImage image = new FakeImage();
        AtomicInteger classpaths = new AtomicInteger();
        ext(dir, false).buildNative(NativeExtensions.of(dir.resolve("native"), true, image), counting(classpaths));
        assertEquals(List.of(), image.built);
        assertEquals(0, classpaths.get(), "nor is its classpath built for it");
    }

    @Test
    void nothingIsBuiltWhenNativeBuildsAreOff(@TempDir Path dir) {
        FakeImage image = new FakeImage();
        AtomicInteger classpaths = new AtomicInteger();
        ext(dir, true).buildNative(NativeExtensions.of(dir.resolve("native"), false, image), counting(classpaths));
        assertEquals(List.of(), image.built);
        assertEquals(0, classpaths.get());
        assertFalse(NativeExtensions.enabled("0"), "JPM_NATIVE_EXTENSIONS=0 turns them off");
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the fake binary is a shell script")
    void aCallRunsTheBuiltBinaryWithTheSameArguments(@TempDir Path dir) {
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        InstalledExtension e = ext(dir, true);
        AtomicInteger classpaths = new AtomicInteger();
        Logs.quietly(() -> e.buildNative(natives, counting(classpaths)));
        assertEquals(1, classpaths.get());
        List<String> line = e.command(List.of("java:fmt.Main", "--check"), List.of("A.java"), natives, counting(classpaths));
        Path binary = natives.find("me/fmt", COMMIT, "fmt.Main").orElseThrow();
        assertEquals(List.of(binary.toString(), "--check", "A.java"), line);
        assertEquals(1, classpaths.get(), "a native call needs no classpath");
        Exec.Result r = Exec.capture(dir, line);
        assertEquals(0, r.exit(), r.err());
        assertEquals("native fmt.Main --check A.java", r.out().strip());
    }

    @Test
    void withoutABinaryACallRunsTheJvm(@TempDir Path dir) {
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        AtomicInteger classpaths = new AtomicInteger();
        List<String> jvm = ext(dir, true).command(List.of("java:fmt.Main"), List.of("A.java"), natives, counting(classpaths));
        assertEquals(List.of("-cp", "fmt.jar" + java.io.File.pathSeparator + "dep.jar", "fmt.Main", "A.java"), jvm.subList(1, jvm.size()));
        InstalledExtension built = ext(dir, true);
        Logs.quietly(() -> built.buildNative(natives, counting(classpaths)));
        NativeExtensions off = NativeExtensions.of(dir.resolve("native"), false, new FakeImage());
        List<String> again = built.command(List.of("java:fmt.Main"), List.of(), off, counting(classpaths));
        assertEquals("fmt.Main", again.get(again.size() - 1), "JPM_NATIVE_EXTENSIONS=0 runs the JVM even with a binary built");
        List<String> plain = ext(dir, false).command(List.of("java:fmt.Main"), List.of(), natives, counting(classpaths));
        assertEquals("fmt.Main", plain.get(plain.size() - 1), "an extension that does not declare native runs the JVM");
    }
}
