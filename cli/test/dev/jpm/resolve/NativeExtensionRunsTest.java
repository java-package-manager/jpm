package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.build.NativeExtensions;
import dev.jpm.testing.Logs;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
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
    private static final String JOINED = "fmt.jar" + File.pathSeparator + "dep.jar";
    private static final String JAVA = "/jdk/bin/java";

    private static final class FakeImage implements NativeExtensions.NativeImage {
        final List<String> built = new ArrayList<>();
        final List<JavaSpec> javas = new ArrayList<>();
        final List<List<String>> options = new ArrayList<>();

        @Override
        public Jdk graalvm(JavaSpec java, boolean install) {
            javas.add(java);
            return new Jdk(Path.of("/graalvm-21"), 21, "21.0.5", true, "graalvm_community", true);
        }

        @Override
        public int run(Jdk graalvm, List<String> options, List<Path> classpath, String mainClass, Path out) {
            built.add(mainClass + " " + classpath);
            this.options.add(options);
            Fs.write(Jdk.windowsExe(out), "#!/bin/sh\necho \"native " + mainClass + " $*\"\n"
                    + "echo \"cp=$JPM_EXTENSION_CLASSPATH\"\necho \"java=$JPM_EXTENSION_JAVA\"\n");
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
        return ext(dir, nativeImage, "", "fmt", COMMIT);
    }

    private static InstalledExtension ext(Path dir, boolean nativeImage, String fields, String repo, String commit) {
        Manifest m = Manifest.parse(dir.resolve("fmt/project.jsonc"), "{ \"name\": \"fmt\", \"version\": \"1.0.0\", \"java\": \"21\"," + fields
                + " \"extension\": { \"id\": \"me/fmt\", " + (nativeImage ? "\"native\": true, " : "") + EXTENSION + " } }");
        DepKey key = DepKey.parse("github:me/" + repo);
        Graph.Pkg pkg = new Graph.Pkg(key.toString(), Graph.Kind.GIT);
        pkg.commit = commit;
        GitModule module = new GitModule(key, commit, m, m, "", Map.of());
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
        assertTrue(natives.find("me/fmt", COMMIT, "fmt.Resolve", List.of()).isPresent(), "kept by the extension's id and locked commit");
    }

    @Test
    void itsNativeArgsGoToNativeImageAndKeyTheBinary(@TempDir Path dir) {
        FakeImage image = new FakeImage();
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, image);
        InstalledExtension e = ext(dir, true, " \"nativeArgs\": [\"--add-modules=jdk.compiler\", \"-H:+AllowJRTFileSystem\"],", "fmt", COMMIT);
        AtomicInteger classpaths = new AtomicInteger();
        Logs.quietly(() -> e.buildNative(natives, counting(classpaths)));
        List<String> args = List.of("--add-modules=jdk.compiler", "-H:+AllowJRTFileSystem");
        assertEquals(List.of(args, args, args, args), image.options, "the \"nativeArgs\" of the extension's own manifest");
        assertTrue(natives.find("me/fmt", COMMIT, "fmt.Main", args).isPresent());
        assertFalse(natives.find("me/fmt", COMMIT, "fmt.Main", List.of()).isPresent(), "kept by them too");
        Path binary = natives.find("me/fmt", COMMIT, "fmt.Main", args).orElseThrow();
        assertEquals(binary.toString(), e.launch(List.of("java:fmt.Main"), List.of(), natives, counting(classpaths), () -> JAVA).command().get(0),
                "a call finds the binary built with them");
        Logs.quietly(() -> ext(dir, true).buildNative(natives, counting(classpaths)));
        assertEquals(List.of(), image.options.get(4), "without them, native-image gets none, and builds again");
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
        InstalledExtension.Launch launch = e.launch(List.of("java:fmt.Main", "--check"), List.of("A.java"), natives, counting(classpaths), () -> JAVA);
        Path binary = natives.find("me/fmt", COMMIT, "fmt.Main", List.of()).orElseThrow();
        assertEquals(List.of(binary.toString(), "--check", "A.java"), launch.command());
        assertEquals(Map.of(InstalledExtension.CLASSPATH_VARIABLE, JOINED, InstalledExtension.JAVA_VARIABLE, JAVA), launch.env(),
                "the classpath and java it would run on the JVM with, so that it can start a class there");
        Exec.Result r = Exec.capture(dir, launch.command(), launch.env());
        assertEquals(0, r.exit(), r.err());
        assertEquals("native fmt.Main --check A.java\ncp=" + JOINED + "\njava=" + JAVA, r.out().strip());
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the fake binary is a shell script")
    void aNativeCallWhoseClasspathCannotBeHadRunsWithoutTheVariables(@TempDir Path dir) {
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        InstalledExtension e = ext(dir, true);
        Logs.quietly(() -> e.buildNative(natives, counting(new AtomicInteger())));
        Supplier<List<Path>> failing = () -> {
            throw new JpmException("offline and dep.jar is not cached");
        };
        InstalledExtension.Launch launch = e.launch(List.of("java:fmt.Main"), List.of(), natives, failing, () -> JAVA);
        assertEquals(natives.find("me/fmt", COMMIT, "fmt.Main", List.of()).orElseThrow().toString(), launch.command().get(0));
        assertEquals(Map.of(), launch.env());
    }

    @Test
    void withoutABinaryACallRunsTheJvm(@TempDir Path dir) {
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        AtomicInteger classpaths = new AtomicInteger();
        InstalledExtension.Launch jvm = ext(dir, true).launch(List.of("java:fmt.Main"), List.of("A.java"), natives, counting(classpaths), () -> JAVA);
        assertEquals(List.of(JAVA, "-cp", JOINED, "fmt.Main", "A.java"), jvm.command());
        assertEquals(Map.of(InstalledExtension.CLASSPATH_VARIABLE, JOINED, InstalledExtension.JAVA_VARIABLE, JAVA), jvm.env(),
                "the classpath and java it runs with");
        InstalledExtension built = ext(dir, true);
        Logs.quietly(() -> built.buildNative(natives, counting(classpaths)));
        NativeExtensions off = NativeExtensions.of(dir.resolve("native"), false, new FakeImage());
        List<String> again = built.launch(List.of("java:fmt.Main"), List.of(), off, counting(classpaths), () -> JAVA).command();
        assertEquals("fmt.Main", again.get(again.size() - 1), "JPM_NATIVE_EXTENSIONS=0 runs the JVM even with a binary built");
        List<String> plain = ext(dir, false).launch(List.of("java:fmt.Main"), List.of(), natives, counting(classpaths), () -> JAVA).command();
        assertEquals("fmt.Main", plain.get(plain.size() - 1), "an extension that does not declare native runs the JVM");
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the script is a shell script")
    void aScriptGetsNeitherVariable(@TempDir Path dir) {
        Path src = dir.resolve("src");
        Fs.write(src.resolve("bin/doctor"), "#!/bin/sh\necho \"doctor ${JPM_EXTENSION_CLASSPATH-unset} ${JPM_EXTENSION_JAVA-unset}\"\n");
        List<String> git = List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false");
        Exec.checked(src, Exec.cmd("git", "init", "--quiet"));
        Exec.checked(src, Exec.cmd("git", "add", "-A"));
        List<String> commit = new ArrayList<>(git);
        commit.addAll(List.of("commit", "--quiet", "-m", "doctor"));
        Exec.checked(src, commit);
        String head = Exec.checked(src, Exec.cmd("git", "rev-parse", "HEAD")).out().strip();
        Path mirror = Fs.home().resolve("git/github/me/fmt-doctor.git");
        Fs.mkdirs(mirror.getParent());
        Exec.checked(mirror.getParent(), Exec.cmd("git", "clone", "--quiet", "--mirror", src.toString(), "fmt-doctor.git"));
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        AtomicInteger classpaths = new AtomicInteger();
        InstalledExtension.Launch launch = ext(dir, true, "", "fmt-doctor", head).launch(List.of("bin/doctor"), List.of(), natives, counting(classpaths), () -> JAVA);
        assertEquals(Map.of(), launch.env());
        assertEquals(0, classpaths.get());
        Exec.Result r = Exec.capture(dir, launch.command(), launch.env());
        assertEquals(0, r.exit(), r.err());
        assertEquals("doctor unset unset", r.out().strip());
    }
}
