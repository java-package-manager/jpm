package dev.jpm.build;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.testing.Logs;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "kotlin": Kotlin sources compiled with kotlinc, mixed with Java.
 */
class KotlinTest {
    private static Manifest parse(Path dir, String json) {
        return Manifest.parse(dir.resolve("project.jsonc"), json);
    }

    @Test
    void settings(@TempDir Path dir) {
        Manifest plain = parse(dir, "{ \"name\": \"a\", \"kotlin\": \"2.2.20\" }");
        assertEquals("2.2.20", plain.kotlin.version());
        assertEquals(List.of(), plain.kotlin.plugins());

        Manifest full = parse(dir, """
                { "name": "a", "layout": "maven",
                  "kotlin": { "version": "2.4.10", "plugins": ["assignment", "com.example:my-plugin", "com.example:pinned:1.0"],
                              "args": ["-Xjsr305=strict", "-J-Xmx1g"] } }
                """);
        assertEquals(
                List.of(
                        "org.jetbrains.kotlin:kotlin-assignment-compiler-plugin-embeddable:2.4.10",
                        "com.example:my-plugin:2.4.10",
                        "com.example:pinned:1.0"
                ),
                full.kotlin.pluginCoordinates()
        );
        assertEquals(List.of(dir.resolve("src/main/java"), dir.resolve("src/main/kotlin")), full.sourceDirs(dir));
        assertEquals(List.of(dir.resolve("src/test/java"), dir.resolve("src/test/kotlin")), full.testSourceDirs(dir));
        assertEquals(List.of(dir.resolve("src")), plain.sourceDirs(dir));

        assertNull(parse(dir, "{ \"name\": \"a\" }").kotlin);
        assertThrows(JpmException.class, () -> parse(dir, "{ \"name\": \"a\", \"kotlin\": \"2.+\" }"));
        assertThrows(
                JpmException.class,
                () -> parse(dir, "{ \"name\": \"a\", \"kotlin\": { \"version\": \"2.2.20\", \"plugin\": [] } }")
        );
        JpmException e = assertThrows(JpmException.class, () -> parse(
                dir,
                "{ \"name\": \"a\", \"kotlin\": { \"version\": \"2.2.20\", \"plugins\": [\"assigment\"] } }"
        ));
        assertTrue(e.getMessage().contains("sam-with-receiver"), e.getMessage());
    }

    @Test
    void workspaceModulesInheritKotlin(@TempDir Path dir) {
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"workspace\": [\"a\", \"b\"],"
                        + " \"kotlin\": \"2.4.10\", \"testJvmArgs\": [\"-Xmx1g\"] }"
        );
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"a\" }");
        Fs.write(
                dir.resolve("b/project.jsonc"),
                "{ \"name\": \"b\", \"kotlin\": \"2.2.20\", \"testJvmArgs\": [\"-ea\"] }"
        );
        Project p = Project.load(dir);
        assertEquals("2.4.10", p.module("a").manifest.kotlin.version());
        assertEquals("2.2.20", p.module("b").manifest.kotlin.version());
        assertEquals(List.of("-Xmx1g", "-ea"), p.module("b").manifest.testJvmArgs);
    }

    @Test
    void kotlinSourcesNeedAKotlinVersion(@TempDir Path dir) {
        Path p = dir.resolve("p");
        Fs.write(p.resolve("project.jsonc"), "{ \"name\": \"p\", \"version\": \"1.0.0\" }");
        Fs.write(p.resolve("src/app/Main.kt"), "package app\nfun main() {}\n");
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(
                project,
                Install.run(project, r, new Install.Options(false, true, Set.of(), true)),
                r,
                Env.Mode.PRODUCTION
        );
        JpmException e = assertThrows(JpmException.class, () -> b.compileMain(project.modules.getFirst()));
        assertTrue(e.getMessage().contains("\"kotlin\""), e.getMessage());
    }

    /**
     * Needs kotlinc and the Kotlin standard library from Maven Central.
     */
    @Test
    @Tag("live")
    void compilesKotlinAndJavaTogether(@TempDir Path dir) throws Exception {
        kotlinOnlyModuleWithDefines(dir.resolve("kotlin-only"));
        compilesKotlinIncrementally(dir.resolve("incremental"));
        for (String version : List.of("2.0.0", "2.5.0"))
            buildsForSeveralTargets(dir.resolve("targets-" + version), version);
        buildsNativePrograms(dir.resolve("native"));
        Path p = dir.resolve("p");
        Fs.write(p.resolve("project.jsonc"), """
                { "name": "mixed", "version": "1.0.0", "java": "21", "layout": "maven",
                  "kotlin": "2.2.20",
                  "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "2.2.20" },
                  "define": { "GREETING": "hi" }, "defineClass": "app.Config" }
                """);
        Fs.write(p.resolve("src/main/kotlin/app/Greeter.kt"), """
                package app
                internal fun secret() = 42
                class Greeter(val name: String) {
                    fun greet(): String = Config.GREETING + " " + Shout.loud(name) + " " + secret()
                }
                """);
        Fs.write(
                p.resolve("src/main/java/app/Shout.java"),
                "package app; public class Shout { public static String loud(String s) { return s.toUpperCase(); } }"
        );
        Fs.write(
                p.resolve("src/main/java/app/UsesKotlin.java"),
                "package app; public class UsesKotlin { public static String run() { return new "
                        + "Greeter(\"jpm\").greet(); } }"
        );
        Fs.write(p.resolve("src/main/resources/app.txt"), "resource");
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        Project.Module m = project.modules.getFirst();
        Path jar = b.jar(m);
        try (JarFile jf = new JarFile(jar.toFile())) {
            Set<String> names = jf.stream().map(ZipEntry::getName).collect(Collectors.toSet());
            assertTrue(
                    names.containsAll(Set.of(
                            "app/Greeter.class",
                            "app/GreeterKt.class",
                            "app/Shout.class",
                            "app/UsesKotlin.class",
                            "app/Config.class",
                            "META-INF/mixed.kotlin_module",
                            "app.txt"
                    )),
                    names.toString()
            );
        }
        try (URLClassLoader cl =
                new URLClassLoader(b.runtimeClasspath(m).stream().map(KotlinTest::url).toArray(URL[]::new), null)) {
            assertEquals("hi JPM 42", cl.loadClass("app.UsesKotlin").getMethod("run").invoke(null));
        }
        assertFalse(new Builder(project, b.graph, r, Env.Mode.PRODUCTION).compileMain(m));

        Fs.write(
                p.resolve("src/test/kotlin/app/SecretCheck.kt"),
                "package app\nobject SecretCheck { fun value() = secret() }\n"
        );
        Fs.write(
                p.resolve("project.jsonc"),
                Fs.read(p.resolve("project.jsonc")).replace(
                        "\"defineClass\"",
                        "\"test\": { \"org.junit.jupiter:junit-jupiter\": \"5.11.4\" }, \"defineClass\""
                )
        );
        Project again = Project.load(p);
        Builder b2 = new Builder(again, Install.run(again, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        assertTrue(b2.compileTests(again.modules.getFirst()));
        assertTrue(
                Files.isRegularFile(Builder.testClassesDir(again.modules.getFirst()).resolve("app/SecretCheck.class"))
        );
    }

    /**
     * A module that mixes Kotlin and Java and uses another module: after every edit the classes are those of a clean
     * build, and the classes of files the edit does not affect were not written again.
     */
    private static void compilesKotlinIncrementally(Path dir) throws Exception {
        Path p = dir.resolve("p");
        Fs.write(p.resolve("project.jsonc"), """
                { "name": "ws", "version": "1.0.0", "java": "21", "kotlin": "2.2.20", "workspace": ["lib", "app"] }
                """);
        Fs.write(p.resolve("lib/project.jsonc"), """
                { "name": "lib", "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "2.2.20" } }
                """);
        Fs.write(p.resolve("app/project.jsonc"), """
                { "name": "app", "runtime": { "workspace:lib": "*", "org.jetbrains.kotlin:kotlin-stdlib": "2.2.20" } }
                """);
        Fs.write(p.resolve("lib/src/lib/Lib.kt"), "package lib\nclass Lib { fun n() = 1 }\n");
        Path src = p.resolve("app/src/app");
        Fs.write(src.resolve("Top.kt"), "package app\nconst val X = 1\nfun top() = X + 1\n");
        Fs.write(src.resolve("UsesTop.kt"), "package app\nclass UsesTop { fun x() = X }\n");
        Fs.write(src.resolve("UsesJava.kt"), "package app\nclass UsesJava { fun j() = J.twice(2) }\n");
        Fs.write(src.resolve("UsesLib.kt"), "package app\nclass UsesLib { fun l() = lib.Lib().n() }\n");
        Fs.write(src.resolve("Alone.kt"), "package app\nclass Alone { fun a() = 3 }\n");
        Fs.write(
                src.resolve("J.java"),
                "package app; public class J { public static int twice(int i) { return i * 2; } }\n"
        );
        Fs.write(src.resolve("K.java"), "package app; public class K { int x() { return TopKt.X; } }\n");
        assertEquals(Set.of("TopKt", "UsesTop", "UsesJava", "UsesLib", "Alone", "J", "K"), rebuild(p));
        assertEquals(Set.of(), rebuild(p));

        Fs.write(
                src.resolve("J.java"),
                "package app; public class J { public static int twice(int i) { return i + i; } }\n"
        );
        assertEquals(Set.of("J"), rebuild(p), "the body of a Java method");
        Fs.write(
                src.resolve("J.java"),
                "package app; public class J { public static long twice(int i) { return i + i; } }\n"
        );
        assertEquals(Set.of("J", "UsesJava"), rebuild(p), "the signature of a Java method");
        Fs.write(src.resolve("Top.kt"), "package app\nconst val X = 2\nfun top() = X + 1\n");
        assertEquals(Set.of("TopKt", "UsesTop", "K"), rebuild(p), "a Kotlin constant");
        Fs.write(src.resolve("Alone.kt"), "package app\nclass Alone { fun a() = nope }\n");
        Logs.quietly(() -> assertThrows(JpmException.class, () -> builds(p)));
        Fs.write(src.resolve("Alone.kt"), "package app\nclass Alone { fun a() = 4 }\n");
        assertEquals(Set.of("Alone"), rebuild(p), "a fixed error");
        Fs.write(p.resolve("lib/src/lib/Lib.kt"), "package lib\nclass Lib { fun n() = 1L }\n");
        Set<String> afterLib = rebuild(p);
        assertTrue(afterLib.contains("UsesLib"), afterLib.toString());
        assertFalse(afterLib.contains("Alone"), afterLib.toString());
        Fs.deleteTree(src.resolve("Alone.kt"));
        Fs.write(src.resolve("Alone.java"), "package app; public class Alone { public int a() { return 5; } }\n");
        assertEquals(Set.of("Alone"), rebuild(p), "a Kotlin class that became a Java class");
        Fs.deleteTree(src.resolve("UsesTop.kt"));
        assertEquals(Set.of(), rebuild(p), "a deleted file");
    }

    private static Path builds(Path p) {
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        b.compileMain(project.module("app"));
        return Builder.classesDir(project.module("app"));
    }

    /**
     * Builds and returns the classes of the app module that were written, after comparing it with a clean build.
     */
    private static Set<String> rebuild(Path p) throws IOException {
        Project.Module app = Project.load(p).module("app");
        Path classes = Builder.classesDir(app), kotlin = app.cacheDir().resolve("kotlin-classes");
        for (Path f : Fs.files(classes, null)) touch(f);
        for (Path f : Fs.files(kotlin, null)) touch(f);
        builds(p);
        Set<String> fromKotlin =
                Fs.files(kotlin, ".class").stream().map(f -> f.getFileName().toString()).collect(Collectors.toSet());
        Set<String> written =
                Stream.concat(
                        Fs.files(kotlin, ".class").stream(),
                        Fs.files(classes, ".class")
                                .stream()
                                .filter(f -> !fromKotlin.contains(f.getFileName().toString()))
                )
                        .filter(f -> f.toFile().lastModified() != 0)
                        .map(f -> f.getFileName().toString().replace(".class", ""))
                        .collect(Collectors.toSet());
        Path clean = p.resolveSibling("clean");
        Fs.deleteTree(clean);
        for (Path f : Fs.files(p, null)) {
            String name = Fs.slash(p.relativize(f));
            if (name.contains(".cache/")) continue;
            Fs.mkdirs(clean.resolve(name).getParent());
            Files.copy(f, clean.resolve(name));
        }
        assertEquals(contents(builds(clean)), contents(classes));
        return written;
    }

    private static void touch(Path f) {
        assertTrue(f.toFile().setLastModified(0));
    }

    private static Map<String, String> contents(Path root) {
        return Fs.files(root, null).stream().collect(Collectors.toMap(f -> Fs.slash(root.relativize(f)), Hash::sha256));
    }

    /**
     * A module with expect and actual declarations and a library from Maven Central, built for every target that needs no
     * compiler of its own. The programs and the tests run when there is a Node.js.
     */
    private static void buildsForSeveralTargets(Path dir, String version) {
        Path p = dir.resolve("p");
        Fs.write(
                p.resolve("project.jsonc"),
                """
                        { "name": "both", "version": "1.0.0", "group": "com.example", "java": "21", "main": "app.MainKt",
                          "kotlin": { "version": "VERSION", "targets": { "jvm": {}, "js": {}, "wasmJs": {}, "wasmWasi": {} } },
                          "define": { "GREETING": "hi" },
                          "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "VERSION", "org.jetbrains.kotlinx:kotlinx-coroutines-core": "1.9.0" } }
                        """.replace(
                        "VERSION",
                        version
                )
        );
        Fs.write(p.resolve("src/Greeting.kt"), """
                package app
                expect fun platform(): String
                suspend fun greeting(): String { kotlinx.coroutines.delay(1); return "hello from " + platform() }
                """);
        Fs.write(
                p.resolve("src-jvm/Name.java"),
                "package app; class Name { static String get() { return \"Java\"; } }"
        );
        Fs.write(p.resolve("src-jvm/Main.kt"), """
                package app
                actual fun platform() = Name.get()
                fun main() = kotlinx.coroutines.runBlocking { println(greeting()) }
                """);
        Fs.write(p.resolve("src-js/Main.kt"), """
                package app
                import kotlinx.coroutines.*
                actual fun platform() = "JavaScript"
                fun main() { MainScope().launch { println(greeting()) } }
                """);
        Fs.write(p.resolve("src-wasm/Main.kt"), """
                package app
                actual fun platform() = "WebAssembly"
                fun main() { println("hello from " + platform()) }
                """);
        Fs.write(p.resolve("test/GreetingTest.kt"), """
                package app
                import kotlin.test.*
                class GreetingTest {
                    @Test fun hasAPlatform() { assertTrue(platform().isNotEmpty()) }
                    @Test fun fails() { assertEquals("nothing", platform()) }
                }
                """);
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        Project.Module m = project.modules.getFirst();
        b.compileMain(m);
        Exec.Result jvm = Exec.capture(
                p,
                List.of(b.jdk(m.manifest).java(), "-cp", Compiler.join(b.runtimeClasspath(m)), "app.MainKt")
        );
        assertEquals("hello from Java", jvm.out().strip(), jvm.err());
        assertPublishable(b, m);
        b.buildTargets(m, false);
        Path program = p.resolve("dist/both-js/both.mjs");
        assertTrue(Files.isRegularFile(program));
        assertTrue(Files.isRegularFile(p.resolve("dist/both-js/both.mjs.map")));
        Path node = Exec.which("node");
        if (node == null) return;
        Exec.Result js = Exec.capture(p, List.of(node.toString(), program.toString()));
        assertEquals("hello from JavaScript", js.out().strip(), js.err());
        for (String t : List.of("wasmJs", "wasmWasi")) {
            Path wasm = p.resolve("dist/both-" + t + "/both.mjs");
            Exec.Result web = Exec.capture(
                    p,
                    List.of(node.toString(), "--no-warnings", "--experimental-wasm-exnref", wasm.toString())
            );
            assertEquals("hello from WebAssembly", web.out().strip(), web.err());
        }
        for (String t : List.of("js", "wasmJs", "wasmWasi")) assertTestsRun(b, m, t);
    }

    /**
     * The shared code compiles against what libraries declare for shared code, and only what targets have in common.
     */
    private static void assertPublishable(Builder b, Project.Module m) {
        KotlinLibrary library = b.kotlinLibrary(m);
        assertEquals(
                List.of("jvm", "js", "wasmJs", "wasmWasi"),
                library.targets().stream().map(KotlinLibrary.Target::name).toList()
        );
        assertNull(library.targets().getFirst().klib(), "the JVM has the module's jar");
        assertTrue(library.targets().stream().skip(1).allMatch(t -> Files.isRegularFile(t.klib())));
        assertEquals(
                List.of("commonMain", "wasmMain"),
                library.fragments().stream().map(KotlinLibrary.Fragment::name).toList()
        );
        KotlinLibrary.Fragment common = library.fragments().getFirst(), wasm = library.fragments().getLast();
        assertEquals(2, common.dependencies().size());
        assertEquals(List.of("commonMain"), wasm.refines());
        assertEquals(List.of(), wasm.dependencies(), "commonMain names them");
        for (KotlinLibrary.Fragment f : library.fragments())
            assertTrue(Files.isRegularFile(f.klib().resolve("default/linkdata/module")), f.name());
    }

    private static void assertTestsRun(Builder b, Project.Module m, String target) {
        Path program = b.targetTests(m, target);
        assertEquals(1, TestRunner.run(m, target, program, select("app.GreetingTest"), null), target);
        assertEquals(0, TestRunner.run(m, target, program, select("app.GreetingTest#hasAPlatform"), null), target);
        assertEquals(TestRunner.NO_MATCH, TestRunner.run(m, target, program, select("app.Other"), null), target);
    }

    private static TestRunner.Selection select(String filter) {
        return new TestRunner.Selection(List.of(filter), List.of(), List.of());
    }

    /**
     * A program with a library that has bindings to C, compiled by Kotlin/Native on Linux.
     */
    private static void buildsNativePrograms(Path p) {
        if (!System.getProperty("os.name").equals("Linux") || !System.getProperty("os.arch").equals("amd64")) return;
        Fs.write(p.resolve("project.jsonc"), """
                { "name": "tool", "version": "1.0.0",
                  "kotlin": { "version": "2.4.20", "targets": { "linuxX64": { "main": "app.main" }, "linuxArm64": {} } },
                  "runtime": { "org.jetbrains.kotlinx:atomicfu": "0.26.1" } }
                """);
        Fs.write(p.resolve("src-native/Main.kt"), """
                package app
                expect fun platform(): String
                fun main() { println("hello from " + platform()) }
                """);
        Fs.write(p.resolve("src-native/adder.def"), "headers = adder.h\npackage = adder\n");
        Fs.write(p.resolve("src-native/adder.h"), "static inline int add_it(int a, int b) { return a + b; }\n");
        Fs.write(p.resolve("src-linuxX64/P.kt"), """
                package app
                @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
                actual fun platform() = "x" + adder.add_it(60, 4)
                """);
        Fs.write(p.resolve("src-linuxArm64/P.kt"), "package app\nactual fun platform() = \"arm64\"\n");
        Fs.write(p.resolve("test/GreetingTest.kt"), """
                package app
                import kotlin.test.*
                class GreetingTest {
                    @Test fun hasAPlatform() { assertTrue(platform().isNotEmpty()) }
                    @Test fun fails() { assertEquals("nothing", platform()) }
                }
                """);
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        assertTrue(b.graph.targets.get("linuxX64")
                .pkgs.containsKey("org.jetbrains.kotlinx:atomicfu-linuxx64:cinterop-interop"));
        Project.Module m = project.modules.getFirst();
        b.buildTargets(m, false);
        KotlinLibrary library = b.kotlinLibrary(m);
        assertEquals(
                List.of("commonMain", "nativeMain"),
                library.fragments().stream().map(KotlinLibrary.Fragment::name).toList()
        );
        assertNull(library.fragments().getFirst().klib(), "there is no code for every target");
        for (KotlinLibrary.Target t : library.targets())
            assertTrue(Files.isRegularFile(t.bindings().get("adder")), t.name() + ": " + t.bindings());
        assertTrue(Files.isRegularFile(library.fragments().getLast().klib().resolve("default/linkdata/module")));
        Exec.Result out = Exec.capture(p, List.of(p.resolve("dist/tool-linuxX64/tool").toString()));
        assertEquals("hello from x64", out.out().strip(), out.err());
        assertTrue(Files.isRegularFile(p.resolve("dist/tool-linuxArm64/tool.klib")));
        assertTrue(Files.isRegularFile(p.resolve("dist/tool-linuxArm64/tool-cinterop-adder.klib")));
        assertTestsRun(b, m, "linuxX64");
    }

    private static URL url(Path p) {
        try {
            return p.toUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void wrongKotlinSettingsSayWhatIsExpected() {
        JpmException notAVersion = assertThrows(
                JpmException.class,
                () -> Manifest.parse(Path.of("project.jsonc"), "{ \"name\": \"p\", \"kotlin\": 2 }")
        );
        assertEquals(
                "kotlin must be a Kotlin version or {\"version\": ..., \"plugins\": [...], \"args\": [...]}",
                notAVersion.getMessage()
        );
        JpmException plugin = assertThrows(JpmException.class, () -> Manifest.parse(
                Path.of("project.jsonc"),
                "{ \"name\": \"p\", \"kotlin\": { \"version\": \"2.2.20\", \"plugins\": [\"nope\"] } }"
        ));
        assertTrue(
                plugin.getMessage().startsWith(
                        "kotlin.plugins: \"nope\" is neither group:artifact[:version] nor one of Kotlin's own: "
                ),
                plugin.getMessage()
        );
    }

    private static void kotlinOnlyModuleWithDefines(Path dir) {
        Path p = dir.resolve("p");
        Fs.write(p.resolve("project.jsonc"), """
                { "name": "kt", "version": "2.0.0", "java": "21", "kotlin": "2.2.20", "main": "app.MainKt",
                  "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "2.2.20" },
                  "define": { "GREETING": "hi" }, "defineClass": "app.Config" }
                """);
        Fs.write(
                p.resolve("src/app/Main.kt"),
                "package app\nfun main() { println(Config.GREETING + \" \" + Config.VERSION) }\n"
        );
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        Project.Module m = project.modules.getFirst();
        b.compileMain(m);
        assertTrue(Files.exists(Builder.classesDir(m).resolve("app/Config.class")));
        assertFalse(
                Files.exists(m.cacheDir().resolve("generated/app/Config.java")),
                "no Java source for a Kotlin-only module"
        );
        Exec.Result run = Exec.capture(
                p,
                List.of(b.jdk(m.manifest).java(), "-cp", Compiler.join(b.runtimeClasspath(m)), "app.MainKt")
        );
        assertEquals("hi 2.0.0", run.out().strip(), run.err());
    }
}
