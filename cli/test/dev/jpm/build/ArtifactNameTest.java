package dev.jpm.build;

import dev.jpm.Manifest;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code "artifactName"}: the base name of the files in {@code dist/}, and of nothing else.
 */
class ArtifactNameTest {
    private static Builder builder(Path dir) {
        System.setProperty("jpm.home", dir.resolveSibling("home").toString());
        Project p = Project.load(dir);
        MavenRepo repo = new MavenRepo(List.of());
        return new Builder(p, Install.run(p, repo, Install.Options.normal()), repo, Env.Mode.PRODUCTION);
    }

    @Test
    void namesTheJarAndTheBundle(@TempDir Path tmp) {
        Path dir = tmp.resolve("p");
        Fs.write(dir.resolve("src/a/A.java"), "package a; public class A {}");
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"my-plugin\", \"version\": \"1.0.0\" }");
        Builder plain = builder(dir);
        assertEquals(dir.resolve("dist/my-plugin-1.0.0.jar"), plain.jar(plain.project.modules.getFirst()));

        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"my-plugin\", \"version\": \"1.0.0\", \"artifactName\": \"MyPlugin+mc\" }");
        Builder named = builder(dir);
        Project.Module m = named.project.modules.getFirst();
        Path jar = named.jar(m), bundle = named.flatBundle(m);
        assertEquals(dir.resolve("dist/MyPlugin+mc-1.0.0.jar"), jar);
        assertEquals(dir.resolve("dist/MyPlugin+mc-1.0.0-bundle.jar"), bundle);
        assertTrue(Files.exists(jar) && Files.exists(bundle));
        assertEquals("my-plugin", m.name());
    }

    @Test
    void isNotInheritedFromTheWorkspaceRoot() {
        Manifest root = Manifest.parse(Path.of("project.jsonc"), "{ \"name\": \"root\", \"artifactName\": \"Root\", \"workspace\": [\"a\"] }");
        assertEquals("a", Manifest.parse(Path.of("a/project.jsonc"), "{ \"name\": \"a\" }", root).artifactName);
    }

    @Test
    void mustBeAFileName() {
        for (String bad : List.of("../x", "a/b", "a\\\\b", "", " ", ".hidden", "-x", "a:b")) {
            JpmException e = assertThrows(JpmException.class, () -> Manifest.parse(Path.of("project.jsonc"),
                    "{\n  \"name\": \"a\",\n  \"artifactName\": \"" + bad + "\"\n}"), bad);
            assertTrue(e.getMessage().contains("invalid artifactName"), e.getMessage());
            assertEquals(3, e.line());
        }
    }
}
