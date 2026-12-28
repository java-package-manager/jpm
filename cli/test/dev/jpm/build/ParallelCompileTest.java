package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
                b.classesDir(b.project.module(module)).resolve(module + "/" + module.toUpperCase() + ".class")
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
}
