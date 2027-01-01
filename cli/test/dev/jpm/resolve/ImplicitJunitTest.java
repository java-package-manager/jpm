package dev.jpm.resolve;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A module with tests and no test framework gets JUnit 6, or JUnit 5 when it targets a Java older than 17.
 */
class ImplicitJunitTest {
    private static String junit(Path dir, String extra) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\"" + extra + " }");
        Fs.write(dir.resolve("test/AppTest.java"), "class AppTest {}");
        Project.Module m = Project.load(dir).modules.getFirst();
        return ResolveInputs.effectiveDeps(m)
                .stream()
                .filter(d -> d.key().toString().equals(ResolveInputs.JUNIT_JUPITER))
                .map(Manifest.Dependency::spec)
                .findFirst()
                .orElse(null);
    }

    @Test
    void junit6ByDefault(@TempDir Path dir) {
        assertEquals(ResolveInputs.JUNIT_VERSION, junit(dir, ""));
        assertEquals("6.1.3", ResolveInputs.JUNIT_VERSION);
    }

    @Test
    void junit6From17(@TempDir Path dir) {
        assertEquals(ResolveInputs.JUNIT_VERSION, junit(dir, ", \"java\": \"25\", \"target\": \"17\""));
    }

    @Test
    void junit5ForOlderTargets(@TempDir Path dir) {
        assertEquals(ResolveInputs.JUNIT_5_VERSION, junit(dir, ", \"java\": \"21\", \"target\": \"11\""));
    }

    @Test
    void anEmptyTestFolderChangesNothing(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\" }");
        String clone = ResolveInputs.inputs(Project.load(dir));
        Fs.mkdirs(dir.resolve("test/app"));
        assertEquals(clone, ResolveInputs.inputs(Project.load(dir)), "Git keeps no empty folder");
    }
}
