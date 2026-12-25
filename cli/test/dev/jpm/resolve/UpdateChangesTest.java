package dev.jpm.resolve;

import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.maven.MavenRepo;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UpdateChangesTest {
    @AfterEach
    void clear() {
        System.clearProperty("jpm.mavenCentral");
    }

    @Test
    void updateReturnsEveryPackageThatMovedCameOrWent(@TempDir Path tmp) {
        TestRepo repo = new TestRepo(tmp.resolve("repo"));
        repo.publish("org.example:old:1.0.0");
        repo.publish("org.example:new:1.0.0");
        repo.artifact("org.example:lib:1.0.0").dependsOn("org.example:old:1.0.0").publish();
        System.setProperty("jpm.mavenCentral", repo.uri());
        Path dir = tmp.resolve("app");
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"repositories\": [" + Jsonc.quote(repo.uri())
                        + "], \"runtime\": { \"org.example:lib\": \"^1.0.0\" } }"
        );
        Project p = Project.find(dir);
        Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal());

        assertEquals(List.of(), update(p));

        repo.artifact("org.example:lib:1.1.0").dependsOn("org.example:new:1.0.0").publish();
        assertEquals(
                List.of(
                        new Install.Change("org.example:lib", "1.0.0", "1.1.0", null),
                        new Install.Change("org.example:new", null, "1.0.0", null),
                        new Install.Change("org.example:old", "1.0.0", null, null)
                ),
                update(p)
        );
    }

    private static List<Install.Change> update(Project p) {
        MavenRepo repo = new MavenRepo(p.root.repositories);
        repo.setRefreshMetadata(true);
        return Install.update(p, repo, new Install.Options(false, true, Set.of(), false));
    }
}
