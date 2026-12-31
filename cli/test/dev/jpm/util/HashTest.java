package dev.jpm.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HashTest {
    @Test
    void aCachedHashFollowsTheFile(@TempDir Path dir) {
        Path f = dir.resolve("a.jar");
        Fs.write(f, "one");
        assertEquals(Hash.sha256(f), Hash.cached(f));
        Fs.write(f, "two");
        assertEquals(Hash.sha256(f), Hash.cached(f));
    }
}
