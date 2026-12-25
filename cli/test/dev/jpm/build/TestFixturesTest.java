package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "tests": true on a workspace dependency (another module's compiled tests on this one's test classpaths).
 */
class TestFixturesTest {
    @Test
    void testsOfAnotherModule(@TempDir Path tmp) throws IOException {
        System.setProperty("jpm.home", tmp.resolve("home").toString());
        TestRepo repo = new TestRepo(tmp.resolve("repo")).publish("org.junit.local:none:1.0");
        Path ws = tmp.resolve("ws");
        Fs.write(
                ws.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"java\": \"21\", \"workspace\": [\"lib\", \"core\"],"
                        + " \"repositories\": [" + Jsonc.quote(repo.uri()) + "] }"
        );
        Fs.write(
                ws.resolve("lib/project.jsonc"),
                "{ \"name\": \"lib\", \"test\": { \"org.junit.local:none\": \"1.0\" } }"
        );
        Fs.write(ws.resolve("lib/src/lib/Lib.java"), "package lib; public class Lib {}");
        Fs.write(
                ws.resolve("lib/test/lib/TaskTest.java"),
                "package lib; public class TaskTest { protected String project() { return \"p\"; } }"
        );
        Fs.write(ws.resolve("core/project.jsonc"), """
                { "name": "core",
                  "runtime": { "workspace:lib": "*" },
                  "test": { "workspace:lib": { "version": "*", "tests": true }, "org.junit.local:none": "1.0" } }
                """);
        Fs.write(ws.resolve("core/src/core/Core.java"), "package core; public class Core { lib.Lib lib; }");
        Fs.write(
                ws.resolve("core/test/core/CoreTest.java"),
                "package core; public class CoreTest extends lib.TaskTest { }"
        );
        Project p = Project.load(ws);
        MavenRepo mr = new MavenRepo(p.root.repositories);
        Builder b = new Builder(
                p,
                Install.run(p, mr, new Install.Options(false, true, Set.of(), true)),
                mr,
                Env.Mode.DEVELOPMENT
        );
        Project.Module core = p.module("core"), lib = p.module("lib");
        assertTrue(b.compileTests(core));
        assertTrue(Files.isRegularFile(Builder.testClassesDir(core).resolve("core/CoreTest.class")));
        assertTrue(b.testRuntimeClasspath(core).contains(Builder.testClassesDir(lib)));
        assertFalse(Files.exists(Builder.testClassesDir(core).resolve("lib/TaskTest.class")));
    }

    @Test
    void testsOnlyForWorkspaceTestDependencies(@TempDir Path tmp) {
        Fs.write(
                tmp.resolve("project.jsonc"),
                "{ \"name\": \"a\", \"runtime\": { \"workspace:b\": { \"version\": \"*\", \"tests\": true } } }"
        );
        JpmException e = assertThrows(JpmException.class, () -> Project.load(tmp));
        assertTrue(e.getMessage().contains("tests applies to"), e.getMessage());
    }
}
