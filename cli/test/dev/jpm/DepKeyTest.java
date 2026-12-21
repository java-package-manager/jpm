package dev.jpm;

import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DepKeyTest {
    @Test
    void depKeys() {
        assertEquals("com.google.guava:guava", DepKey.parse("com.google.guava:guava").toString());
        DepKey g = DepKey.parse("github:user/repo/api");
        assertTrue(g.isGit());
        assertEquals("api", g.module());
        assertEquals("github:user/repo", g.repoKey().toString());
        assertThrows(JpmException.class, () -> DepKey.parse("guava"));
        assertThrows(JpmException.class, () -> DepKey.parse("a:b:1.0"));
        assertThrows(JpmException.class, () -> DepKey.parse("github:user"));
    }

    @Test
    void classifiers() {
        DepKey natives = DepKey.parse("org.lwjgl:lwjgl:natives-linux");
        assertEquals("natives-linux", natives.classifier());
        assertEquals("org.lwjgl:lwjgl:natives-linux", natives.toString());
    }
}
