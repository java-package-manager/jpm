package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.Lockfile;
import dev.jpm.testing.KotlinStubs;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Modules built for JavaScript, with a stub of Kotlin's compiler ({@link KotlinStubs}); {@link KotlinTest} runs the real
 * one.
 */
class KotlinJsTest {
    @TempDir
    Path dir;
    private TestRepo repo;

    @BeforeEach
    void kotlin() {
        repo = new TestRepo(dir.resolve("repo"));
        KotlinStubs.publish(repo);
    }

    private void manifest(String targets, String rest) {
        Fs.write(
                dir.resolve("p/project.jsonc"),
                "{ \"name\": \"hello\", \"version\": \"1.0.0\", \"repositories\": [\"" + repo.uri()
                        + "\"], \"kotlin\": { \"version\": \"" + KotlinStubs.VERSION + "\", \"targets\": " + targets
                        + " }" + rest + " }"
        );
    }

    private static final String STDLIB = "\"org.jetbrains.kotlin:kotlin-stdlib\": \"" + KotlinStubs.VERSION + "\"";

    private Path file(String path, String text) {
        Path f = dir.resolve("p").resolve(path);
        Fs.write(f, text);
        return f;
    }

    private Builder builder() {
        Project p = Project.load(dir.resolve("p"));
        MavenRepo r = new MavenRepo(p.root.repositories);
        return new Builder(p, Install.run(p, r, Install.Options.normal()), r, Env.Mode.PRODUCTION);
    }

    private void build() {
        Builder b = builder();
        for (Project.Module m : b.project.buildOrder()) b.forModule(m).buildTargets(m, false);
    }

    private String program() {
        return Fs.read(dir.resolve("p/dist/hello-js/hello.mjs"));
    }

    private long time(String path) throws Exception {
        return Files.getLastModifiedTime(dir.resolve("p").resolve(path)).toMillis();
    }

    @Test
    void linksTheModuleWithItsLibraries() throws Exception {
        KotlinStubs.library(repo, "g:deep:1.0").publish();
        KotlinStubs.library(repo, "g:lib:1.0", "g:deep:1.0").publish();
        manifest(
                "{ \"js\": { \"runtime\": { \"g:lib\": \"1.0\" } } }",
                ", \"group\": \"com.example\", \"filter\": [\"*.txt\"],"
                        + " \"runtime\": { " + STDLIB + " }, \"define\": { \"GREETING\": \"hi\" }"
        );
        file("src/Common.kt", "// shared\n");
        file("src-js/Main.kt", "// main\n");
        file("src/assets/v.txt", "${VERSION}");
        file("src/assets/both.html", "shared");
        file("src-js/assets/both.html", "js");
        build();
        String js = program();
        assertTrue(js.contains("// module com.example:hello\n"), js);
        assertTrue(js.contains("// common Common.kt\n// shared\n"), js);
        assertTrue(js.contains("// js Main.kt\n// main\n"), js);
        assertTrue(js.contains("GREETING: String = \"hi\""), "the generated class is Kotlin, for every target: " + js);
        for (String lib : new String[]{"kotlin-stdlib-js-2.5.0", "lib-js-1.0", "deep-js-1.0"})
            assertTrue(js.contains("// uses " + lib + ".klib"), js);
        assertEquals("1.0.0", Fs.read(dir.resolve("p/dist/hello-js/v.txt")));
        assertEquals("js", Fs.read(dir.resolve("p/dist/hello-js/both.html")));
        assertTrue(Files.isRegularFile(dir.resolve("p/dist/hello-js/hello.mjs.map")));

        long klib = time(".cache/build/hello/js/klib/hello.klib"),
                linked = time(".cache/build/hello/js/linked/hello.mjs");
        Thread.sleep(20);
        build();
        assertEquals(klib, time(".cache/build/hello/js/klib/hello.klib"), "nothing changed, so nothing is compiled");
        assertEquals(linked, time(".cache/build/hello/js/linked/hello.mjs"));

        file("src-js/Main.kt", "// changed\n");
        Fs.deleteTree(dir.resolve("p/src-js/assets"));
        Fs.deleteTree(dir.resolve("p/src/assets/v.txt"));
        build();
        assertTrue(program().contains("// changed\n"));
        assertEquals("shared", Fs.read(dir.resolve("p/dist/hello-js/both.html")));
        assertFalse(Files.exists(dir.resolve("p/dist/hello-js/v.txt")));

        file("src-js/Main.kt", "BROKEN\n");
        JpmException e = assertThrows(JpmException.class, this::build);
        assertEquals("hello: Kotlin compilation for js failed", e.getMessage());
        file("src-js/Main.kt", "// changed\n");
        build();
    }

    @Test
    void theLockHasASectionForTheTarget() {
        KotlinStubs.library(repo, "g:lib:1.0").publish();
        repo.publish("g:jvm-only:1.0");
        manifest(
                "{ \"jvm\": { \"runtime\": { \"g:jvm-only\": \"1.0\" } }, \"js\": {} }",
                ", \"runtime\": { " + STDLIB + ", \"g:lib\": \"1.0\" }"
        );
        Graph g = builder().graph;
        assertEquals(
                Set.of("g:jvm-only", "g:lib", "org.jetbrains.kotlin:kotlin-stdlib", "workspace:hello"),
                g.pkgs.keySet()
        );
        Graph js = g.targets.get("js");
        assertEquals(
                Set.of(
                        "g:lib",
                        "g:lib-js",
                        "org.jetbrains.kotlin:kotlin-stdlib",
                        "org.jetbrains.kotlin:kotlin-stdlib-js",
                        "workspace:hello"
                ),
                js.pkgs.keySet()
        );
        assertFalse(js.get("g:lib").hasJar);
        assertEquals("klib", js.get("g:lib-js").type);

        Path file = dir.resolve("p/project.lock");
        String lock = Fs.read(file);
        assertTrue(lock.contains("\"targets\": {\n    \"js\": { \"packages\": {"), lock);
        assertEquals(lock, Lockfile.read(file).render());
        Project p = Project.load(dir.resolve("p"));
        Graph again =
                Install.run(p, new MavenRepo(p.root.repositories), new Install.Options(true, false, Set.of(), true));
        assertEquals(js.pkgs.keySet(), again.targets.get("js").pkgs.keySet());

        Fs.write(file, lock.replace(js.get("g:lib-js").sha256, "0".repeat(64)));
        assertTrue(assertThrows(JpmException.class, this::builder)
                .getMessage()
                .startsWith("Checksum mismatch for g:lib-js 1.0"));
        Fs.write(file, lock);

        manifest("{ \"jvm\": {} }", ", \"runtime\": { " + STDLIB + " }");
        builder();
        assertFalse(Fs.read(file).contains("targets"), "a module for the JVM alone has the lockfile it always had");
    }

    @Test
    void aLibraryWithoutTheTargetIsRefused() {
        repo.publish("g:jvm-only:1.0");
        manifest("{ \"js\": {} }", ", \"runtime\": { " + STDLIB + ", \"g:jvm-only\": \"1.0\" }");
        JpmException e = assertThrows(JpmException.class, this::builder);
        assertEquals("g:jvm-only 1.0 is not published for the Kotlin target js", e.getMessage());
        assertTrue(e.hint().contains("kotlin.targets.jvm.runtime"), e.hint());
    }

    @Test
    void oldLibrariesWithOnlySharedDeclarationsAddNothing() {
        repo.publish("org.jetbrains.kotlin:kotlin-stdlib-common:1.8.22");
        KotlinStubs.library(repo, "g:old:1.0", "org.jetbrains.kotlin:kotlin-stdlib-common:1.8.22").publish();
        manifest("{ \"js\": {} }", ", \"runtime\": { " + STDLIB + ", \"g:old\": \"1.0\" }");
        file("src/A.kt", "// a\n");
        build();
        assertFalse(program().contains("stdlib-common"), program());
    }

    @Test
    void webAssemblyIsBuiltLikeJavaScript() {
        KotlinStubs.library(repo, "g:lib:1.0").publish();
        manifest("{ \"js\": {}, \"wasmJs\": {} }", ", \"runtime\": { " + STDLIB + ", \"g:lib\": \"1.0\" }");
        file("src/Common.kt", "// shared\n");
        file("src-wasm/Both.kt", "// both\n");
        file("src-wasmJs/Main.kt", "// main\n");
        build();
        String js = Fs.read(dir.resolve("p/dist/hello-wasmJs/hello.mjs"));
        for (String part : new String[]{
            "// uses lib-wasm-js-1.0.klib",
            "// common Common.kt\n// shared",
            "// wasm Both.kt\n// both",
            "// wasmJs Main.kt\n// main"})
            assertTrue(js.contains(part), js);
        assertTrue(Files.exists(dir.resolve("p/dist/hello-wasmJs/hello.wasm")));
        assertFalse(program().contains("// both"));
    }

    @Test
    void testsRunOnNode() {
        assumeTrue(Exec.which("node") != null, "there is no Node.js");
        KotlinStubs.library(repo, "g:only-tests:1.0").publish();
        manifest("{ \"js\": { \"test\": { \"g:only-tests\": \"1.0\" } } }", ", \"runtime\": { " + STDLIB + " }");
        file("src/Common.kt", "// shared\n");
        file("test/Shared.kt", """
                describe('app', () => { describe('GreetingTest', () => {
                  it('greets', () => { console.log('printed'); });
                  it('waits', () => new Promise((done) => setTimeout(done, 5)));
                  it('fails', () => { throw new Error("it's [not] | right\\nat all"); });
                  xit('later', () => { });
                }); });
                """);
        Builder b = builder();
        assertTrue(b.graph.targets.get("js").pkgs.containsKey("org.jetbrains.kotlin:kotlin-test-js"));
        Project.Module m = b.project.modules.getFirst();
        Path program = b.targetTests(m, "js"), reports = dir.resolve("reports");
        String js = Fs.read(program);
        for (String part : new String[]{
            "// uses hello.klib", "// uses only-tests-js-1.0.klib", "// common Shared.kt"
        })
            assertTrue(js.contains(part), js);
        assertEquals(1, TestRunner.run(m, "js", program, select(), reports));
        String xml = Fs.read(reports.resolve("TEST-js.xml"));
        assertTrue(xml.contains("tests=\"4\" skipped=\"1\" failures=\"1\""), xml);
        assertTrue(xml.contains("<testcase name=\"greets\" classname=\"app.GreetingTest\""), xml);
        assertTrue(xml.contains("message=\"it's [not] | right&#10;at all\""), xml);
        assertEquals(0, TestRunner.run(m, "js", program, select("app.GreetingTest#waits"), reports));
        assertTrue(Fs.read(reports.resolve("TEST-js.xml")).contains("tests=\"1\""));
        assertEquals(1, TestRunner.run(m, "js", program, select("app.*"), null));
        assertEquals(TestRunner.NO_MATCH, TestRunner.run(m, "js", program, select("app.Other"), null));
        assertFalse(Files.exists(dir.resolve("p/dist")), "tests leave no program behind");
        Fs.deleteTree(dir.resolve("p/test"));
        assertNull(builder().targetTests(m, "js"));
    }

    /**
     * The program has a try_table instruction, which Kotlin 2.5 compiles try to and Node.js 24 has behind a flag.
     */
    @Test
    void webAssemblyTestsMayUseTheNewExceptionHandling() throws IOException {
        assumeTrue(Exec.which("node") != null, "there is no Node.js");
        manifest("{ \"wasmWasi\": {} }", "");
        Project.Module m = Project.load(dir.resolve("p")).modules.getFirst();
        String types = "010401600000030201000503010001";
        String exports = "071b02066d656d6f727902000e7374617274556e697454657374730000";
        String code = "0a080106001f40000b0b";
        Files.write(dir.resolve("tests.wasm"), HexFormat.of().parseHex("0061736d01000000" + types + exports + code));
        assertEquals(0, TestRunner.run(m, "wasmWasi", dir.resolve("tests.mjs"), select(), null));
    }

    private static TestRunner.Selection select(String... filters) {
        return new TestRunner.Selection(List.of(filters), List.of(), List.of());
    }

    @Test
    void whatCannotBeCompiledSaysWhy() {
        manifest("{ \"js\": {} }", "");
        file("src/A.kt", "");
        assertEquals(
                "hello: the Kotlin standard library is not among the dependencies for js. Add "
                        + "\"org.jetbrains.kotlin:kotlin-stdlib\": \"2.5.0\""
                        + " to \"runtime\"",
                assertThrows(JpmException.class, this::build).getMessage()
        );

        manifest("{ \"js\": {} }", ", \"runtime\": { " + STDLIB + " }");
        Path java = file("src/app/J.java", "package app; class J { }");
        JpmException e = assertThrows(JpmException.class, this::build);
        assertEquals(
                "hello is built for js from src, but " + Path.of("src/app/J.java")
                        + " is Java, which only the JVM runs",
                e.getMessage()
        );
        assertEquals("write it in Kotlin", e.hint());
        manifest("{ \"js\": {}, \"jvm\": {} }", ", \"runtime\": { " + STDLIB + " }");
        assertEquals("move it to src-jvm", assertThrows(JpmException.class, this::build).hint());
        Fs.deleteTree(java);

        manifest("{ \"js\": {} }", ", \"runtime\": { " + STDLIB + " }");
        Builder b = builder();
        e = assertThrows(JpmException.class, () -> b.jar(b.project.modules.getFirst()));
        assertEquals("hello is not built for the JVM, only for js", e.getMessage());

        build();
        assertTrue(Files.exists(dir.resolve("p/dist/hello-js/hello.mjs")));
        Fs.deleteTree(dir.resolve("p/src"));
        build();
        assertFalse(Files.exists(dir.resolve("p/dist/hello-js")), "no program is left of a module without sources");
    }

    @Test
    void modulesAreLinkedWithTheModulesTheyDependOn() {
        Fs.write(
                dir.resolve("p/project.jsonc"),
                "{ \"name\": \"w\", \"version\": \"1.0.0\", \"workspace\": [\"core\", \"app\"], \"repositories\": [\""
                        + repo.uri() + "\"], \"kotlin\": \"" + KotlinStubs.VERSION + "\" }"
        );
        file(
                "core/project.jsonc",
                "{ \"name\": \"core\", \"kotlin\": { \"targets\": { \"js\": {}, \"jvm\": {} } }, \"runtime\": { "
                        + STDLIB + " } }"
        );
        file(
                "app/project.jsonc",
                "{ \"name\": \"hello\", \"kotlin\": { \"targets\": { \"js\": { \"args\": [\"-module-kind\", \"umd\"] } "
                        + "} },"
                        + " \"runtime\": { \"workspace:core\": \"*\" } }"
        );
        file("core/src/Core.kt", "// core\n");
        file("app/src/App.kt", "// app\n");
        build();
        String js = Fs.read(dir.resolve("p/app/dist/hello-js/hello.js"));
        assertTrue(js.contains("// uses core.klib\n") && js.contains("// uses kotlin-stdlib-js-2.5.0.klib\n"), js);
    }

    @Test
    void theJvmCompilesTheSharedSourcesToo() {
        manifest("{ \"js\": {}, \"jvm\": {} }", ", \"runtime\": { " + STDLIB + " }");
        file("src/Shared.kt", "class SharedKt { }\n");
        file("src-jvm/Main.kt", "class MainKt { }\n");
        file("src-jvm/Old.java", "class Old { }\n");
        file("src-js/Main.kt", "not for the JVM\n");
        Builder b = builder();
        Project.Module m = b.project.modules.getFirst();
        assertTrue(b.compileMain(m));
        for (String c : new String[]{"SharedKt", "MainKt", "Old"})
            assertTrue(Files.exists(Builder.classesDir(m).resolve(c + ".class")), c);
        file("src/Shared.kt", "class SharedKt { int changed; }\n");
        assertTrue(
                builder().compileMain(m),
                "a changed file is compiled with all others: kotlinc needs to know them for expect and actual"
        );
        assertFalse(builder().compileMain(m));
        file("src/a,b.kt", "");
        assertTrue(assertThrows(JpmException.class, () -> builder().compileMain(m))
                .getMessage()
                .contains("it has a comma in its path"));
    }
}
