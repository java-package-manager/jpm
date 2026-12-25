package dev.jpm.cli.impl;

import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PinnedJpmTest {
    @Test
    void readsThePinFromTheWorkspaceRoot(@TempDir Path dir) {
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"jpm\": \"9.9.9\", \"workspace\": [\"libs/core\"] }"
        );
        Fs.write(dir.resolve("libs/core/project.jsonc"), "{ \"name\": \"core\" }");
        Fs.write(dir.resolve("other/project.jsonc"), "{ \"name\": \"other\" }");
        assertEquals(dir, PinnedJpm.root(dir.resolve("libs/core/src")));
        assertEquals("9.9.9", PinnedJpm.pinned(dir.resolve("libs/core/src")), "a module runs its workspace's jpm");
        assertNull(
                PinnedJpm.pinned(dir.resolve("other")),
                "a project below the root that is not one of its modules is its own"
        );
        assertNull(PinnedJpm.pinned(dir.getParent().resolve("elsewhere")));
    }

    @Test
    void aModuleInAnotherModulesFolderIsOfTheWorkspace(@TempDir Path dir) {
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"jpm\": \"9.9.9\", \"workspace\": [\"core\", \"core/extra\"] }"
        );
        Fs.write(dir.resolve("core/project.jsonc"), "{ \"name\": \"core\" }");
        Fs.write(dir.resolve("core/extra/project.jsonc"), "{ \"name\": \"extra\" }");
        assertEquals("9.9.9", PinnedJpm.pinned(dir.resolve("core/extra")));
    }

    @Test
    void readsAManifestThisJpmWouldReject(@TempDir Path dir) {
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"jpm\": \"9.9.9\", \"fieldFromTheFuture\": true }"
        );
        assertEquals("9.9.9", PinnedJpm.pinned(dir));
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": ");
        assertNull(PinnedJpm.pinned(dir), "a broken manifest is left to the command to report");
    }

    @Test
    void theInstalledJpmKeepsItsOwnCommands(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"app\", \"jpm\": \"9.9.9\" }");
        assertNull(PinnedJpm.delegate(dir, "upgrade", List.of(), List.of("upgrade")));
        assertNull(PinnedJpm.delegate(dir, "jvm", List.of("setup"), List.of("jvm", "setup")));
        assertNull(PinnedJpm.delegate(dir, "x", List.of("format"), List.of("x", "format")));
        assertNull(PinnedJpm.delegate(dir, "add", List.of("-g", "format"), List.of("add", "-g", "format")));
        assertNull(PinnedJpm.delegate(dir, "update", List.of("--global"), List.of("update", "--global")));
    }
}
