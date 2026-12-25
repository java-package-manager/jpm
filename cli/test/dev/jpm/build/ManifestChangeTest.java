package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A change to {@code project.jsonc} between two builds reaches the output without {@code jpm clean}.
 */
class ManifestChangeTest {
    @TempDir
    Path tmp;

    private Map<String, String> build(String manifest, BiFunction<Builder, Project.Module, Path> output)
            throws IOException {
        System.setProperty("jpm.home", tmp.resolve("home").toString());
        Path dir = tmp.resolve("p");
        Fs.write(dir.resolve("project.jsonc"), manifest);
        Project p = Project.load(dir);
        MavenRepo repo = new MavenRepo(p.root.repositories);
        Builder b = new Builder(p, Install.run(p, repo, Install.Options.normal()), repo, Env.Mode.PRODUCTION);
        Map<String, String> out = new TreeMap<>();
        try (ZipFile zf = new ZipFile(output.apply(b, p.modules.getFirst()).toFile())) {
            var en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                out.put(e.getName(), new String(zf.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    @Test
    void anotherDefineClassReplacesTheOldOne() throws IOException {
        Fs.write(tmp.resolve("p/src/a/A.java"), "package a; public class A {}");
        assertTrue(build("{ \"name\": \"p\", \"defineClass\": \"a.One\" }", Builder::jar).containsKey("a/One.class"));
        Map<String, String> jar = build("{ \"name\": \"p\", \"defineClass\": \"a.Two\" }", Builder::jar);
        assertTrue(jar.containsKey("a/Two.class"));
        assertFalse(jar.containsKey("a/One.class"), jar.keySet().toString());
    }

    @Test
    void anotherEntryPointKeepsItsClassesInAMinifiedBundle() throws IOException {
        TestRepo repo = new TestRepo(tmp.resolve("repo"));
        repo.artifact("org.example:lib:1.0.0")
                .javaClass(
                        "org.example.lib.Tool",
                        "package org.example.lib; public class Tool { public static void main(String[] a) {} }"
                )
                .publish();
        Fs.write(tmp.resolve("p/src/a/A.java"), "package a; public class A { public static void main(String[] a) {} }");
        String manifest = "{ \"name\": \"p\", \"minify\": true, \"repositories\": [\"" + repo.uri() + "\"],"
                + " \"runtime\": { \"org.example:lib\": \"1.0.0\" }, \"main\": %s }";
        assertFalse(build(manifest.formatted("{ \"main\": \"a.A\" }"), Builder::flatBundle)
                .containsKey("org/example/lib/Tool.class"));
        assertTrue(
                build(
                        manifest.formatted("{ \"main\": \"a.A\", \"tool\": \"org.example.lib.Tool\" }"),
                        Builder::flatBundle
                )
                        .containsKey("org/example/lib/Tool.class")
        );
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aGeneratorRunsAgainForAnotherVersion() throws IOException {
        Fs.write(tmp.resolve("p/src/a/A.java"), "package a; public class A {}");
        String manifest = "{ \"name\": \"p\", \"version\": \"%s\", \"scripts\": { \"gen\": {"
                + " \"run\": \"echo $JPM_VERSION > $JPM_GENERATED/version.txt\", \"generates\": \"resources\" } } }";
        assertEquals("1.0.0\n", build(manifest.formatted("1.0.0"), Builder::jar).get("version.txt"));
        assertEquals("2.0.0\n", build(manifest.formatted("2.0.0"), Builder::jar).get("version.txt"));
    }
}
