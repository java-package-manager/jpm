package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.build.impl.Javacs;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link Builder#compileMain(java.util.Collection)}: several modules at a time, each after those it needs.
 */
class ParallelCompileTest {
    @TempDir
    Path tmp;

    private void module(String name, String uses) {
        Fs.write(
                tmp.resolve("p/" + name + "/project.jsonc"),
                "{ \"name\": \"" + name
                        + "\"" + (uses == null ? "" : ", \"runtime\": { \"workspace:" + uses + "\": \"*\" }") + " }"
        );
        source(name, uses == null ? "" : uses + "." + uses.toUpperCase() + " other;");
    }

    private void source(String name, String body) {
        Fs.write(
                tmp.resolve("p/" + name + "/src/" + name + "/" + name.toUpperCase() + ".java"),
                "package " + name + "; public class " + name.toUpperCase() + " { " + body + " }"
        );
    }

    private Builder builder() {
        System.setProperty("jpm.home", tmp.resolve("home").toString());
        Project p = Project.load(tmp.resolve("p"));
        MavenRepo repo = new MavenRepo(p.root.repositories);
        return new Builder(p, Install.run(p, repo, Install.Options.normal()), repo, Env.Mode.PRODUCTION);
    }

    private boolean compiled(Builder b, String module) {
        return Files.exists(
                Builder.classesDir(b.project.module(module)).resolve(module + "/" + module.toUpperCase() + ".class")
        );
    }

    @Test
    void compilesWhatTheModulesNeedFirstAndNothingElse() {
        Fs.write(
                tmp.resolve("p/project.jsonc"),
                "{ \"name\": \"w\", \"workspace\": [\"a\", \"b\", \"c\", \"d\", \"e\"] }"
        );
        module("a", null);
        module("b", "a");
        module("c", "a");
        module("d", "b");
        module("e", null);
        Builder b = builder();
        b.compileMain(List.of(b.project.module("d"), b.project.module("c")));
        for (String m : List.of("a", "b", "c", "d")) assertTrue(compiled(b, m), m);
        assertFalse(compiled(b, "e"));
        Builder again = builder();
        assertFalse(again.compileMain(again.project.module("d")), "all are up to date");
    }

    @Test
    void aModuleThatDoesNotCompileLeavesTheOthersCompiled() {
        Fs.write(tmp.resolve("p/project.jsonc"), "{ \"name\": \"w\", \"workspace\": [\"a\", \"b\", \"c\"] }");
        module("a", null);
        module("b", null);
        module("c", "a");
        source("a", "int x = \"\";");
        Builder b = builder();
        JpmException e = assertThrows(JpmException.class, () -> b.compileMain(b.project.modules));
        assertEquals("a: compilation failed", e.getMessage());
        assertTrue(compiled(b, "b"));
        assertFalse(compiled(b, "c"));
    }

    private void hook(String name, String hooks) {
        Fs.write(tmp.resolve("p/" + name + "/project.jsonc"), "{ \"name\": \"" + name + "\"" + hooks + " }");
    }

    @Test
    void modulesAreCompiledTogetherUpToTheNextHook() {
        Fs.write(
                tmp.resolve("p/project.jsonc"),
                "{ \"name\": \"w\", \"workspace\": [\"a\", \"b\", \"c\", \"d\", \"e\"] }"
        );
        for (String m : List.of("a", "b", "e")) hook(m, "");
        hook("c", ", \"hooks\": { \"prebuild:release\": \"true\" }");
        hook("d", ", \"hooks\": { \"postbuild\": \"true\" }");
        Project p = Project.load(tmp.resolve("p"));
        List<Project.Module> modules = List.of("a", "b", "c", "d", "e")
                .stream()
                .map(p::module)
                .toList();
        assertEquals(4, Scripts.untilHook(modules, 0, "build", null), "the hook after d");
        assertEquals(2, Scripts.untilHook(modules, 0, "build", "release"), "the hook before c");
        assertEquals(4, Scripts.untilHook(modules, 2, "build", "release"), "that one has run");
        assertEquals(5, Scripts.untilHook(modules, 4, "build", null));
        assertEquals(5, Scripts.untilHook(modules, 0, "test", null), "hooks of another command");
    }

    @Test
    void oneModuleAfterAnotherInTheSameCompiler() {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        try (Javacs javacs = new Javacs()) {
            for (String source : List.of("class A { }", "class A { int x = \"\"; }", "class A { int y; }")) {
                Fs.write(tmp.resolve("s/A.java"), source);
                List<String> printed = new ArrayList<>();
                Compiler.Request r =
                        new Compiler.Request(
                                "t",
                                jdk,
                                jdk.major(),
                                List.of(tmp.resolve("s")),
                                List.of(),
                                List.of(),
                                tmp.resolve("o/classes"),
                                tmp.resolve("o/state.json"),
                                List.of(),
                                "k"
                        )
                                .with(new Compiler.Runner(javacs::run, printed::add));
                if (source.contains("\"")) {
                    assertThrows(JpmException.class, () -> Compiler.compile(r));
                    assertTrue(printed.getFirst().contains("incompatible types"), printed.toString());
                } else {
                    assertTrue(Compiler.compile(r));
                    assertEquals(List.of(""), printed, "nothing of the module before");
                }
            }
            assertEquals(1, javacs.started());
        }
    }

    /**
     * The first build only notes that the compiler was used, the second records its classes, and later ones start from
     * them. One that cannot be read changes nothing.
     */
    @Test
    void compilersStartFromAnArchiveOfTheirClasses() throws IOException {
        System.setProperty("jpm.home", tmp.resolve("home").toString());
        Jdk jdk = Toolchain.require(JavaSpec.any());
        assumeTrue(jdk.major() >= 13 && Files.exists(jdk.home().resolve("lib/server/classes.jsa")));
        compileOnce(jdk, "class A { }");
        assertEquals(List.of(), archives());
        compileOnce(jdk, "class A { int a; }");
        Path archive = archives().getFirst();
        assertTrue(Files.size(archive) > 0);
        FileTime made = Files.getLastModifiedTime(archive);
        compileOnce(jdk, "class A { int b; }");
        assertEquals(made, Files.getLastModifiedTime(archive), "it is recorded once");
        Fs.write(archive, "not an archive");
        compileOnce(jdk, "class A { int c; }");
        assertEquals(List.of(archive), archives());
    }

    private List<Path> archives() {
        return Fs.files(tmp.resolve("home"), ".jsa");
    }

    private void compileOnce(Jdk jdk, String source) {
        Fs.write(tmp.resolve("s/A.java"), source);
        List<String> printed = new ArrayList<>();
        try (Javacs javacs = new Javacs()) {
            assertTrue(Compiler.compile(
                    new Compiler.Request(
                            "t",
                            jdk,
                            jdk.major(),
                            List.of(tmp.resolve("s")),
                            List.of(),
                            List.of(),
                            tmp.resolve("o/classes"),
                            tmp.resolve("o/state.json"),
                            List.of(),
                            "k"
                    )
                            .with(new Compiler.Runner(javacs::run, printed::add))
            ));
            assertEquals(1, javacs.started());
        }
        assertEquals(List.of(""), printed);
    }

    /**
     * A processor that ends the JVM ends the shared one, and then the module's own, whose exit code counts.
     */
    @Test
    void aCompilerThatEndsEarlyIsReplacedByOneForTheModule() {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Path driver = tmp.resolve("driver/dev/jpm/javac/Driver.java");
        Fs.write(driver, """
                package dev.jpm.javac;
                public class Driver {
                    public static void main(String[] args) {
                        if (args[0].equals("--serve")) System.exit(3);
                        System.out.print("own " + args[0]);
                    }
                }
                """);
        Exec.checked(tmp, List.of(jdk.javac(), driver.toString()));
        try (Javacs javacs = new Javacs()) {
            Exec.Result r = javacs.run(
                    List.of(jdk.java(), "-cp", tmp.resolve("driver").toString(), "dev.jpm.javac.Driver", "file")
            );
            assertTrue(r.ok());
            assertEquals("own file", r.out());
        }
    }
}
