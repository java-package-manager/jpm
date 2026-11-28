package dev.jpm.cli.impl;

import dev.jpm.Project;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UpdateCommandTest {
    @Test
    void namesAnExtensionByItsCommandItsArtifactOrItsKey(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), """
                { "name": "app", "version": "1.0.0", "extensions": { "github:me/jpm-hello": "^1.0.0" } }
                """);
        Project p = Project.load(dir);
        assertEquals("github:me/jpm-hello", UpdateCommand.keyOf(p, "hello"));
        assertEquals("github:me/jpm-hello", UpdateCommand.keyOf(p, "jpm-hello"));
        assertEquals("github:me/jpm-hello", UpdateCommand.keyOf(p, "github:me/jpm-hello"));
        assertEquals("github:java-package-manager/jpm-format", UpdateCommand.keyOf(p, "format"), "a known extension by its name");
        assertEquals("org.slf4j:slf4j-api", UpdateCommand.keyOf(p, "org.slf4j:slf4j-api"));
        assertThrows(JpmException.class, () -> UpdateCommand.keyOf(p, "nothing"));
    }
}
