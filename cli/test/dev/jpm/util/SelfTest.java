package dev.jpm.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SelfTest {
    /**
     * An extension that `jpmx` runs calls `JPM_EXE build`, which must not become `jpm x build`.
     */
    @Test
    void childrenCallJpmNotACopyUnderAnotherName(@TempDir Path dir) {
        assertEquals(dir.resolve("jpmx"), Self.jpmBeside(dir.resolve("jpmx")), "without a jpm next to it");
        Fs.write(dir.resolve("jpm"), "");
        Fs.write(dir.resolve("jpm.exe"), "");
        assertEquals(dir.resolve("jpm"), Self.jpmBeside(dir.resolve("jpmx")));
        assertEquals(dir.resolve("jpm.exe"), Self.jpmBeside(dir.resolve("jvm.exe")));
        assertEquals(dir.resolve("jpm"), Self.jpmBeside(dir.resolve("jpm")));
        assertEquals(dir.resolve("other"), Self.jpmBeside(dir.resolve("other")));
    }
}
