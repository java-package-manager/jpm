package dev.jpm.maven;

import dev.jpm.testing.TestRepo;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a library declares for sources that several targets share, from its metadata jar.
 */
class KotlinSharedTest {
    private static final List<String> TARGETS = List.of("jvm", "js", "linuxX64", "linuxArm64");

    private static String variant(String name, String usage, String platform, String more) {
        return "{ \"name\": \"" + name + "\", \"attributes\": { \"org.gradle.category\": \"library\","
                + " \"org.gradle.usage\": \"" + usage + "\", \"org.jetbrains.kotlin.platform.type\": \"" + platform
                + "\"" + more;
    }

    private static MavenRepo repo(Path dir, String sha256) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        TestRepo repo = new TestRepo(dir.resolve("repo"));
        String konan = ", \"org.jetbrains.kotlin.native.target\": \"";
        repo.artifact("g:lib:1.0")
                .entry("META-INF/kotlin-project-structure-metadata.json", """
                        { "projectStructure": { "variants": [
                          { "name": "jvmRuntimeElements", "sourceSet": ["commonMain"] },
                          { "name": "jsRuntimeElements", "sourceSet": ["commonMain", "webMain"] },
                          { "name": "linuxX64ApiElements", "sourceSet": ["linuxMain", "nativeMain", "commonMain"] },
                          { "name": "linuxArm64ApiElements", "sourceSet": ["nativeMain", "commonMain"] } ] } }
                        """)
                .module("{ \"variants\": ["
                        + String.join(
                                ", ",
                                variant("metadataApiElements", "kotlin-metadata", "common", "")
                                        + " }, \"files\": [{ \"url\": \"lib-1.0.jar\"" + sha256 + " }] }",
                                variant("jvmRuntimeElements-published", "java-runtime", "jvm", "") + " } }",
                                variant("jsRuntimeElements-published", "kotlin-runtime", "js", "") + " } }",
                                variant("linuxX64ApiElements-published", "kotlin-api", "native", konan + "linux_x64\"")
                                        + " } }",
                                variant(
                                        "linuxArm64ApiElements-published",
                                        "kotlin-api",
                                        "native",
                                        konan + "linux_arm64\""
                                ) + " } }"
                        ) + "] }")
                .publish();
        repo.publish("g:plain:1.0");
        return new MavenRepo(List.of(repo.uri()));
    }

    @Test
    void sharedCodeSeesWhatAllItsTargetsHave(@TempDir Path dir) {
        KotlinShared lib = KotlinShared.read(repo(dir, ""), "g:lib", "1.0", TARGETS);
        assertEquals(
                Map.of(
                        "jvm",
                        "jvmRuntimeElements",
                        "js",
                        "jsRuntimeElements",
                        "linuxX64",
                        "linuxX64ApiElements",
                        "linuxArm64",
                        "linuxArm64ApiElements"
                ),
                lib.variants()
        );
        assertEquals(Set.of("commonMain"), lib.visible(TARGETS));
        assertEquals(Set.of("nativeMain", "commonMain"), lib.visible(List.of("linuxX64", "linuxArm64")));
        assertEquals(Set.of(), lib.visible(List.of("js", "wasmJs")), "it is not for wasmJs");
    }

    @Test
    void aLibraryForOnePlatformHasNone(@TempDir Path dir) {
        MavenRepo repo = repo(dir, "");
        assertNull(KotlinShared.read(repo, "g:plain", "1.0", TARGETS));
        assertNull(KotlinShared.read(repo, "g:lib:cinterop-x", "1.0", TARGETS));
    }

    @Test
    void theJarIsTheOneTheMetadataDescribes(@TempDir Path dir) {
        MavenRepo repo = repo(dir, ", \"sha256\": \"" + "0".repeat(64) + "\"");
        JpmException e = assertThrows(JpmException.class, () -> KotlinShared.read(repo, "g:lib", "1.0", TARGETS));
        assertTrue(e.getMessage().contains("lib-1.0.module describes"), e.getMessage());
    }
}
