package dev.jpm.cli.impl;

import dev.jpm.cli.Main;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShimsTest {
    @Test
    void recognizesShimNames() {
        assertTrue(Shims.isTool("/home/u/.jpm/bin/java"));
        assertTrue(Shims.isTool("C:\\Users\\u\\.jpm\\bin\\JAVAC.EXE"));
        assertTrue(Shims.isTool("native-image"));
        assertFalse(Shims.isTool("/home/u/.jpm/bin/jpm"));
        assertFalse(Shims.isTool("jvm"));
        assertEquals("javac", Shims.toolName("C:\\x\\javac.exe"));
    }

    @Test
    void findsTheProjectThatDecides(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"workspace\": [\"a\"] }");
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"a\", \"java\": \"17\" }");
        assertEquals("17", Shims.projectManifest(dir.resolve("a")).java);
        assertEquals("17", Shims.projectManifest(dir).java, "from the workspace root, a module's java applies");
        assertNull(Shims.projectManifest(dir.getParent().resolve("elsewhere-" + System.nanoTime())));
    }

    @Test
    void knowsItsShimsByTheirContent(@TempDir Path dir) throws IOException {
        Path jpm = dir.resolve("jpm.exe"), linked = dir.resolve("java.exe"), old = dir.resolve("javac.exe");
        Path oldLink = dir.resolve("jar.exe"), foreign = dir.resolve("javap.exe"), missing = dir.resolve("jdb.exe");
        Fs.write(jpm, "the new binary");
        Files.createLink(linked, jpm);
        byte[] big = new byte[11_000_000];
        Files.write(foreign, big);
        byte[] marker = Shims.MARKER.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(marker, 0, big, (1 << 20) - 5, marker.length);
        Files.write(old, big);
        Files.createLink(oldLink, old);
        assertEquals(Set.of(linked, old, oldLink), Shims.ours(List.of(linked, old, oldLink, foreign, missing), jpm));
        assertEquals("dev.jpm.cli.Main", Main.class.getName(), "older binaries are known by this name");
        assertEquals(Main.class.getName(), Shims.MARKER);
    }

    @Test
    void depthOfNestedShims() {
        assertEquals(0, Shims.depth(null));
        assertEquals(0, Shims.depth("x"));
        assertEquals(3, Shims.depth(" 3 "));
    }
}
