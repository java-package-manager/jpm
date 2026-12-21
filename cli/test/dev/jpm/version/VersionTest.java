package dev.jpm.version;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionTest {
    private static int cmp(String a, String b) {
        return Integer.signum(Version.of(a).compareTo(Version.of(b)));
    }

    @Test
    void ordersLikeMaven() {
        assertEquals(0, cmp("1.0", "1.0.0"));
        assertEquals(0, cmp("1.0-final", "1"));
        assertEquals(-1, cmp("1.0-alpha", "1.0-beta"));
        assertEquals(-1, cmp("1.0-rc1", "1.0"));
        assertEquals(-1, cmp("1.0-SNAPSHOT", "1.0"));
        assertEquals(1, cmp("1.0-sp1", "1.0"));
        assertEquals(-1, cmp("1.9", "1.10"));
        assertEquals(1, cmp("1.0.1", "1.0-beta"));
        assertEquals(1, cmp("33.0.0-jre", "32.1.3-jre"));
        assertEquals(0, cmp("v1.2.3", "1.2.3"));
        assertEquals(0, cmp("1.2.3+abc", "1.2.3"));
        assertTrue(Version.of("2.0.0-M1").isPreRelease());
        assertFalse(Version.of("33.0.0-jre").isPreRelease());
    }
}
