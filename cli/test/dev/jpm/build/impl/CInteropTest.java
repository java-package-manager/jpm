package dev.jpm.build.impl;

import dev.jpm.Project;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Which {@code .def} files are a target's bindings to C, and what jpm shows of the messages of {@code cinterop}.
 */
class CInteropTest {
    private static Project.Module module(Path dir, String layout) {
        Fs.write(
                dir.resolve("project.jsonc"),
                """
                        { "name": "lib", "version": "1.0.0", "layout": "%s",
                          "kotlin": { "version": "2.4.20", "targets": { "js": {}, "linuxX64": {}, "macosArm64": {} } } }
                        """.formatted(
                        layout
                )
        );
        return Project.load(dir).modules.getFirst();
    }

    private static Path def(Path file) {
        Fs.write(file, "headers = a.h\n");
        return file;
    }

    @Test
    void definitionsAreInTheSourceFoldersOfTheTarget(@TempDir Path dir) {
        Project.Module m = module(dir, "jpm");
        Path all = def(dir.resolve("src-native/c/curl.def")), linux = def(dir.resolve("src-linuxX64/epoll.def"));
        def(dir.resolve("src-native/assets/not-a-binding.def"));
        assertEquals(Map.of("curl", all, "epoll", linux), CInterop.definitions(m, "linuxX64"));
        assertEquals(Map.of("curl", all), CInterop.definitions(m, "macosArm64"));
        assertEquals(Map.of(), CInterop.definitions(m, "js"));
    }

    @Test
    void theMavenLayoutHasGradlesFolderToo(@TempDir Path dir) {
        Project.Module m = module(dir, "maven");
        Path gradle = def(dir.resolve("src/nativeInterop/cinterop/curl.def"));
        Path linux = def(dir.resolve("src/linuxX64Main/kotlin/epoll.def"));
        assertEquals(Map.of("curl", gradle, "epoll", linux), CInterop.definitions(m, "linuxX64"));
        assertEquals(Map.of("curl", gradle), CInterop.definitions(m, "macosArm64"));
    }

    @Test
    void aTargetHasEveryNameOnce(@TempDir Path dir) {
        Project.Module m = module(dir, "jpm");
        def(dir.resolve("src-native/curl.def"));
        def(dir.resolve("src-linuxX64/curl.def"));
        JpmException e = assertThrows(JpmException.class, () -> CInterop.definitions(m, "linuxX64"));
        assertEquals(
                "lib has two bindings to C named curl.def for linuxX64: " + Path.of("src-native/curl.def")
                        + " and " + Path.of("src-linuxX64/curl.def"),
                e.getMessage()
        );
        assertEquals(1, CInterop.definitions(m, "macosArm64").size());
    }

    @Test
    void messagesHaveNoStackTrace() {
        assertEquals("/tmp/1.c:1:10: fatal error: 'nope.h' file not found\nwarning: x", CInterop.messages("""
                Exception in thread "main" java.lang.Error: /tmp/1.c:1:10: fatal error: 'nope.h' file not found
                \tat org.jetbrains.kotlin.native.interop.indexer.UtilsKt.ensureNoCompileErrors(Utils.kt:305)
                \t... 3 more
                warning: x
                """));
    }
}
