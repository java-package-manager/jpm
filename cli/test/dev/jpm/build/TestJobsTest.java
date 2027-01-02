package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How many JVMs run tests at the same time, and whether one module may have several.
 */
class TestJobsTest {
    private static Project project(Path dir, String root, String module) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"p\", \"workspace\": [\"a\"]" + root + " }");
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"a\"" + module + " }");
        return Project.load(dir);
    }

    @Test
    void withoutASettingItDependsOnTheProcessors(@TempDir Path dir) {
        int jobs = TestRunner.jobs(project(dir, "", "").root);
        assertTrue(jobs >= 1 && jobs <= 8, String.valueOf(jobs));
        assertEquals(3, TestRunner.jobs(project(dir, ", \"testJobs\": 3", "").root));
    }

    @Test
    void aModuleTakesWhetherToSplitFromTheRoot(@TempDir Path dir) {
        assertTrue(project(dir, "", "").module("a").manifest.splitTests);
        assertFalse(project(dir, "", ", \"splitTests\": false").module("a").manifest.splitTests);
        assertFalse(project(dir, ", \"splitTests\": false", "").module("a").manifest.splitTests);
        assertTrue(project(dir, ", \"splitTests\": false", ", \"splitTests\": true").module("a").manifest.splitTests);
        assertThrows(JpmException.class, () -> project(dir, ", \"splitTests\": 2", ""));
    }

    @Test
    void theManifestTakesNumbersInTheRootOnly(@TempDir Path dir) {
        for (String wrong : new String[]{"0", "1.5", "\"2\"", "-1", "99999999999"}) {
            JpmException e =
                    assertThrows(JpmException.class, () -> project(dir, ", \"testJobs\": " + wrong, ""), wrong);
            assertTrue(e.getMessage().contains("testJobs must be a number"), e.getMessage());
        }
        JpmException e = assertThrows(JpmException.class, () -> project(dir, "", ", \"testJobs\": 1"));
        assertTrue(e.getMessage().contains("workspace root"), e.getMessage());
    }
}
