package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How many modules' tests run at the same time.
 */
class TestJobsTest {
    private static Project project(Path dir, String root, String module) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"p\", \"workspace\": [\"a\"]" + root + " }");
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"a\"" + module + " }");
        return Project.load(dir);
    }

    @Test
    void theEnvironmentComesBeforeTheManifest(@TempDir Path dir) {
        Project p = project(dir, ", \"testJobs\": 3", "");
        assertEquals(3, TestRunner.jobs(p.root, null));
        assertEquals(3, TestRunner.jobs(p.root, " "));
        assertEquals(1, TestRunner.jobs(p.root, "1"));
        for (String wrong : new String[]{"0", "-1", "many", "1.5"}) {
            JpmException e = assertThrows(JpmException.class, () -> TestRunner.jobs(p.root, wrong));
            assertTrue(e.getMessage().contains("JPM_TEST_JOBS"), e.getMessage());
        }
    }

    @Test
    void withoutASettingItDependsOnTheProcessors(@TempDir Path dir) {
        int jobs = TestRunner.jobs(project(dir, "", "").root, null);
        assertTrue(jobs >= 1 && jobs <= 8, "" + jobs);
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
