package dev.jpm.build;

import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * .env files: their syntax, and which of them wins.
 */
class EnvTest {
    @Test
    void parsesEnvFiles() {
        Map<String, String> m = new LinkedHashMap<>();
        Env.parse("""
                # comment
                A=1
                export B = two words # trailing
                C="quoted # not a comment"
                D='single'
                E=${A}-x
                """, m);
        assertEquals("1", m.get("A"));
        assertEquals("two words", m.get("B"));
        assertEquals("quoted # not a comment", m.get("C"));
        assertEquals("single", m.get("D"));
        assertEquals("1-x", m.get("E"));
    }

    @Test
    void envFileOrder(@TempDir Path dir) {
        Fs.write(dir.resolve(".env"), "A=base\nB=base\nC=base\n");
        Fs.write(dir.resolve(".env.production"), "B=prod\nC=prod\n");
        Fs.write(dir.resolve(".env.development"), "B=dev\n");
        Fs.write(dir.resolve(".env.local"), "C=local\n");
        Map<String, String> prod = Env.files(dir, Env.Mode.PRODUCTION);
        assertEquals(Map.of("A", "base", "B", "prod", "C", "local"), prod);
        assertEquals("dev", Env.files(dir, Env.Mode.DEVELOPMENT).get("B"));
    }
}
