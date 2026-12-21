package dev.jpm;

import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What is wrong in a manifest is named with its file and line, and with what to do next.
 */
class ProjectErrorsTest {
    private static JpmException load(Path dir) {
        return assertThrows(JpmException.class, () -> Project.load(dir).buildOrder());
    }

    private static void at(JpmException e, Path file, int line) {
        assertEquals(file, e.file());
        assertEquals(line, e.line(), e.getMessage());
    }

    @Test
    void aMissingWorkspaceModule(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{\n  \"name\": \"ws\",\n  \"workspace\": [\n    \"a\",\n    \"b\"\n  ]\n}\n");
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"a\" }");
        JpmException e = load(dir);
        at(e, dir.resolve("project.jsonc"), 5);
        assertTrue(e.hint().contains("does not exist"), e.hint());
        Fs.mkdirs(dir.resolve("b"));
        assertTrue(load(dir).hint().startsWith("add one to b/"));
    }

    @Test
    void twoModulesWithOneName(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"ws\", \"workspace\": [\"a\", \"b\"] }");
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"x\" }");
        Fs.write(dir.resolve("b/project.jsonc"), "{\n  \"name\": \"x\"\n}");
        at(load(dir), dir.resolve("b/project.jsonc"), 2);
    }

    @Test
    void aCircleNamesTheModulesInItAndTheDependencyThatClosesIt(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"ws\", \"workspace\": [\"app\", \"a\", \"b\"] }");
        Fs.write(dir.resolve("app/project.jsonc"), "{ \"name\": \"app\", \"runtime\": { \"workspace:a\": \"*\" } }");
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"a\", \"runtime\": { \"workspace:b\": \"*\" } }");
        Fs.write(dir.resolve("b/project.jsonc"), "{\n  \"name\": \"b\",\n  \"runtime\": {\n    \"workspace:a\": \"*\"\n  }\n}");
        JpmException e = load(dir);
        at(e, dir.resolve("b/project.jsonc"), 4);
        assertTrue(e.getMessage().endsWith("in a circle: a -> b -> a"), e.getMessage());
    }

    @Test
    void aRepositoryThatIsNoUrl(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{\n  \"name\": \"app\",\n  \"repositories\": [\n    \"https://a b/\"\n  ]\n}");
        at(load(dir), dir.resolve("project.jsonc"), 4);
    }

    @Test
    void aFolderWithoutAManifestNamesTheBuildThatIsThere(@TempDir Path dir) {
        assertEquals("`jpm init` creates a project here", assertThrows(JpmException.class, () -> Project.find(dir)).hint());
        Fs.write(dir.resolve("pom.xml"), "<project/>");
        assertTrue(assertThrows(JpmException.class, () -> Project.find(dir)).hint().contains("jpm import"));
    }
}
