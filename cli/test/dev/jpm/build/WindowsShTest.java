package dev.jpm.build;

import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class WindowsShTest {
    @Test
    void findsTheShOfGitForWindows(@TempDir Path dir) {
        Path git = dir.resolve("Git");
        Fs.write(git.resolve("bin/sh.exe"), "");
        Fs.write(git.resolve("cmd/git.exe"), "");
        Fs.write(git.resolve("mingw64/bin/git.exe"), "");
        assertEquals(
                git.resolve("bin/sh.exe"),
                Scripts.shNextToGit(git.resolve("cmd/git.exe")),
                "git on PATH from Git/cmd"
        );
        assertEquals(git.resolve("bin/sh.exe"), Scripts.shNextToGit(git.resolve("mingw64/bin/git.exe")));
    }

    @Test
    void takesUsrBinWhenThereIsNoBin(@TempDir Path dir) {
        Path git = dir.resolve("PortableGit");
        Fs.write(git.resolve("usr/bin/sh.exe"), "");
        Fs.write(git.resolve("cmd/git.exe"), "");
        assertEquals(git.resolve("usr/bin/sh.exe"), Scripts.shNextToGit(git.resolve("cmd/git.exe")));
    }

    @Test
    void aGitWithoutShGivesNone(@TempDir Path dir) {
        Fs.write(dir.resolve("a/b/c/d/git.exe"), "");
        Fs.write(dir.resolve("bin/sh.exe"), "");
        assertNull(Scripts.shNextToGit(dir.resolve("a/b/c/d/git.exe")), "only the three folders above git are Git's");
    }

    @Test
    void aCommandThatIsNoPathIsNoScriptFile(@TempDir Path dir) {
        assertEquals(dir.resolve("gen.sh"), Scripts.scriptFile(dir, "gen.sh"));
        assertNull(Scripts.scriptFile(dir, "printf 'a\u0000b'"), "on Windows also a command with \" or |");
    }

    @Test
    void theShFileKeepsQuotesAndArgumentsWhole(@TempDir Path dir) {
        Path f = Scripts.shFile(dir, "printf '%s|' \"$(echo a b)\" x\"y\"", List.of("it's", "two words", "$HOME"));
        Exec.Result r = Exec.capture(dir, List.of("sh", f.toString()));
        assertEquals("a b|xy|it's|two words|$HOME|", r.out(), r.err());
        assertEquals(dir.resolve(".cache/scripts"), f.getParent());
    }
}
