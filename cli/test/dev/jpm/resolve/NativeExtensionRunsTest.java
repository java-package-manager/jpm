package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.build.NativeExtensions;
import dev.jpm.testing.Logs;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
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
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    private static final Path HOME = Path.of("/jdk-21");
    private static final Jdk JDK = new Jdk(HOME, 21, "21.0.5", false, "temurin", true);
    private static final String JAVA = JDK.java();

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
            Fs.write(
                    Jdk.windowsExe(out),
                    "#!/bin/sh\necho \"native " + mainClass + " $*\"\n"
                            + "echo \"cp=$JPM_EXTENSION_CLASSPATH\"\necho \"java=$JPM_EXTENSION_JAVA\"\n"
            );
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

    private static String cache(String id) {
        return Fs.home().resolve("extension-cache").resolve(id).toString();
    }

    private static InstalledExtension ext(Path dir, boolean nativeImage) {
        return ext(dir, nativeImage, "", "fmt", COMMIT);
    }

    private static InstalledExtension ext(Path dir, boolean nativeImage, String fields, String repo, String commit) {
        return ext(dir, nativeImage, fields, repo, commit, "21");
    }

    private static InstalledExtension ext(
            Path dir,
            boolean nativeImage,
            String fields,
            String repo,
            String commit,
            String java
    ) {
        Manifest m = Manifest.parse(
                dir.resolve("fmt/project.jsonc"),
                "{ \"name\": \"fmt\", \"version\": \"1.0.0\", \"java\": \"" + java + "\"," + fields
                        + " \"extension\": { \"id\": \"me/fmt\", " + (nativeImage ? "\"native\": true, " : "")
                        + EXTENSION + " } }"
        );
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
        assertEquals(
                List.of(
                        "fmt.Main " + CLASSPATH,
                        "fmt.Check " + CLASSPATH,
                        "fmt.After " + CLASSPATH,
                        "fmt.Resolve " + CLASSPATH
                ),
                image.built,
                "every distinct java: class of its commands, checks, after and resolve, with its classpath"
        );
        assertEquals(JavaSpec.parse("21"), image.javas.getFirst(), "with the extension's own Java version");
        Logs.quietly(() -> e.buildNative(natives, counting(classpaths)));
        assertEquals(4, image.built.size(), "a binary already built is kept");
        assertTrue(
                natives.find("me/fmt", COMMIT, "fmt.Resolve", List.of()).isPresent(),
                "kept by the extension's id and locked commit"
        );
    }

    @Test
    void itsNativeArgsGoToNativeImageAndKeyTheBinary(@TempDir Path dir) {
        FakeImage image = new FakeImage();
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, image);
        InstalledExtension e = ext(
                dir,
                true,
                " \"nativeArgs\": [\"--add-modules=jdk.compiler\", \"-H:+AllowJRTFileSystem\"],",
                "fmt",
                COMMIT
        );
        AtomicInteger classpaths = new AtomicInteger();
        Logs.quietly(() -> e.buildNative(natives, counting(classpaths)));
        List<String> args = List.of("--add-modules=jdk.compiler", "-H:+AllowJRTFileSystem");
        assertEquals(
                List.of(args, args, args, args),
                image.options,
                "the \"nativeArgs\" of the extension's own manifest"
        );
        assertTrue(natives.find("me/fmt", COMMIT, "fmt.Main", args).isPresent());
        assertFalse(natives.find("me/fmt", COMMIT, "fmt.Main", List.of()).isPresent(), "kept by them too");
        Path binary = natives.find("me/fmt", COMMIT, "fmt.Main", args).orElseThrow();
        assertEquals(
                binary.toString(),
                e.launch(List.of("java:fmt.Main"), List.of(), natives, counting(classpaths), () -> JDK)
                        .command()
                        .getFirst(),
                "a call finds the binary built with them"
        );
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
        InstalledExtension.Launch launch = e.launch(
                List.of("java:fmt.Main", "--check"),
                List.of("A.java"),
                natives,
                counting(classpaths),
                () -> JDK
        );
        Path binary = natives.find("me/fmt", COMMIT, "fmt.Main", List.of()).orElseThrow();
        assertEquals(List.of(binary.toString(), "--check", "A.java"), launch.command());
        assertEquals(
                Map.of(
                        InstalledExtension.CACHE_VARIABLE,
                        cache("me/fmt"),
                        InstalledExtension.CLASSPATH_VARIABLE,
                        JOINED,
                        InstalledExtension.JAVA_VARIABLE,
                        JAVA,
                        InstalledExtension.JAVA_HOME_VARIABLE,
                        HOME.toString()
                ),
                launch.env(),
                "the classpath and java it would run on the JVM with, so that it can start a class there, and the "
                        + "extension's JDK"
        );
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
        InstalledExtension.Launch launch = e.launch(List.of("java:fmt.Main"), List.of(), natives, failing, () -> JDK);
        assertEquals(
                natives.find("me/fmt", COMMIT, "fmt.Main", List.of()).orElseThrow().toString(),
                launch.command().getFirst()
        );
        assertEquals(Map.of(InstalledExtension.CACHE_VARIABLE, cache("me/fmt")), launch.env());
    }

    @Test
    void withoutABinaryACallRunsTheJvm(@TempDir Path dir) {
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        AtomicInteger classpaths = new AtomicInteger();
        InstalledExtension.Launch jvm = ext(dir, true)
                .launch(List.of("java:fmt.Main"), List.of("A.java"), natives, counting(classpaths), () -> JDK);
        assertEquals(List.of(JAVA, "-cp", JOINED, "fmt.Main", "A.java"), jvm.command());
        assertEquals(
                Map.of(
                        InstalledExtension.CACHE_VARIABLE,
                        cache("me/fmt"),
                        InstalledExtension.CLASSPATH_VARIABLE,
                        JOINED,
                        InstalledExtension.JAVA_VARIABLE,
                        JAVA,
                        InstalledExtension.JAVA_HOME_VARIABLE,
                        HOME.toString()
                ),
                jvm.env(),
                "the classpath and java it runs with"
        );
        InstalledExtension built = ext(dir, true);
        Logs.quietly(() -> built.buildNative(natives, counting(classpaths)));
        NativeExtensions off = NativeExtensions.of(dir.resolve("native"), false, new FakeImage());
        List<String> again =
                built.launch(List.of("java:fmt.Main"), List.of(), off, counting(classpaths), () -> JDK).command();
        assertEquals("fmt.Main", again.getLast(), "JPM_NATIVE_EXTENSIONS=0 runs the JVM even with a binary built");
        List<String> plain = ext(dir, false)
                .launch(List.of("java:fmt.Main"), List.of(), natives, counting(classpaths), () -> JDK)
                .command();
        assertEquals("fmt.Main", plain.getLast(), "an extension that does not declare native runs the JVM");
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the script is a shell script")
    void aScriptGetsNeitherVariable(@TempDir Path dir) {
        Path src = dir.resolve("src");
        Fs.write(
                src.resolve("bin/doctor"),
                "#!/bin/sh\necho \"doctor ${JPM_EXTENSION_CLASSPATH-unset} ${JPM_EXTENSION_JAVA-unset}\"\n"
        );
        List<String> git =
                List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false");
        Exec.checked(src, Exec.cmd("git", "init", "--quiet"));
        Exec.checked(src, Exec.cmd("git", "add", "-A"));
        List<String> commit = new ArrayList<>(git);
        commit.addAll(List.of("commit", "--quiet", "-m", "doctor"));
        Exec.checked(src, commit);
        String head = Exec.checked(src, Exec.cmd("git", "rev-parse", "HEAD")).out().strip();
        Path mirror = Fs.home().resolve("git/github/me/fmt-doctor.git");
        Fs.mkdirs(mirror.getParent());
        Exec.checked(
                mirror.getParent(),
                Exec.cmd("git", "clone", "--quiet", "--mirror", src.toString(), "fmt-doctor.git")
        );
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        AtomicInteger classpaths = new AtomicInteger();
        InstalledExtension.Launch launch = ext(dir, true, "", "fmt-doctor", head)
                .launch(List.of("bin/doctor"), List.of(), natives, counting(classpaths), () -> JDK);
        assertEquals(Map.of(InstalledExtension.CACHE_VARIABLE, cache("me/fmt")), launch.env());
        assertEquals(0, classpaths.get());
        Exec.Result r = Exec.capture(dir, launch.command(), launch.env());
        assertEquals(0, r.exit(), r.err());
        assertEquals("doctor unset unset", r.out().strip());
    }

    @Test
    void runsOnTheJdkItsJavaNames(@TempDir Path dir) {
        boolean windows = InstalledExtension.os().equals("windows");
        for (String version : List.of("98.0.2", "99.0.1", "99.0.3", "100.0.1")) {
            Path home = Jdk.managedRoot().resolve("temurin-" + version);
            Fs.write(home.resolve("bin").resolve(windows ? "javac.exe" : "javac"), "");
            Fs.write(home.resolve("bin").resolve(windows ? "java.exe" : "java"), "");
            Fs.write(home.resolve("release"), "IMPLEMENTOR=\"Eclipse Adoptium\"\nJAVA_VERSION=\"" + version + "\"\n");
            Fs.write(home.resolve(".jpm-jdk"), "temurin\n" + version + "\n");
        }
        InstalledExtension e = ext(dir, false, "", "fmt", COMMIT, "99");
        String offline = System.getProperty("jpm.offline");
        System.setProperty("jpm.offline", "true");
        Jdk.reset();
        try {
            assertEquals("99.0.3", e.jdk().version(), "the newest of its Java version, not the newest JDK");
            assertEquals("98.0.2", ext(dir, false, "", "fmt", COMMIT, "temurin-98").jdk().version());
            Fs.deleteTree(Jdk.managedRoot());
            Jdk.reset();
            JpmException missing =
                    assertThrows(JpmException.class, () -> e.launch(List.of("java:fmt.Main"), List.of()));
            assertTrue(
                    missing.getMessage().startsWith(
                            "me/fmt needs the JDK its \"java\" names: 99 is not installed and jpm is offline"
                    ),
                    missing.getMessage()
            );
            assertEquals("run it once without --offline", missing.hint());
        } finally {
            if (offline == null) System.clearProperty("jpm.offline");
            else System.setProperty("jpm.offline", offline);
            Jdk.reset();
        }
    }

    private static Path release(Path dir, InstalledExtension e, List<String> mains) {
        Path release = dir.resolve("release");
        StringBuilder sums = new StringBuilder();
        for (String main : mains) {
            String asset = e.releaseAsset(main);
            Fs.write(release.resolve(asset), "#!/bin/sh\necho \"released " + main + " $* home=$JPM_JAVA_HOME\"\n");
            sums.append(Hash.sha256(release.resolve(asset))).append("  ").append(asset).append('\n');
        }
        Fs.write(release.resolve("SHA256SUMS"), sums.toString());
        return release;
    }

    private static Function<String, NativeExtensions.Release> from(Path release, InstalledExtension e) {
        return main -> new NativeExtensions.Release(
                release.toUri().toString().replaceAll("/$", ""),
                e.releaseAsset(main)
        );
    }

    @Test
    void anAssetIsNamedByTheExtensionAndThePlatform(@TempDir Path dir) {
        String platform = InstalledExtension.os() + "-" + InstalledExtension.arch()
                + (InstalledExtension.os().equals("windows") ? ".exe" : "");
        assertEquals(
                "fmt-fmt.Main-" + platform,
                ext(dir, true).releaseAsset("fmt.Main"),
                "one asset per class when it runs several"
        );
        Manifest m = Manifest.parse(
                dir.resolve("one/project.jsonc"),
                "{ \"name\": \"one\", \"version\": \"1.0.0\","
                        + " \"extension\": { \"id\": \"me/jpm-one\", \"native\": true, \"commands\": { \"one\": { "
                        + "\"run\": [\"java:one.Main\"] },"
                        + " \"one check\": { \"run\": [\"java:one.Main\", \"--check\"] } } } }"
        );
        DepKey key = DepKey.parse("github:me/jpm-one");
        Graph.Pkg pkg = new Graph.Pkg(key.toString(), Graph.Kind.GIT);
        pkg.commit = COMMIT;
        GitModule module = new GitModule(key, COMMIT, m, m, "", Map.of());
        InstalledExtension one =
                new InstalledExtension(m.extension, "project", key, "1.0.0", pkg, null, null, module, 0);
        assertEquals(
                "jpm-one-" + platform,
                one.releaseAsset("one.Main"),
                "the last part of its id when it runs one class, as jpm-linux-x64"
        );
        assertEquals(null, one.release("one.Main"), "an extension locked to a commit has no release");
        pkg.tag = "v1.0.0";
        assertEquals(
                new NativeExtensions.Release(
                        "https://github.com/me/jpm-one/releases/download/v1.0.0",
                        "jpm-one-" + platform
                ),
                one.release("one.Main"),
                "the GitHub release of its locked tag"
        );
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the released binary is a shell script")
    void aReleasedBinaryIsDownloadedCheckedAndRunInsteadOfBuilt(@TempDir Path dir) {
        FakeImage image = new FakeImage();
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, image);
        InstalledExtension e = ext(dir, true);
        Path release = release(dir, e, List.of("fmt.Main", "fmt.Check"));
        AtomicInteger classpaths = new AtomicInteger();
        Logs.quietly(() -> e.buildNative(natives, counting(classpaths), from(release, e)));
        assertEquals(
                List.of("fmt.After " + CLASSPATH, "fmt.Resolve " + CLASSPATH),
                image.built,
                "only the classes the release has no binary for are built"
        );
        Path binary = natives.find("me/fmt", COMMIT, "fmt.Main", List.of()).orElseThrow();
        String sha = Hash.sha256(release.resolve(e.releaseAsset("fmt.Main")));
        assertEquals(
                "release-" + sha.substring(0, 16),
                binary.getParent().getFileName().toString().replaceAll("-[^-]+-[^-]+$", ""),
                "kept by the extension's commit and the binary's SHA-256"
        );
        InstalledExtension.Launch launch = e.launch(
                List.of("java:fmt.Main", "--check"),
                List.of("A.java"),
                natives,
                counting(classpaths),
                () -> JDK
        );
        assertEquals(List.of(binary.toString(), "--check", "A.java"), launch.command());
        Exec.Result r = Exec.capture(dir, launch.command(), launch.env());
        assertEquals("released fmt.Main --check A.java home=" + HOME, r.out().strip(), "with the extension's JDK");

        Fs.deleteTree(release);
        Logs.quietly(() -> e.buildNative(natives, counting(classpaths), from(release, e)));
        assertEquals(2, image.built.size(), "a downloaded binary is kept: the release is not asked again");
    }

    @Test
    void aBinaryThatDoesNotMatchItsChecksumFailsTheInstall(@TempDir Path dir) {
        FakeImage image = new FakeImage();
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, image);
        InstalledExtension e = ext(dir, true);
        Path release = release(dir, e, List.of("fmt.Main"));
        Fs.write(release.resolve(e.releaseAsset("fmt.Main")), "#!/bin/sh\necho tampered\n");
        JpmException failure = assertThrows(
                JpmException.class,
                () -> Logs.quietly(() -> e.buildNative(natives, counting(new AtomicInteger()), from(release, e)))
        );
        assertTrue(
                failure.getMessage().startsWith(
                        "The binary of fmt.Main in the release of me/fmt does not match the release's SHA256SUMS"
                ),
                failure.getMessage()
        );
        assertEquals(List.of(), image.built, "nothing is built in its place");
        assertFalse(natives.find("me/fmt", COMMIT, "fmt.Main", List.of()).isPresent(), "and nothing is kept");
    }

    @Test
    void withoutABinaryInTheReleaseItIsBuiltFromSource(@TempDir Path dir) {
        FakeImage image = new FakeImage();
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, image);
        InstalledExtension e = ext(dir, true);
        Path release = dir.resolve("release");
        Fs.mkdirs(release);
        Logs.quietly(() -> e.buildNative(natives, counting(new AtomicInteger()), from(release, e)));
        assertEquals(4, image.built.size(), "a release without SHA256SUMS");
        Fs.write(
                release.resolve("SHA256SUMS"),
                "0000000000000000000000000000000000000000000000000000000000000000  other-linux-x64\n"
        );
        FakeImage again = new FakeImage();
        Logs.quietly(() -> e.buildNative(
                NativeExtensions.of(dir.resolve("again"), true, again),
                counting(new AtomicInteger()),
                from(release, e)
        ));
        assertEquals(4, again.built.size(), "a release that lists no binary for the class and platform");
    }

    @Test
    void downloadsCanBeTurnedOff(@TempDir Path dir) {
        InstalledExtension e = ext(dir, true);
        Path release = release(dir, e, List.of("fmt.Main", "fmt.Check", "fmt.After", "fmt.Resolve"));
        FakeImage image = new FakeImage();
        Logs.quietly(() -> e.buildNative(
                NativeExtensions.of(dir.resolve("native"), true, image),
                counting(new AtomicInteger()),
                from(release, e)
        ));
        assertEquals(List.of(), image.built);
        Path downloaded = NativeExtensions.of(dir.resolve("native"), true, image)
                .find("me/fmt", COMMIT, "fmt.Main", List.of())
                .orElseThrow();
        NativeExtensions source = NativeExtensions.of(dir.resolve("native"), true, false, image);
        assertFalse(
                source.find("me/fmt", COMMIT, "fmt.Main", List.of()).isPresent(),
                "JPM_EXTENSION_BINARIES=0 does not run a downloaded binary"
        );
        Logs.quietly(() -> e.buildNative(source, counting(new AtomicInteger()), from(release, e)));
        assertEquals(4, image.built.size(), "but builds every class from source");
        Path built = source.find("me/fmt", COMMIT, "fmt.Main", List.of()).orElseThrow();
        assertFalse(built.equals(downloaded));
        assertEquals(
                downloaded,
                NativeExtensions.of(dir.resolve("native"), true, image)
                        .find("me/fmt", COMMIT, "fmt.Main", List.of())
                        .orElseThrow(),
                "with downloads on, a downloaded binary wins over one built"
        );
    }

    private static InstalledExtension tool(Path dir) {
        Manifest m = Manifest.parse(
                dir.resolve("tool/project.jsonc"),
                "{ \"name\": \"tool\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/tool\", \"commands\": { "
                        + "\"tool\": { \"run\": [\"release:tool-{os}-{arch}\", \"run\"] } },"
                        + " \"checks\": { \"ok\": { \"run\": [\"release:tool-{os}-{arch}\", \"check\"] } } } }"
        );
        DepKey key = DepKey.parse("github:me/tool");
        Graph.Pkg pkg = new Graph.Pkg(key.toString(), Graph.Kind.GIT);
        pkg.commit = COMMIT;
        pkg.tag = "1.0.0";
        GitModule module = new GitModule(key, COMMIT, m, m, "", Map.of());
        return new InstalledExtension(m.extension, "project", key, "1.0.0", pkg, null, null, module, 0);
    }

    private static Function<String, NativeExtensions.Release> releases(Path dir, String content, String listed) {
        Path release = dir.resolve("release");
        String asset = InstalledExtension.programAsset("tool-{os}-{arch}");
        Fs.write(release.resolve(asset), content);
        String sum = Hash.sha256(release.resolve(asset));
        Fs.write(release.resolve("SHA256SUMS"), sum + "  " + (listed == null ? asset : listed) + "\n");
        return name -> new NativeExtensions.Release(release.toUri().toString().replaceAll("/$", ""), name);
    }

    private static InstalledExtension.Launch launch(InstalledExtension e, NativeExtensions natives) {
        return e.launch(
                e.descriptor().command("tool").run(),
                List.of("a"),
                natives,
                () -> {
                    throw new AssertionError("a program needs no classpath");
                },
                () -> {
                    throw new AssertionError("a program needs no JDK");
                }
        );
    }

    @Test
    void aProgramOfTheReleaseIsDownloadedOnceAndRunWithoutAJvm(@TempDir Path dir) {
        InstalledExtension e = tool(dir);
        assertEquals(List.of("tool-{os}-{arch}"), e.descriptor().releasePrograms());
        assertEquals(List.of(), e.descriptor().javaMains());
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), false, new FakeImage());
        var releases = releases(dir, "the program", null);
        Logs.quietly(() -> e.downloadPrograms(natives, releases));
        Fs.deleteTree(dir.resolve("release"));
        Logs.quietly(() -> e.downloadPrograms(natives, releases));
        InstalledExtension.Launch launch = launch(e, natives);
        Path program = Path.of(launch.command().getFirst());
        assertEquals(InstalledExtension.programAsset("tool-{os}-{arch}"), program.getFileName().toString());
        assertEquals("the program", Fs.read(program));
        assertEquals(List.of("run", "a"), launch.command().subList(1, 3));
        assertEquals(Map.of(InstalledExtension.CACHE_VARIABLE, cache("me/tool")), launch.env());

        NativeExtensions off = NativeExtensions.of(dir.resolve("native"), true, false, new FakeImage());
        String refused = assertThrows(JpmException.class, () -> launch(e, off)).getMessage();
        assertTrue(refused.contains("JPM_EXTENSION_BINARIES=0"), refused);
    }

    @Test
    void aReleaseRunNamesAFileNotAPath(@TempDir Path dir) {
        for (String bad : List.of("release:", "release:bin/tool", "release:../tool", "release:{version}")) {
            JpmException e = assertThrows(JpmException.class, () -> Manifest.parse(
                    dir.resolve("project.jsonc"),
                    "{ \"name\": \"tool\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/tool\","
                            + " \"commands\": { \"tool\": { \"run\": [\"" + bad + "\"] } } } }"
            ));
            assertTrue(e.getMessage().contains("takes the name of a file in the extension's release"), e.getMessage());
        }
    }

    @Test
    void aProgramThatDoesNotMatchItsChecksumFailsTheInstall(@TempDir Path dir) {
        InstalledExtension e = tool(dir);
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        var releases = releases(dir, "the program", null);
        Fs.write(dir.resolve("release").resolve(InstalledExtension.programAsset("tool-{os}-{arch}")), "tampered");
        JpmException failure =
                assertThrows(JpmException.class, () -> Logs.quietly(() -> e.downloadPrograms(natives, releases)));
        assertTrue(failure.getMessage().contains("does not match the release's SHA256SUMS"), failure.getMessage());
        Fs.write(dir.resolve("release").resolve(InstalledExtension.programAsset("tool-{os}-{arch}")), "the program");
        Logs.quietly(() -> e.downloadPrograms(natives, releases));
        assertEquals("the program", Fs.read(Path.of(launch(e, natives).command().getFirst())), "nothing was kept");
    }

    @Test
    void aProgramThatCannotBeHadOnlyWarnsOnInstallAndFailsTheCall(@TempDir Path dir) {
        InstalledExtension e = tool(dir);
        NativeExtensions natives = NativeExtensions.of(dir.resolve("native"), true, new FakeImage());
        var otherPlatform = releases(dir, "the program", "tool-plan9-x64");
        Logs.quietly(() -> e.downloadPrograms(natives, otherPlatform));
        Logs.quietly(() -> e.downloadPrograms(natives, asset -> null));
        e.pkg().tag = null;
        String message = assertThrows(JpmException.class, () -> launch(e, natives)).getMessage();
        assertTrue(message.contains("not locked to a tag"), message);
    }
}
