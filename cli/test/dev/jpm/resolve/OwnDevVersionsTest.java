package dev.jpm.resolve;

import dev.jpm.Project;
import dev.jpm.build.Builder;
import dev.jpm.build.Env;
import dev.jpm.maven.MavenRepo;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two modules of a workspace may compile against different versions of a dev dependency that is not "api" and that no
 * module ships: each resolves it on its own, and everything else stays shared.
 */
class OwnDevVersionsTest {
    private static void publish(Path repo, String a, String v, String deps) {
        new TestRepo(repo).artifact("g:" + a + ":" + v).dependenciesXml(deps).publish();
    }

    private static String dep(String a, String v) {
        return "<dependency><groupId>g</groupId><artifactId>" + a + "</artifactId><version>" + v
                + "</version></dependency>";
    }

    private Path workspace(Path dir) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        Path repo = dir.resolve("repo");
        publish(repo, "util", "1.0", "");
        publish(repo, "util", "2.0", "");
        publish(repo, "holo", "1.0", dep("util", "1.0"));
        publish(repo, "holo", "2.0", dep("util", "2.0"));
        publish(repo, "platform", "1.0", "");
        Path ws = dir.resolve("ws");
        Fs.write(
                ws.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"workspace\": [\"one\", \"two\", \"app\"],"
                        + " \"repositories\": [\"" + repo.toUri() + "\"] }"
        );
        Fs.write(
                ws.resolve("one/project.jsonc"),
                "{ \"name\": \"one\", \"dev\": { \"g:holo\": \"1.0\", \"g:platform\": \"1.0\" } }"
        );
        Fs.write(
                ws.resolve("two/project.jsonc"),
                "{ \"name\": \"two\", \"dev\": { \"g:holo\": \"2.0\", \"g:platform\": \"1.0\" } }"
        );
        Fs.write(
                ws.resolve("app/project.jsonc"),
                "{ \"name\": \"app\", \"runtime\": { \"workspace:one\": \"*\", \"workspace:two\": \"*\" } }"
        );
        return ws;
    }

    @Test
    void conflictingDevDependenciesResolvePerModule(@TempDir Path dir) {
        Path ws = workspace(dir);
        Project p = Project.load(ws);
        MavenRepo repo = new MavenRepo(p.root.repositories);
        Graph g = Install.run(p, repo, Install.Options.normal());
        assertNull(g.get("g:holo"), "no module shares a version of it");
        assertNotNull(g.get("g:platform"), "the dev dependencies that agree stay shared");
        assertEquals(Set.of("one", "two"), g.ownDev.keySet());
        assertEquals("1.0", g.ownDev.get("one").get("g:holo").version);
        assertEquals("1.0", g.ownDev.get("one").get("g:util").version);
        assertEquals("2.0", g.ownDev.get("two").get("g:holo").version);
        assertNull(g.ownDev.get("two").get("g:platform"));

        String lock = Fs.read(ws.resolve("project.lock"));
        assertTrue(lock.contains("\"dev\": {"), lock);
        Lockfile read = Lockfile.read(ws.resolve("project.lock"));
        assertEquals("2.0", read.graph.ownDev.get("two").get("g:util").version);
        assertEquals(lock, read.render());

        Graph again = Install.run(Project.load(ws), repo, new Install.Options(true, false, Set.of(), true));
        Project q = Project.load(ws);
        Builder b = new Builder(q, again, repo, Env.Mode.PRODUCTION);
        assertEquals(
                List.of("holo-1.0.jar", "platform-1.0.jar", "util-1.0.jar"),
                names(b.forModule(q.module("one")).classpath(q.module("one"), Builder.Cp.COMPILE))
        );
        assertEquals(
                List.of("holo-2.0.jar", "platform-1.0.jar", "util-2.0.jar"),
                names(b.forModule(q.module("two")).classpath(q.module("two"), Builder.Cp.COMPILE))
        );
        assertTrue(
                b.forModule(q.module("app"))
                        .classpath(q.module("app"), Builder.Cp.RUNTIME)
                        .stream()
                        .noneMatch(x -> x.getFileName().toString().startsWith("holo")),
                "dev dependencies do not ship"
        );
    }

    @Test
    void aVersionThatShipsIsShared(@TempDir Path dir) {
        Path ws = workspace(dir);
        Fs.write(
                ws.resolve("app/project.jsonc"),
                "{ \"name\": \"app\", \"runtime\": { \"workspace:one\": \"*\", \"workspace:two\": \"*\","
                        + " \"g:holo\": \"1.0\" } }"
        );
        Project p = Project.load(ws);
        JpmException e = assertThrows(
                JpmException.class,
                () -> Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal())
        );
        assertTrue(e.getMessage().startsWith("No version of g:holo"), e.getMessage());
        assertTrue(e.hint().contains("runtime dependency"), e.hint());
    }

    @Test
    void anApiDevDependencyStaysShared(@TempDir Path dir) {
        Path ws = workspace(dir);
        Fs.write(
                ws.resolve("two/project.jsonc"),
                "{ \"name\": \"two\", \"dev\": { \"g:holo\": { \"version\": \"2.0\", \"api\": true } } }"
        );
        Project p = Project.load(ws);
        Graph g = Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal());
        assertEquals("2.0", g.get("g:holo").version, "modules that depend on two compile against its version");
        assertEquals(Set.of("one"), g.ownDev.keySet());
        assertEquals("1.0", g.ownDev.get("one").get("g:holo").version);
    }

    @Test
    void modulesThatAgreeAgainShareTheVersion(@TempDir Path dir) {
        Path ws = workspace(dir);
        Project p = Project.load(ws);
        MavenRepo repo = new MavenRepo(p.root.repositories);
        Install.run(p, repo, Install.Options.normal());
        Fs.write(
                ws.resolve("two/project.jsonc"),
                "{ \"name\": \"two\", \"dev\": { \"g:holo\": \"1.0\", \"g:platform\": \"1.0\" } }"
        );
        Graph g = Install.run(Project.load(ws), repo, Install.Options.normal());
        assertTrue(g.ownDev.isEmpty());
        assertEquals("1.0", g.get("g:holo").version);
        Assertions.assertFalse(Fs.read(ws.resolve("project.lock")).contains("\"dev\": {"));
    }

    private static List<String> names(List<Path> paths) {
        return paths.stream().map(x -> x.getFileName().toString()).sorted().toList();
    }
}
