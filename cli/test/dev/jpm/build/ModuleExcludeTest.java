package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The module-wide "exclude": packages the platform provides, left out of everything the runtime and dev dependencies bring.
 */
class ModuleExcludeTest {
    @Test
    void moduleExcludesLeaveOutWhatThePlatformProvides(@TempDir Path tmp) {
        TestRepo repo = new TestRepo(tmp.resolve("repo")).publish("org.stdlib:stdlib:1.0");
        repo.artifact("org.lib:lib:1.0").dependsOn("org.stdlib:stdlib:1.0").publish();
        repo.artifact("org.test:testlib:1.0").dependsOn("org.stdlib:stdlib:1.0").publish();
        Path ws = tmp.resolve("ws");
        Fs.write(
                ws.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"workspace\": [\"plugin\"],"
                        + " \"exclude\": [\"org.stdlib\"], \"repositories\": [" + Jsonc.quote(repo.uri()) + "] }"
        );
        Fs.write(ws.resolve("plugin/project.jsonc"), """
                { "name": "plugin", "runtime": { "org.lib:lib": "1.0" }, "test": { "org.test:testlib": "1.0" } }
                """);
        Project p = Project.load(ws);
        MavenRepo mr = new MavenRepo(p.root.repositories);
        Builder b = new Builder(
                p,
                Install.run(p, mr, new Install.Options(false, true, Set.of(), true)),
                mr,
                Env.Mode.PRODUCTION
        );
        Project.Module m = p.module("plugin");
        List<String> runtime = b.classpathIds(m, Builder.Cp.RUNTIME);
        assertTrue(runtime.contains("org.lib:lib") && !runtime.contains("org.stdlib:stdlib"), runtime.toString());
        assertTrue(b.classpathIds(m, Builder.Cp.TEST_RUNTIME).contains("org.stdlib:stdlib"));
    }
}
