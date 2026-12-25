package dev.jpm.maven;

import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The variant of a Kotlin Multiplatform library for a target, as Gradle Module Metadata describes it.
 */
class KotlinVariantTest {
    private static String variant(String usage, String attributes, String rest) {
        return "{ \"attributes\": { \"org.gradle.category\": \"library\", \"org.gradle.usage\": \"" + usage
                + "\", \"org.jetbrains.kotlin.platform.type\": \"js\"" + attributes + " }" + rest + " }";
    }

    private static KotlinVariant read(Path dir, String... variants) {
        Path file = dir.resolve("a.module");
        Fs.write(file, "{ \"variants\": [" + String.join(", ", variants) + "] }");
        return KotlinVariant.read(file, "g:a", "js");
    }

    private static final String KLIB = ", \"files\": [{ \"name\": \"a.klib\", \"url\": \"a-1.klib\" }]";

    @Test
    void readsTheRuntimeVariantsDependencies(@TempDir Path dir) {
        KotlinVariant v = read(
                dir,
                variant("kotlin-api", "", KLIB),
                variant(
                        "kotlin-runtime",
                        ", \"org.jetbrains.kotlin.js.compiler\": \"ir\"",
                        KLIB + """
                                , "dependencies": [
                                  { "group": "g", "module": "plain", "version": { "requires": "1.0" }, "excludes": [{ "group": "x", "module": "*" }] },
                                  { "group": "g", "module": "strict", "version": { "strictly": "2.0", "requires": "1.0" } },
                                  { "group": "g", "module": "constrained" },
                                  { "group": "g", "module": "managed" },
                                  { "group": "g", "module": "bom", "version": { "requires": "1" }, "attributes": { "org.gradle.category": "platform" } } ],
                                "dependencyConstraints": [{ "group": "g", "module": "constrained", "version": { "requires": "3.0" } }]"""
                )
        );
        assertTrue(v.klib());
        assertEquals(
                List.of(
                        new KotlinVariant.Dep("g:plain", "1.0", Set.of("x:*")),
                        new KotlinVariant.Dep("g:strict", "2.0", Set.of()),
                        new KotlinVariant.Dep("g:constrained", "3.0", Set.of()),
                        new KotlinVariant.Dep("g:managed", null, Set.of())
                ),
                v.dependencies()
        );
    }

    @Test
    void followsAVariantPublishedElsewhere(@TempDir Path dir) {
        KotlinVariant v = read(
                dir,
                variant(
                        "kotlin-runtime",
                        "",
                        ", \"available-at\": { \"group\": \"g\", \"module\": \"a-js\", \"version\": \"1\" }"
                )
        );
        assertEquals(new KotlinVariant(false, List.of(), List.of(new KotlinVariant.Dep("g:a-js", "1", Set.of()))), v);
    }

    @Test
    void aVariantWithoutPlatformAndFilesFitsEveryTarget(@TempDir Path dir) {
        String common =
                "{ \"attributes\": { \"org.gradle.category\": \"library\" }, \"dependencies\": [{ \"group\": \"g\","
                        + " \"module\": \"std\", \"version\": { \"requires\": \"1\" } }]";
        assertEquals(
                new KotlinVariant(false, List.of(), List.of(new KotlinVariant.Dep("g:std", "1", Set.of()))),
                read(dir, common + " }")
        );
        assertNull(
                read(dir, common + KLIB.replace("klib", "jar") + " }"),
                "files of no named platform may be for another one"
        );
        assertTrue(KotlinVariant.onlyShared("org.jetbrains.kotlin:kotlin-stdlib-common"));
        assertFalse(KotlinVariant.onlyShared("g:a-common"));
    }

    @Test
    void skipsWhatIsNotTheLibraryForTheTarget(@TempDir Path dir) {
        String sources = variant("kotlin-runtime", "", KLIB).replace("\"library\"", "\"documentation\"");
        String legacy = variant("kotlin-runtime", ", \"org.jetbrains.kotlin.js.compiler\": \"legacy\"", KLIB);
        String feature = variant(
                "kotlin-runtime",
                "",
                KLIB + ", \"capabilities\": [{ \"group\": \"g\", \"name\": \"a-extra\", \"version\": \"1\" }]"
        );
        String jvm = variant("java-runtime", "", "").replace("\"js\"", "\"jvm\"");
        assertNull(read(dir, sources, legacy, feature, jvm));
        assertTrue(
                read(dir, sources, legacy, feature, jvm, variant("kotlin-api", "", KLIB)).klib(),
                "an API variant alone, as for Kotlin/Native"
        );
        assertTrue(read(dir, feature.replace("a-extra", "a")).klib());
        Fs.write(dir.resolve("a.module"), "not json");
        assertNull(KotlinVariant.read(dir.resolve("a.module"), "g:a", "js"));
    }

    private static KotlinVariant read(Path dir, String target, String platform, String attributes, String files) {
        Path file = dir.resolve("a.module");
        Fs.write(
                file,
                "{ \"variants\": [" + variant("kotlin-api", attributes, files).replace("\"js\"", platform) + "] }"
        );
        return KotlinVariant.read(file, "g:a", target);
    }

    @Test
    void webAssemblyLibrariesAreForOneHost(@TempDir Path dir) {
        String host = ", \"org.jetbrains.kotlin.wasm.target\": \"wasi\"";
        assertTrue(read(dir, "wasmWasi", "\"wasm\"", host, KLIB).klib());
        assertNull(read(dir, "wasmJs", "\"wasm\"", host, KLIB));
        assertNull(read(dir, "js", "\"wasm\"", host, KLIB));
    }

    @Test
    void nativeLibrariesHaveBindingsBesideThem(@TempDir Path dir) {
        String target = ", \"org.jetbrains.kotlin.native.target\": \"linux_x64\"";
        String files = ", \"files\": [{ \"url\": \"a-1.klib\" }, { \"url\": \"a-1-cinterop-net.klib\" }]";
        KotlinVariant v = read(dir, "linuxX64", "\"native\"", target, files);
        assertEquals(new KotlinVariant(true, List.of("cinterop-net"), List.of()), v);
        assertNull(read(dir, "linuxArm64", "\"native\"", target, files));
        v = read(dir, "linuxArm64", "\"native\"", "", "");
        assertEquals(
                new KotlinVariant(false, List.of(), List.of()),
                v,
                "the standard library: every native target has it in the compiler"
        );
    }
}
