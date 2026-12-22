package dev.jpm.cli.impl;

import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InitCommandTest {
    private static int init(Path cwd, String... args) {
        return new InitCommand(cwd).run(new ArrayList<>(List.of(args)));
    }

    private static String name(Path project) {
        Matcher m = Pattern.compile("\"name\": \"([^\"]*)\"").matcher(Fs.read(project.resolve("project.jsonc")));
        return m.find() ? m.group(1) : null;
    }

    @Test
    void aNameCreatesTheProjectInANewFolder(@TempDir Path dir) {
        assertEquals(0, init(dir, "hello"));
        assertFalse(Files.exists(dir.resolve("project.jsonc")));
        assertEquals("hello", name(dir.resolve("hello")));
        assertTrue(Files.exists(dir.resolve("hello/src/hello/App.java")));
        assertTrue(Files.exists(dir.resolve("hello/.gitignore")));
    }

    @Test
    void aPathCreatesTheFoldersAndNamesTheProjectAfterTheLast(@TempDir Path dir) {
        assertEquals(0, init(dir, "apps/my app/"));
        assertEquals("my-app", name(dir.resolve("apps/my app")));
        assertTrue(Files.exists(dir.resolve("apps/my app/src/myapp/App.java")));
    }

    @Test
    void withoutANameTheCurrentFolderBecomesTheProject(@TempDir Path dir) {
        Path here = dir.resolve("here");
        Fs.mkdirs(here);
        assertEquals(0, init(here));
        assertEquals("here", name(here));
        assertThrows(JpmException.class, () -> init(here));
        assertThrows(JpmException.class, () -> init(here, "."));
    }

    @Test
    void anEmptyFolderIsUsedButNotOneWithFilesOrAProject(@TempDir Path dir) {
        Fs.mkdirs(dir.resolve("empty"));
        assertEquals(0, init(dir, "empty"));
        assertEquals("empty", name(dir.resolve("empty")));
        JpmException again = assertThrows(JpmException.class, () -> init(dir, "empty"));
        assertTrue(again.getMessage().contains("empty/project.jsonc already exists"), again.getMessage());
        Fs.write(dir.resolve("busy/notes.txt"), "");
        JpmException busy = assertThrows(JpmException.class, () -> init(dir, "busy"));
        assertTrue(busy.getMessage().contains("not empty"), busy.getMessage());
        assertFalse(Files.exists(dir.resolve("busy/project.jsonc")));
        Fs.write(dir.resolve("file"), "");
        assertThrows(JpmException.class, () -> init(dir, "file"));
    }

    @Test
    void anExistingGitignoreGetsTheMissingEntries(@TempDir Path dir) {
        Fs.write(dir.resolve(".gitignore"), ".idea/\nout\n/dist\n");
        assertEquals(List.of(".cache/", ".env.local"), InitCommand.ignoreJpmFolders(dir));
        assertEquals(".idea/\nout\n/dist\n\n# jpm\n.cache/\n.env.local\n", Fs.read(dir.resolve(".gitignore")));
        assertEquals(List.of(), InitCommand.ignoreJpmFolders(dir));
    }

    @Test
    void aNewGitignoreHasThemAll(@TempDir Path dir) {
        InitCommand.ignoreJpmFolders(dir);
        assertEquals(".cache/\ndist/\n.env.local\n", Fs.read(dir.resolve(".gitignore")));
    }
}
