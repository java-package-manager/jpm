package dev.jpm;

import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code "kotlin": {"targets": {...}}}: the platforms a Kotlin Multiplatform module is built for, their folders and
 * their dependencies.
 */
class KotlinTargetsTest {
    private static Manifest parse(Path dir, String json) {
        return Manifest.parse(dir.resolve("project.jsonc"), json);
    }

    private static JpmException fails(Path dir, String json) {
        return assertThrows(JpmException.class, () -> parse(dir, json));
    }

    private static List<String> names(List<Manifest.Dependency> deps) {
        return deps.stream().map(d -> d.scopeName() + " " + d.key()).toList();
    }

    @Test
    void aModuleWithoutTargetsIsForTheJvm(@TempDir Path dir) {
        Manifest m = parse(dir, "{ \"name\": \"a\", \"kotlin\": \"2.5.0\", \"runtime\": { \"g:a\": \"1\" } }");
        assertTrue(m.jvm());
        assertTrue(m.targets.isEmpty() && m.otherTargets().isEmpty());
        assertEquals(List.of(dir.resolve("src")), m.sourceDirs(dir));
        assertEquals(List.of(dir.resolve("src/assets")), m.resourceDirs(dir));
        assertEquals(List.of(dir.resolve("test/assets")), m.testResourceDirs(dir));
        assertEquals(m.dependencies, m.declaredDependencies());
    }

    @Test
    void dependenciesAreSharedOrOfOneTarget(@TempDir Path dir) {
        Manifest m = parse(dir, """
                { "name": "a", "version": "1.0.0",
                  "kotlin": { "version": "2.5.0", "args": ["-Xall"], "targets": {
                    "jvm": { "runtime": { "g:jvm": "1" }, "dev": { "g:dev": "1" }, "test": { "g:jt": "1" }, "args": ["-Xjvm"] },
                    "js": { "runtime": { "g:js": { "version": "1", "exclude": ["x:y"] } }, "args": ["-Xjs"] } } },
                  "runtime": { "g:all": "1" }, "test": { "g:test": "1" } }
                """);
        assertEquals(List.of("jvm", "js"), List.copyOf(m.targets.keySet()));
        assertEquals(
                List.of("runtime g:all", "test g:test", "jvm runtime g:jvm", "jvm dev g:dev", "jvm test g:jt"),
                names(m.dependencies)
        );
        assertEquals(List.of("runtime g:all", "test g:test", "js runtime g:js"), names(m.dependencies("js")));
        assertEquals(6, m.declaredDependencies().size());
        Manifest.Dependency js = m.targets.get("js").dependencies().getFirst(), all = m.dependencies.getFirst();
        assertEquals(List.of("kotlin", "targets", "js", "runtime"), js.section());
        assertEquals(Set.of("x:y"), js.exclusions());
        assertEquals(List.of("js"), m.targetsOf(js));
        assertEquals(List.of("jvm", "js"), m.targetsOf(all));
        assertEquals(List.of("jvm"), m.targetsOf(m.dependencies.get(1)), "tests run on the JVM only");
        assertEquals(List.of("-Xjs"), m.targets.get("js").args());
        assertEquals(List.of("-Xall"), m.kotlin.args());
    }

    @Test
    void everyTargetHasItsOwnFoldersNextToTheSharedOnes(@TempDir Path dir) {
        String targets = "\"kotlin\": { \"version\": \"2.5.0\", \"targets\": { \"js\": {}, \"jvm\": {} } }";
        Manifest m = parse(dir, "{ \"name\": \"a\", " + targets + " }");
        assertEquals(List.of(dir.resolve("src"), dir.resolve("src-js")), m.sourceDirs(dir, "js"));
        assertEquals(List.of(dir.resolve("src"), dir.resolve("src-jvm")), m.sourceDirs(dir));
        assertEquals(List.of(dir.resolve("src-js/assets"), dir.resolve("src/assets")), m.resourceDirs(dir, "js"));
        assertEquals(List.of(dir.resolve("test"), dir.resolve("test-jvm")), m.testSourceDirs(dir));
        assertEquals(List.of(dir.resolve("test-jvm/assets"), dir.resolve("test/assets")), m.testResourceDirs(dir));

        Manifest maven = parse(dir, "{ \"name\": \"a\", \"layout\": \"gradle\", " + targets + " }");
        assertEquals(
                List.of(dir.resolve("src/commonMain/kotlin"), dir.resolve("src/jsMain/kotlin")),
                maven.sourceDirs(dir, "js")
        );
        assertEquals(
                List.of(
                        dir.resolve("src/commonMain/kotlin"),
                        dir.resolve("src/jvmMain/kotlin"),
                        dir.resolve("src/jvmMain/java")
                ),
                maven.sourceDirs(dir)
        );
        assertEquals(
                List.of(dir.resolve("src/jsMain/resources"), dir.resolve("src/commonMain/resources")),
                maven.resourceDirs(dir, "js")
        );
        assertEquals(
                List.of(
                        dir.resolve("src/commonTest/kotlin"),
                        dir.resolve("src/jvmTest/kotlin"),
                        dir.resolve("src/jvmTest/java")
                ),
                maven.testSourceDirs(dir)
        );

        Manifest listed = parse(
                dir,
                "{ \"name\": \"a\", \"sources\": [\"code\", \"more\"], \"resources\": [\"res\"], " + targets + " }"
        );
        assertEquals(
                List.of(dir.resolve("code"), dir.resolve("more"), dir.resolve("src-js")),
                listed.sourceDirs(dir, "js")
        );
        assertEquals(List.of(dir.resolve("src-js/assets"), dir.resolve("res")), listed.resourceDirs(dir, "js"));
    }

    @Test
    void familiesOfTargetsShareFolders(@TempDir Path dir) {
        String targets =
                "\"kotlin\": { \"version\": \"2.5.0\", \"targets\": { \"linuxX64\": { \"main\": \"app.main\" }, "
                        + "\"wasmWasi\": {} } }";
        Manifest m = parse(dir, "{ \"name\": \"a\", " + targets + " }");
        assertEquals("app.main", m.targets.get("linuxX64").main());
        assertEquals(
                List.of(dir.resolve("src"), dir.resolve("src-native"), dir.resolve("src-linuxX64")),
                m.sourceDirs(dir, "linuxX64")
        );
        assertEquals(
                List.of(dir.resolve("test"), dir.resolve("test-wasm"), dir.resolve("test-wasmWasi")),
                m.testSourceDirs(dir, "wasmWasi")
        );
        assertEquals(
                List.of(
                        dir.resolve("src-linuxX64/assets"),
                        dir.resolve("src-native/assets"),
                        dir.resolve("src/assets")
                ),
                m.resourceDirs(dir, "linuxX64")
        );
        Manifest maven = parse(dir, "{ \"name\": \"a\", \"layout\": \"maven\", " + targets + " }");
        assertEquals(
                List.of(
                        dir.resolve("src/commonMain/kotlin"),
                        dir.resolve("src/nativeMain/kotlin"),
                        dir.resolve("src/linuxX64Main/kotlin")
                ),
                maven.sourceDirs(dir, "linuxX64")
        );
        assertEquals("macos_arm64", Manifest.KotlinTarget.konan("macosArm64"));
        assertEquals("ios_simulator_arm64", Manifest.KotlinTarget.konan("iosSimulatorArm64"));
        assertEquals("watchos_device_arm64", Manifest.KotlinTarget.konan("watchosDeviceArm64"));
        assertEquals("android_arm32", Manifest.KotlinTarget.konan("androidNativeArm32"));
    }

    @Test
    void wrongTargetsSayWhereAndWhy(@TempDir Path dir) {
        String start = "{ \"name\": \"a\",\n  \"kotlin\": { \"version\": \"2.5.0\", \"targets\": ";
        JpmException e = fails(dir, start + "{\n    \"jsx\": {} } } }");
        assertEquals(
                "unknown Kotlin target \"jsx\"; jpm builds for jvm, js, wasmJs, wasmWasi and Kotlin/Native's, such as "
                        + "linuxX64",
                e.getMessage()
        );
        assertEquals("did you mean \"js\"?", e.hint());
        assertEquals(dir.resolve("project.jsonc") + ":3", e.location());

        assertEquals("did you mean \"linuxX64\"?", fails(dir, start + "{ \"linuxx64\": {} } } }").hint());
        assertEquals(
                "kotlin.targets must be an object of target to its settings, such as {\"jvm\": {}, \"js\": {}}",
                fails(dir, start + "[\"js\"] } }").getMessage()
        );
        assertEquals(
                "kotlin.targets must be an object of target to its settings, such as {\"jvm\": {}, \"js\": {}}",
                fails(dir, start + "{} } }").getMessage()
        );
        assertTrue(fails(dir, start + "{ \"js\": true } } }")
                .getMessage()
                .startsWith("kotlin.targets.js must be an object"));

        assertTrue(fails(dir, start + "{ \"js\": { \"dev\": {} } } } }").hint().contains("only the JVM"));
        assertEquals(
                "it has \"runtime\", \"test\" and \"args\"",
                fails(dir, start + "{ \"js\": { \"main\": \"x\" } } } }").hint()
        );

        assertEquals(
                "it has \"runtime\", \"test\", \"args\" and \"main\"",
                fails(dir, start + "{ \"linuxX64\": { \"entry\": \"x\" } } } }").hint()
        );
        assertEquals(
                "kotlin.targets.linuxX64.main must be the name of a function, such as \"com.example.main\"",
                fails(dir, start + "{ \"linuxX64\": { \"main\": \"a b\" } } } }").getMessage()
        );
        assertTrue(fails(dir, start + "{ \"js\": { \"test\": { \"github:o/r\": \"1.0.0\" } } } } }")
                .getMessage()
                .startsWith("github:o/r is a Git dependency only the JVM can use"));

        e = fails(dir, start + "{ \"js\": {}, \"jvm\": {} } },\n  \"dev\": {\n \"g:a\": \"1\" } }");
        assertEquals("\"dev\" dependencies are for the JVM only, but the module is built for js too", e.getMessage());
        assertEquals("move them to kotlin.targets.jvm.dev", e.hint());
        assertEquals(dir.resolve("project.jsonc") + ":4", e.location());

        e = fails(dir, start + "{ \"js\": {} } },\n  \"main\": \"a.Main\" }");
        assertEquals("\"main\" is for the JVM, which is not one of the module's targets (js)", e.getMessage());
        assertEquals(dir.resolve("project.jsonc") + ":3", e.location());

        e = fails(
                dir,
                start + "{ \"js\": { \"runtime\": { \"g:a\": \"1\" } } } },\n  \"runtime\": { \"g:a\": \"1\" } }"
        );
        assertEquals("g:a is declared for every target and again in kotlin.targets.js.runtime", e.getMessage());
        e = fails(
                dir,
                start + "{ \"jvm\": { \"runtime\": { \"g:a\": \"1\" } } } },\n  \"runtime\": { \"g:a\": \"1\" } }"
        );
        assertEquals("g:a is declared for every target and again in kotlin.targets.jvm.runtime", e.getMessage());

        e = fails(dir, start + "{ \"js\": {}, \"jvm\": {} } },\n  \"runtime\": { \"github:o/r\": \"1.0.0\" } }");
        assertTrue(e.getMessage().startsWith("github:o/r is a Git dependency only the JVM can use"), e.getMessage());
        assertEquals("move it to kotlin.targets.jvm.runtime", e.hint());
        assertTrue(fails(dir, start + "{ \"js\": {} } },\n  \"runtime\": { \"g:a:linux\": \"1\" } }")
                .getMessage()
                .contains("a jar with a classifier"));

        assertEquals(
                "the target js needs Kotlin 2.0.0 or later, not 1.9.25",
                fails(dir, "{ \"name\": \"a\", \"kotlin\": { \"version\": \"1.9.25\", \"targets\": { \"js\": {} } } }")
                        .getMessage()
        );
    }

    private static Path workspace(Path dir, String lib, String app) {
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"w\", \"version\": \"1.0.0\", \"workspace\": [\"lib\", \"app\"],"
                        + " \"kotlin\": { \"version\": \"2.5.0\", \"args\": [\"-Xroot\"] } }"
        );
        Fs.write(dir.resolve("lib/project.jsonc"), "{ \"name\": \"lib\"" + lib + " }");
        Fs.write(dir.resolve("app/project.jsonc"), "{ \"name\": \"app\"" + app + " }");
        return dir;
    }

    @Test
    void modulesTakeTheVersionFromTheRootAndSetTheirTargets(@TempDir Path dir) {
        Project p = Project.load(workspace(dir, ", \"kotlin\": { \"targets\": { \"js\": {} } }", ""));
        Manifest lib = p.module("lib").manifest;
        assertEquals("2.5.0", lib.kotlin.version());
        assertEquals(List.of("-Xroot"), lib.kotlin.args());
        assertFalse(lib.jvm());
        assertTrue(p.module("app").manifest.targets.isEmpty());

        Fs.write(
                dir.resolve("project.jsonc"),
                Fs.read(dir.resolve("project.jsonc")).replace("\"args\"", "\"targets\": {}, \"args\"")
        );
        assertEquals(
                "the workspace root builds nothing, so it has no targets",
                assertThrows(JpmException.class, () -> Project.load(dir)).getMessage()
        );
    }

    @Test
    void aModuleNeedsItsTargetsInTheModulesItDependsOn(@TempDir Path dir) {
        String js = ", \"kotlin\": { \"targets\": { \"js\": {} } }",
                both = ", \"kotlin\": { \"targets\": { \"js\": {}, \"jvm\": {} } }";
        String on = ",\n \"runtime\": { \"workspace:lib\": \"*\" }";
        assertEquals(
                List.of("lib", "app"),
                Project.load(workspace(dir, both, both + on))
                        .buildOrder()
                        .stream()
                        .map(Project.Module::name)
                        .toList()
        );
        Project.load(workspace(dir, both, js + on));
        Project.load(workspace(
                dir,
                js,
                ", \"kotlin\": { \"targets\": { \"jvm\": {}, \"js\": { \"runtime\": { \"workspace:lib\": \"*\" } } } "
                        + "}"
        ));

        JpmException e = assertThrows(JpmException.class, () -> Project.load(workspace(dir, "", js + on)));
        assertEquals("lib is not built for the target js, which app needs it for", e.getMessage());
        assertEquals(dir.resolve("app/project.jsonc") + ":2", e.location());
        e = assertThrows(JpmException.class, () -> Project.load(workspace(dir, js, on)));
        assertEquals("lib is not built for the target jvm, which app needs it for", e.getMessage());
        e = assertThrows(JpmException.class, () -> Project.load(workspace(dir, js, both + on)));
        assertTrue(e.hint().contains("or move the dependency"), e.hint());
    }
}
