package dev.jpm.resolve;

import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Several modules asking for one package resolve to the version each of them would get alone, also when that
 * version is a pre-release their requirement takes.
 */
class SharedRequirementTest {
    private static Path workspace(Path dir, String appSpec, String coreSpec) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        Path repo = dir.resolve("repo");
        for (String v : new String[]{"26.3.2", "26.4.1.build.75-alpha", "26.4.1.build.76-alpha"}) {
            new TestRepo(repo).artifact("g:paper-api:" + v).publish();
        }
        Path ws = dir.resolve("ws");
        Fs.write(
                ws.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"workspace\": [\"core\", \"app\"],"
                        + " \"repositories\": [\"" + repo.toUri() + "\"] }"
        );
        Fs.write(
                ws.resolve("core/project.jsonc"),
                "{ \"name\": \"core\", \"runtime\": { \"g:paper-api\": \"" + coreSpec + "\" } }"
        );
        Fs.write(
                ws.resolve("app/project.jsonc"),
                "{ \"name\": \"app\", \"runtime\": { \"workspace:core\": \"*\", \"g:paper-api\": \"" + appSpec
                        + "\" } }"
        );
        return ws;
    }

    private static Graph install(Path ws) {
        Project p = Project.load(ws);
        return Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal());
    }

    @Test
    void theSamePrefixInTwoModulesTakesThePreReleaseItTakesAlone(@TempDir Path dir) {
        Graph g = install(workspace(dir, "26.4+", "26.4+"));
        assertEquals("26.4.1.build.76-alpha", g.get("g:paper-api").version);
    }

    @Test
    void aPrefixAndTheExactPreReleaseItTakesAgree(@TempDir Path dir) {
        Graph g = install(workspace(dir, "26.4+", "26.4.1.build.75-alpha"));
        assertEquals("26.4.1.build.75-alpha", g.get("g:paper-api").version);
    }

    @Test
    void theProjectsRangeWinsOverTheVersionALibrarysPomPrefers(@TempDir Path dir) {
        Path ws = workspace(dir, "26.4+", "26.4+");
        new TestRepo(dir.resolve("repo"))
                .artifact("g:checker:1.0")
                .dependenciesXml("<dependency><groupId>g</groupId>"
                        + "<artifactId>paper-api</artifactId><version>26.4.1.build.75-alpha</version></dependency>")
                .publish();
        Fs.write(
                ws.resolve("app/project.jsonc"),
                "{ \"name\": \"app\", \"runtime\": { \"workspace:core\": \"*\", \"g:checker\": \"1.0\","
                        + " \"g:paper-api\": \"26.4+\" } }"
        );
        assertEquals("26.4.1.build.76-alpha", install(ws).get("g:paper-api").version);
    }

    @Test
    void aRangeThatTakesNoPreReleaseStillConflicts(@TempDir Path dir) {
        JpmException e = assertThrows(JpmException.class, () -> install(workspace(dir, "26.4+", "[26.4,27.0)")));
        assertTrue(e.getMessage().contains("No version of g:paper-api satisfies every requirement"), e.getMessage());
    }
}
