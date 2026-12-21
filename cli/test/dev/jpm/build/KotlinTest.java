package dev.jpm.build;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
        assertEquals(List.of("org.jetbrains.kotlin:kotlin-assignment-compiler-plugin-embeddable:2.4.10",
                "com.example:my-plugin:2.4.10", "com.example:pinned:1.0"), full.kotlin.pluginCoordinates());
        assertEquals(List.of(dir.resolve("src/main/java"), dir.resolve("src/main/kotlin")), full.sourceDirs(dir));
        assertEquals(List.of(dir.resolve("src/test/java"), dir.resolve("src/test/kotlin")), full.testSourceDirs(dir));
        assertEquals(List.of(dir.resolve("src")), plain.sourceDirs(dir));

        assertNull(parse(dir, "{ \"name\": \"a\" }").kotlin);
        assertThrows(JpmException.class, () -> parse(dir, "{ \"name\": \"a\", \"kotlin\": \"2.+\" }"));
        assertThrows(JpmException.class, () -> parse(dir, "{ \"name\": \"a\", \"kotlin\": { \"version\": \"2.2.20\", \"plugin\": [] } }"));
        JpmException e = assertThrows(JpmException.class,
                () -> parse(dir, "{ \"name\": \"a\", \"kotlin\": { \"version\": \"2.2.20\", \"plugins\": [\"assigment\"] } }"));
        assertTrue(e.getMessage().contains("sam-with-receiver"), e.getMessage());
    }

    @Test
    void workspaceModulesInheritKotlin(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"workspace\": [\"a\", \"b\"],"
                + " \"kotlin\": \"2.4.10\", \"testJvmArgs\": [\"-Xmx1g\"] }");
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"a\" }");
        Fs.write(dir.resolve("b/project.jsonc"), "{ \"name\": \"b\", \"kotlin\": \"2.2.20\", \"testJvmArgs\": [\"-ea\"] }");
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
        Builder b = new Builder(project, Install.run(project, r, new Install.Options(false, true, Set.of(), true)), r, Env.Mode.PRODUCTION);
        JpmException e = assertThrows(JpmException.class, () -> b.compileMain(project.modules.get(0)));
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
            buildsForTheJvmAndJavaScript(dir.resolve("js-" + version), version);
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
        Fs.write(p.resolve("src/main/java/app/Shout.java"),
                "package app; public class Shout { public static String loud(String s) { return s.toUpperCase(); } }");
        Fs.write(p.resolve("src/main/java/app/UsesKotlin.java"),
                "package app; public class UsesKotlin { public static String run() { return new Greeter(\"jpm\").greet(); } }");
        Fs.write(p.resolve("src/main/resources/app.txt"), "resource");
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        Project.Module m = project.modules.get(0);
        Path jar = b.jar(m);
        try (JarFile jf = new JarFile(jar.toFile())) {
            Set<String> names = jf.stream().map(java.util.zip.ZipEntry::getName).collect(Collectors.toSet());
            assertTrue(names.containsAll(Set.of("app/Greeter.class", "app/GreeterKt.class", "app/Shout.class", "app/UsesKotlin.class",
                    "app/Config.class", "META-INF/mixed.kotlin_module", "app.txt")), names.toString());
        }
        try (URLClassLoader cl = new URLClassLoader(b.runtimeClasspath(m).stream().map(KotlinTest::url).toArray(java.net.URL[]::new), null)) {
            assertEquals("hi JPM 42", cl.loadClass("app.UsesKotlin").getMethod("run").invoke(null));
        }
        Path stamp = m.cacheDir().resolve("kotlin-classes.key");
        long before = Files.getLastModifiedTime(stamp).toMillis();
        assertFalse(new Builder(project, b.graph, r, Env.Mode.PRODUCTION).compileMain(m));
        assertEquals(before, Files.getLastModifiedTime(stamp).toMillis());

        Fs.write(p.resolve("src/test/kotlin/app/SecretCheck.kt"), "package app\nobject SecretCheck { fun value() = secret() }\n");
        Fs.write(p.resolve("project.jsonc"), Fs.read(p.resolve("project.jsonc")).replace("\"defineClass\"",
                "\"test\": { \"org.junit.jupiter:junit-jupiter\": \"5.11.4\" }, \"defineClass\""));
        Project again = Project.load(p);
        Builder b2 = new Builder(again, Install.run(again, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        assertTrue(b2.compileTests(again.modules.get(0)));
        assertTrue(Files.isRegularFile(Builder.testClassesDir(again.modules.get(0)).resolve("app/SecretCheck.class")));
    }

    /**
     * A change to one Kotlin file recompiles that file and the files that use its classes, not the module; a file
     * with top-level functions rebuilds the module, since kotlinc lists those in the module's .kotlin_module.
     */
    private static void compilesKotlinIncrementally(Path dir) throws Exception {
        Path p = dir.resolve("p");
        Fs.write(p.resolve("project.jsonc"), """
                { "name": "inc", "version": "1.0.0", "java": "21", "kotlin": "2.2.20",
                  "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "2.2.20" } }
                """);
        Fs.write(p.resolve("src/app/A.kt"), "package app\nclass A { fun a() = 1 }\n");
        Fs.write(p.resolve("src/app/B.kt"), "package app\nclass B { fun b() = A().a() + 1 }\n");
        Fs.write(p.resolve("src/app/C.kt"), "package app\nclass C { fun c() = 3 }\n");
        Fs.write(p.resolve("src/app/Top.kt"), "package app\nfun top() = C().c()\n");
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        Project.Module m = project.modules.get(0);
        assertTrue(b.compileMain(m));
        Path kt = m.cacheDir().resolve("kotlin-classes");
        java.util.function.Function<String, Long> time = c -> {
            try {
                return Files.getLastModifiedTime(kt.resolve("app/" + c + ".class")).toMillis();
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        long a = time.apply("A"), bb = time.apply("B"), c = time.apply("C"), top = time.apply("TopKt");
        Thread.sleep(1100);
        Fs.write(p.resolve("src/app/A.kt"), "package app\nclass A { fun a() = 2 }\n");
        assertTrue(new Builder(project, b.graph, r, Env.Mode.PRODUCTION).compileMain(m));
        assertNotEquals(a, time.apply("A"));
        assertNotEquals(bb, time.apply("B"));
        assertEquals(c, time.apply("C"));
        assertEquals(top, time.apply("TopKt"));
        assertTrue(Files.isRegularFile(kt.resolve("META-INF/inc.kotlin_module")));
        try (URLClassLoader cl = new URLClassLoader(b.runtimeClasspath(m).stream().map(KotlinTest::url).toArray(java.net.URL[]::new), null)) {
            Class<?> bc = cl.loadClass("app.B");
            assertEquals(3, bc.getMethod("b").invoke(bc.getConstructor().newInstance()));
        }
        Thread.sleep(1100);
        Fs.write(p.resolve("src/app/Top.kt"), "package app\nfun top() = C().c() + 1\n");
        assertTrue(new Builder(project, b.graph, r, Env.Mode.PRODUCTION).compileMain(m));
        assertNotEquals(c, time.apply("C"));
        assertTrue(Fs.read(kt.resolve("META-INF/inc.kotlin_module")).contains("TopKt"));
    }

    /**
     * A module with expect and actual declarations and a library from Maven Central, built for both targets. The program
     * for JavaScript runs when there is a Node.js.
     */
    private static void buildsForTheJvmAndJavaScript(Path dir, String version) throws Exception {
        Path p = dir.resolve("p");
        Fs.write(p.resolve("project.jsonc"), """
                { "name": "both", "version": "1.0.0", "group": "com.example", "java": "21", "main": "app.MainKt",
                  "kotlin": { "version": "VERSION", "targets": { "jvm": {}, "js": {} } },
                  "define": { "GREETING": "hi" },
                  "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "VERSION", "org.jetbrains.kotlinx:kotlinx-coroutines-core": "1.8.1" } }
                """.replace("VERSION", version));
        Fs.write(p.resolve("src/Greeting.kt"), """
                package app
                expect fun platform(): String
                suspend fun greeting(): String { kotlinx.coroutines.delay(1); return "hello from " + platform() }
                """);
        Fs.write(p.resolve("src-jvm/Name.java"), "package app; class Name { static String get() { return \"Java\"; } }");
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
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        Project.Module m = project.modules.get(0);
        b.compileMain(m);
        Exec.Result jvm = Exec.capture(p, List.of(b.jdk(m.manifest).java(), "-cp", Compiler.join(b.runtimeClasspath(m)), "app.MainKt"));
        assertEquals("hello from Java", jvm.out().strip(), jvm.err());
        b.buildTargets(m);
        Path program = p.resolve("dist/both-js/both.mjs");
        assertTrue(Files.isRegularFile(program));
        assertTrue(Files.isRegularFile(p.resolve("dist/both-js/both.mjs.map")));
        Path node = Exec.which("node");
        if (node == null) return;
        Exec.Result js = Exec.capture(p, List.of(node.toString(), program.toString()));
        assertEquals("hello from JavaScript", js.out().strip(), js.err());
    }

    private static java.net.URL url(Path p) {
        try {
            return p.toUri().toURL();
        } catch (java.net.MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void wrongKotlinSettingsSayWhatIsExpected() {
        JpmException notAVersion = assertThrows(JpmException.class, () -> dev.jpm.Manifest.parse(Path.of("project.jsonc"),
                "{ \"name\": \"p\", \"kotlin\": 2 }"));
        assertEquals("kotlin must be a Kotlin version or {\"version\": ..., \"plugins\": [...], \"args\": [...]}", notAVersion.getMessage());
        JpmException plugin = assertThrows(JpmException.class, () -> dev.jpm.Manifest.parse(Path.of("project.jsonc"),
                "{ \"name\": \"p\", \"kotlin\": { \"version\": \"2.2.20\", \"plugins\": [\"nope\"] } }"));
        assertTrue(plugin.getMessage().startsWith("kotlin.plugins: \"nope\" is neither group:artifact[:version] nor one of Kotlin's own: "),
                plugin.getMessage());
    }

    @Test
    void kotlinOnlyModulesGetTheirDefinesAsKotlin() {
        String src = Defines.kotlinSource("app.Config", List.of(new Defines.Value("GREETING", dev.jpm.Manifest.DefineType.STRING, "hi $you \"x\""),
                new Defines.Value("RETRIES", dev.jpm.Manifest.DefineType.INT, 3)), "app", "1.0.0");
        assertEquals("""
                package app

                object Config {
                    const val NAME: String = "app"
                    const val VERSION: String = "1.0.0"
                    const val GREETING: String = "hi \\$you \\"x\\""
                    const val RETRIES: Int = 3
                }
                """, src);
    }

    private static void kotlinOnlyModuleWithDefines(Path dir) throws Exception {
        Path p = dir.resolve("p");
        Fs.write(p.resolve("project.jsonc"), """
                { "name": "kt", "version": "2.0.0", "java": "21", "kotlin": "2.2.20", "main": "app.MainKt",
                  "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "2.2.20" },
                  "define": { "GREETING": "hi" }, "defineClass": "app.Config" }
                """);
        Fs.write(p.resolve("src/app/Main.kt"), "package app\nfun main() { println(Config.GREETING + \" \" + Config.VERSION) }\n");
        Project project = Project.load(p);
        MavenRepo r = new MavenRepo(List.of());
        Builder b = new Builder(project, Install.run(project, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
        Project.Module m = project.modules.get(0);
        b.compileMain(m);
        assertTrue(Files.exists(Builder.classesDir(m).resolve("app/Config.class")));
        assertFalse(Files.exists(m.cacheDir().resolve("generated/app/Config.java")), "no Java source for a Kotlin-only module");
        Exec.Result run = Exec.capture(p, List.of(b.jdk(m.manifest).java(), "-cp", Compiler.join(b.runtimeClasspath(m)), "app.MainKt"));
        assertEquals("hi 2.0.0", run.out().strip(), run.err());
    }
}
