package dev.jpm.cli.impl;

import dev.jpm.toolchain.Jdk;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaCommandTest {
    private static final String HOME = System.getProperty("user.home");

    private static Jdk jdk(Path home, String dist, String version, boolean graal, boolean managed) {
        return new Jdk(home, Integer.parseInt(version.split("\\.")[0]), version, graal, dist, managed);
    }

    @Test
    void listsJdksInAlignedColumns() {
        Jdk graal = jdk(Path.of("/j/graalvm_community-21.0.2"), "graalvm_community", "21.0.2", true, true);
        Jdk tem = jdk(Path.of("/j/temurin-17.0.21"), "temurin", "17.0.21", false, true);
        Jdk sys = jdk(Path.of("/usr/lib/jvm/java-25-openjdk"), "openjdk", "25.0.5", false, false);
        List<String> rows = JavaCommand.listRows(List.of(graal, tem, sys), tem, sys);
        assertEquals(List.of(
                "  graalvm-21.0.2 native-image (jpm)  " + graal.home(),
                "* temurin-17.0.21 (jpm)              " + tem.home(),
                "  openjdk-25.0.5 (system, default)   " + sys.home()), rows);
    }

    @Test
    void explainsWhyAJdkIsNotRemoved() {
        Jdk ms = jdk(Path.of(HOME, ".jdks", "ms-25.0.3"), "microsoft", "25.0.3", false, false);
        Jdk sys = jdk(Path.of("/usr/lib/jvm/java-11-openjdk"), "openjdk", "11.0.33", false, false);
        List<Jdk> all = List.of(ms, sys);
        JpmException e = JavaCommand.notRemovable("ms-25.0.3", List.of(ms), all);
        assertTrue(e.getMessage().startsWith("ms-25.0.3 (microsoft-25.0.3) in " + ms.home() + " was not installed by jpm (IntelliJ downloaded it)"),
                e.getMessage());
        assertTrue(e.hint().contains("delete " + ms.home() + " yourself"), e.hint());
        e = JavaCommand.notRemovable("11", List.of(sys), all);
        assertTrue(e.hint().contains("package manager"), e.hint());
        e = JavaCommand.notRemovable("microsoft-25.0.4", List.of(), all);
        assertEquals("No JDK on this machine matches microsoft-25.0.4", e.getMessage());
        assertEquals("did you mean microsoft-25.0.3?", e.hint());
    }

    @Test
    void suggestsTheClosestJdk() {
        Jdk ms = jdk(Path.of(HOME, ".jdks", "ms-25.0.3"), "microsoft", "25.0.3", false, false);
        assertEquals("microsoft-25.0.3", JavaCommand.closestJdk("microsft-25.0.3", List.of(ms)));
        assertEquals("microsoft-25.0.3", JavaCommand.closestJdk("ms-25.0.2", List.of(ms)));
        assertNull(JavaCommand.closestJdk("zulu-99", List.of(ms)));
    }
}
