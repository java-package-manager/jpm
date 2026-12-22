package dev.jpm.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The names jpm's binary runs a command under: {@code jvm} and {@code jpmx}.
 */
class ProgramNamesTest {
    @Test
    void aLinkOrCopyRunsItsCommand() {
        assertEquals("jvm", Main.commandOf("jvm"));
        assertEquals("jvm", Main.commandOf("/home/me/.jpm/bin/jvm"));
        assertEquals("x", Main.commandOf("/home/me/.jpm/bin/jpmx"));
        assertEquals("x", Main.commandOf("C:\\Users\\me\\.jpm\\bin\\JPMX.EXE"));
        assertNull(Main.commandOf("jpm"));
        assertNull(Main.commandOf("jpmx-old"));
        assertNull(Main.commandOf(""));
        assertNull(Main.commandOf(null));
    }
}
