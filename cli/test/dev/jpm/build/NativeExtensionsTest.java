package dev.jpm.build;

import dev.jpm.testing.Logs;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Native builds of extensions are cached by extension, version, GraalVM, platform and main class, written in one
 * step, and fall back to the JVM with one warning that is not repeated. native-image is never run.
 */
class NativeExtensionsTest {
    private static final JavaSpec JAVA = JavaSpec.parse("21");
    private static final String MAIN = "dev.example.format.Main";

    private static final class FakeImage implements NativeExtensions.NativeImage {
        Jdk graalvm = jdk("21.0.5");
        boolean noGraalvm;
        int exit;
        final List<String> built = new ArrayList<>();
        final List<Boolean> installs = new ArrayList<>();
        final List<Path> seen = new ArrayList<>();

        @Override
        public Jdk graalvm(JavaSpec java, boolean install) {
            installs.add(install);
            if (noGraalvm) {
                if (install) throw new JpmException("graalvm_community-21 is not installed and jpm is offline");
                return null;
            }
            return graalvm;
        }

        @Override
        public int run(Jdk graalvm, List<String> options, List<Path> classpath, String mainClass, Path out) {
            built.add(mainClass + " " + graalvm.version() + " " + classpath + (options.isEmpty() ? "" : " " + options));
            seen.add(out);
            if (exit != 0) return exit;
            Fs.write(Jdk.windowsExe(out), "binary of " + mainClass + " with " + graalvm.version());
            return 0;
        }
    }

    private static Jdk jdk(String version) {
        return new Jdk(Path.of("/graalvm-" + version), 21, version, true, "graalvm_community", true);
    }

    private static Optional<Path> build(NativeExtensions n, String version, String main) {
        return build(n, "someone/format", version, List.of(Path.of("format.jar")), main);
    }

    private static Optional<Path> build(
            NativeExtensions n,
            String extension,
            String version,
            List<Path> cp,
            String main
    ) {
        return build(n, extension, version, cp, main, List.of());
    }

    private static Optional<Path> build(
            NativeExtensions n,
            String extension,
            String version,
            List<Path> cp,
            String main,
            List<String> options
    ) {
        AtomicReference<Optional<Path>> out = new AtomicReference<>();
        Logs.quietly(() -> out.set(n.build(extension, version, cp, main, JAVA, options)));
        return out.get();
    }

    @Test
    void buildsOnceAndReusesTheBinary(@TempDir Path root) throws Exception {
        FakeImage image = new FakeImage();
        NativeExtensions n = NativeExtensions.of(root, true, image);
        Path binary = build(n, "1.0.0", MAIN).orElseThrow();
        assertTrue(binary.startsWith(root));
        assertEquals("binary of " + MAIN + " with 21.0.5", Files.readString(binary));
        assertEquals(binary, build(n, "1.0.0", MAIN).orElseThrow());
        assertEquals(List.of(MAIN + " 21.0.5 [format.jar]"), image.built);
        assertEquals(Optional.of(binary), n.find("someone/format", "1.0.0", MAIN, List.of()));
    }

    @Test
    void buildsAgainWhenAPartOfTheKeyChanges(@TempDir Path root) {
        FakeImage image = new FakeImage();
        NativeExtensions n = NativeExtensions.of(root, true, image);
        Path first = build(n, "1.0.0", MAIN).orElseThrow();
        Path otherVersion = build(n, "1.1.0", MAIN).orElseThrow();
        Path otherMain = build(n, "1.1.0", "dev.example.format.Check").orElseThrow();
        image.graalvm = jdk("21.0.6");
        Path otherGraalvm = build(n, "1.1.0", MAIN).orElseThrow();
        assertEquals(4, image.built.size());
        assertEquals(4, Stream.of(first, otherVersion, otherMain, otherGraalvm).distinct().count());
        assertTrue(Files.exists(first));
        assertEquals(Optional.empty(), n.find("someone/format", "2.0.0", MAIN, List.of()));
    }

    @Test
    void nativeArgsArePassedAndKeyTheBinary(@TempDir Path root) {
        FakeImage image = new FakeImage();
        NativeExtensions n = NativeExtensions.of(root, true, image);
        List<Path> cp = List.of(Path.of("format.jar"));
        List<String> args = List.of("--add-modules=jdk.compiler", "-H:+AllowJRTFileSystem");
        Path plain = build(n, "someone/format", "1.0.0", cp, MAIN).orElseThrow();
        Path withArgs = build(n, "someone/format", "1.0.0", cp, MAIN, args).orElseThrow();
        Path otherArgs =
                build(n, "someone/format", "1.0.0", cp, MAIN, List.of("--add-modules=jdk.compiler")).orElseThrow();
        assertEquals(
                List.of(
                        MAIN + " 21.0.5 [format.jar]",
                        MAIN + " 21.0.5 [format.jar] " + args,
                        MAIN + " 21.0.5 [format.jar] [--add-modules=jdk.compiler]"
                ),
                image.built,
                "native-image gets them, and other ones build again"
        );
        assertEquals(3, Stream.of(plain, withArgs, otherArgs).distinct().count());
        assertEquals(withArgs, build(n, "someone/format", "1.0.0", cp, MAIN, args).orElseThrow());
        assertEquals(3, image.built.size(), "the same ones reuse the binary");
        assertEquals(Optional.of(withArgs), n.find("someone/format", "1.0.0", MAIN, args));
        assertEquals(Optional.of(plain), n.find("someone/format", "1.0.0", MAIN, List.of()));
        assertEquals(
                Optional.empty(),
                n.find("someone/format", "1.0.0", MAIN, List.of("-O1")),
                "a binary built with other ones is not run"
        );
    }

    @Test
    void writesTheBinaryInOneStep(@TempDir Path root) throws Exception {
        FakeImage image = new FakeImage();
        Path binary = build(NativeExtensions.of(root, true, image), "1.0.0", MAIN).orElseThrow();
        Path out = image.seen.getFirst();
        assertNotEquals(binary.getParent(), out.getParent());
        assertEquals(binary.getParent(), out.getParent().getParent());
        assertFalse(Files.exists(out.getParent()));
        try (Stream<Path> files = Files.list(binary.getParent())) {
            assertEquals(List.of(binary), files.toList());
        }
    }

    @Test
    void aFailedBuildWarnsOnceAndIsNotTriedAgain(@TempDir Path root) {
        FakeImage image = new FakeImage();
        image.exit = 1;
        NativeExtensions n = NativeExtensions.of(root, true, image);
        List<Optional<Path>> out = new ArrayList<>();
        String first =
                Logs.capture(() -> out.add(n.build("someone/format", "1.0.0", List.of(), MAIN, JAVA, List.of())));
        String second =
                Logs.capture(() -> out.add(n.build("someone/format", "1.0.0", List.of(), MAIN, JAVA, List.of())));
        assertEquals(List.of(Optional.empty(), Optional.empty()), out);
        assertTrue(
                first.contains("someone/format")
                        && first.contains("native-image exited with 1")
                        && first.contains("JVM"),
                first
        );
        assertFalse(second.contains("Could not build"), second);
        assertEquals(1, image.built.size());
        assertEquals(Optional.empty(), n.find("someone/format", "1.0.0", MAIN, List.of()));
        image.exit = 0;
        assertTrue(build(n, "1.0.1", MAIN).isPresent());
    }

    @Test
    void withoutAGraalvmItWarnsOnceAndDoesNotInstallAgain(@TempDir Path root) {
        FakeImage image = new FakeImage();
        image.noGraalvm = true;
        NativeExtensions n = NativeExtensions.of(root, true, image);
        AtomicInteger warnings = new AtomicInteger();
        for (String main : List.of(MAIN, MAIN, "dev.example.format.Check")) {
            String log = Logs.capture(() -> assertEquals(
                    Optional.empty(),
                    n.build("someone/format", "1.0.0", List.of(), main, JAVA, List.of())
            ));
            if (log.contains("Could not build")) {
                warnings.incrementAndGet();
                assertTrue(log.contains("someone/format") && log.contains("offline"), log);
            }
        }
        assertEquals(1, warnings.get());
        assertEquals(List.of(true, false, false), image.installs);
        assertTrue(image.built.isEmpty());
        image.noGraalvm = false;
        assertTrue(build(n, "1.0.0", MAIN).isPresent());
    }

    @Test
    void theSwitchTurnsItOffWithoutAWord(@TempDir Path root) {
        FakeImage image = new FakeImage();
        NativeExtensions n = NativeExtensions.of(root, false, image);
        String log = Logs.capture(() -> assertEquals(
                Optional.empty(),
                n.build("someone/format", "1.0.0", List.of(), MAIN, JAVA, List.of())
        ));
        assertEquals("", log);
        assertTrue(image.installs.isEmpty());
        build(NativeExtensions.of(root, true, image), "1.0.0", MAIN).orElseThrow();
        assertEquals(Optional.empty(), n.find("someone/format", "1.0.0", MAIN, List.of()));
        assertFalse(NativeExtensions.enabled("0"));
        assertTrue(NativeExtensions.enabled(null));
        assertTrue(NativeExtensions.enabled("1"));
    }

    @Test
    void keysOfAnyShapeStayInsideTheCache(@TempDir Path root) {
        NativeExtensions n = NativeExtensions.of(root, true, new FakeImage());
        Path odd = build(n, "../github.com/a/b", "../x", List.of(), MAIN).orElseThrow();
        Path plain = build(n, "github.com_a_b", "_x", List.of(), MAIN).orElseThrow();
        assertTrue(odd.normalize().startsWith(root), odd.toString());
        assertNotEquals(odd, plain);
    }

    @Test
    void noFallbackOnlyForGraalVmsThatStillHaveFallbackImages() {
        for (int major : new int[]{21, 23, 24, 25}) {
            Jdk graal = new Jdk(Path.of("/graalvm-" + major), major, major + ".0.1", true, "graalvm_community", true);
            List<String> cmd = Builder.nativeImageCommand(
                    graal,
                    List.of("--add-modules=jdk.compiler"),
                    List.of(Path.of("/a.jar")),
                    Path.of("/out"),
                    "a.Main"
            );
            assertEquals(major < 24, cmd.contains("--no-fallback"), "GraalVM " + major + ": " + cmd);
            assertEquals(
                    List.of(
                            "--add-modules=jdk.compiler",
                            "-cp",
                            Path.of("/a.jar").toString(),
                            "-o",
                            Path.of("/out").toString(),
                            "a.Main"
                    ),
                    cmd.subList(cmd.size() - 6, cmd.size()),
                    cmd.toString()
            );
        }
    }
}
