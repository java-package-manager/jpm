package dev.jpm;

import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManifestTest {
    @Test
    void manifestReadsSpecExample() {
        Manifest m = Manifest.parse(Path.of("project.jsonc"), """
                {
                  "name": "my-app",
                  "version": "1.3.0",
                  "java": "graalvm-21",   // installed automatically if missing
                  "target": "17",         // bytecode target, defaults to java
                  "main": "com.example.App",
                  "runtime": {
                    "com.google.guava:guava": "[33.0,34.0)",
                    "github:user/repo/api": "^1.2"
                  },
                  "dev": { "org.projectlombok:lombok": "1.18.34" },
                  "test": { "org.junit.jupiter:junit-jupiter": "5.11.0" },
                  "define": { "API_URL": { "type": "string", "env": "API_URL" } },
                  "scripts": { "format": "scripts/format.sh", "upload-mappings": "scripts/UploadMappings.java" },
                  "hooks": { "postbuild:release": "upload-mappings" },
                  "patches": { "com.example:old-lib": "patches/old-lib.patch" }
                }
                """);
        assertEquals(21, m.javaMajor());
        assertEquals(17, m.targetMajor());
        assertEquals(4, m.dependencies.size());
        assertEquals("com.example.App", m.mains.get("main"));
        assertEquals("API_URL", m.defines.get("API_URL").env());
        assertEquals("upload-mappings", m.hooks.get("postbuild:release"));
    }

    @Test
    void dependencyOptions() {
        Manifest m = Manifest.parse(Path.of("project.jsonc"), """
                { "name": "x", "runtime": {
                    "a:b": { "version": "1.0", "exclude": ["c:d", "e:*"] },
                    "f:g": { "version": "2.0", "runtimeOnly": true },
                    "h:i:linux": "3.0" } }
                """);
        Manifest.Dependency ab = m.dependencies.getFirst();
        assertEquals("1.0", ab.spec());
        assertEquals(Set.of("c:d", "e:*"), ab.exclusions());
        assertTrue(m.dependencies.get(1).runtimeOnly());
        assertEquals("linux", m.dependencies.get(2).key().classifier());
        assertThrows(JpmException.class, () -> Manifest.parse(
                Path.of("project.jsonc"),
                "{ \"name\": \"x\", \"test\": { \"a:b\": { \"version\": \"1\", \"runtimeOnly\": true } } }"
        ));
        assertThrows(JpmException.class, () -> Manifest.parse(
                Path.of("project.jsonc"),
                "{ \"name\": \"x\", \"runtime\": { \"a:b\": { \"version\": \"1\", \"excludes\": [] } } }"
        ));
    }

    @Test
    void manifestErrorsNameTheLine() {
        JpmException e = assertThrows(JpmException.class, () -> Manifest.parse(
                Path.of("project.jsonc"),
                "{\n  \"name\": \"x\",\n  \"runtime\": {\n    \"guava\": \"1\"\n  }\n}"
        ));
        assertEquals("project.jsonc:4", e.location());
        JpmException dup = assertThrows(JpmException.class, () -> Manifest.parse(
                Path.of("project.jsonc"),
                "{ \"name\": \"x\", \"runtime\": { \"a:b\": \"1\" },\n \"dev\": { \"a:b\": \"2\" } }"
        ));
        assertEquals("project.jsonc:2", dup.location());
        assertTrue(dup.getMessage().contains("different versions"), dup.getMessage());
        JpmException unknown = assertThrows(
                JpmException.class,
                () -> Manifest.parse(Path.of("project.jsonc"), "{ \"name\": \"x\",\n \"dependencies\": {} }")
        );
        assertEquals("project.jsonc:2", unknown.location());
        assertEquals("unknown field \"dependencies\"", unknown.getMessage());
        JpmException typo = assertThrows(
                JpmException.class,
                () -> Manifest.parse(Path.of("project.jsonc"), "{ \"name\": \"x\", \"runtim\": {} }")
        );
        assertEquals("did you mean \"runtime\"?", typo.hint());
    }

    @Test
    void anArtifactNameMustBeAFileName() {
        assertEquals(
                "MyPlugin+mc",
                Manifest.parse(
                        Path.of("project.jsonc"),
                        "{ \"name\": \"a\", \"artifactName\": \"MyPlugin+mc\" }"
                ).artifactName
        );
        for (String bad : List.of("../x", "a/b", "a\\\\b", "", " ", ".hidden", "-x", "a:b")) {
            JpmException e = assertThrows(
                    JpmException.class,
                    () -> Manifest.parse(
                            Path.of("project.jsonc"),
                            "{\n  \"name\": \"a\",\n  \"artifactName\": \"" + bad + "\"\n}"
                    ),
                    bad
            );
            assertTrue(e.getMessage().contains("invalid artifactName"), e.getMessage());
            assertEquals(3, e.line());
        }
    }
}
