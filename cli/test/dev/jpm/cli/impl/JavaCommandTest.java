package dev.jpm.cli.impl;

import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaCommandTest {
    private static final String HOME = System.getProperty("user.home");

    private static Jdk jdk(Path home, String dist, String version, boolean graal, boolean managed) {
        return new Jdk(home, Integer.parseInt(version.split("\\.")[0]), version, graal, dist, managed);
    }

    @Test
    void listsJdksAsATreeByFolder() {
        Jdk graal = jdk(Path.of("/j/graalvm_community-21.0.2"), "graalvm_community", "21.0.2", true, true);
        Jdk tem = jdk(Path.of("/j/temurin-17.0.21+9"), "temurin", "17.0.21", false, true);
        Jdk sys25 = jdk(Path.of("/usr/lib/jvm/java-25-openjdk"), "openjdk", "25.0.5", false, false);
        Jdk sys11 = jdk(Path.of("/usr/lib/jvm/java-11-openjdk"), "openjdk", "11.0.33", false, false);
        Jdk ij = jdk(Path.of(HOME, ".jdks", "ms-25.0.3"), "microsoft", "25.0.3", false, false);
        List<String> rows = JavaCommand.listRows(List.of(sys25, graal, tem, ij, sys11), sys11, sys25)
                .stream()
                .map(r -> r.replaceAll("\u001b\\[[0-9;]*m", ""))
                .toList();
        assertEquals(
                List.of(
                        Path.of("/j") + " (jpm)",
                        "├──   temurin-17.0.21                 temurin-17.0.21+9",
                        "└──   graalvm-21.0.2    native-image  graalvm_community-21.0.2",
                        Path.of("/usr/lib/jvm") + " (system)",
                        "├── * openjdk-11.0.33                 java-11-openjdk",
                        "└──   openjdk-25.0.5    (default)     java-25-openjdk",
                        "~" + File.separator + ".jdks (IntelliJ)",
                        "└──   microsoft-25.0.3                ms-25.0.3"
                ),
                rows
        );
    }

    @Test
    void marksJdksWithDebugSymbols() {
        Path home = Jdk.managedRoot().resolve("temurin-21.0.5");
        String javac = System.getProperty("os.name").toLowerCase().contains("win") ? "javac.exe" : "javac";
        Fs.write(home.resolve("bin").resolve(javac), "");
        Fs.write(home.resolve("release"), "IMPLEMENTOR=\"Eclipse Adoptium\"\nJAVA_VERSION=\"21.0.5\"\n");
        Fs.write(home.resolve(Jdk.METADATA), "temurin\n21.0.5\nhttps://x/jdk.tar.gz\n");
        Jdk plain = Jdk.probe(home);
        assertEquals(
                "└──   temurin-21.0.5  temurin-21.0.5",
                JavaCommand.listRows(List.of(plain), null, null).get(1).replaceAll("\u001b\\[[0-9;]*m", "")
        );
        Fs.write(
                home.resolve(Jdk.METADATA),
                "temurin\n21.0.5\nhttps://x/jdk.tar.gz\ndebug-symbols https://x/debugimage.tar.gz\n"
        );
        Jdk withSymbols = Jdk.probe(home);
        assertEquals(
                "└──   temurin-21.0.5  debug-symbols (default)  temurin-21.0.5",
                JavaCommand.listRows(List.of(withSymbols), null, withSymbols).get(1).replaceAll("\u001b\\[[0-9;]*m", "")
        );
    }

    @Test
    void explainsWhyAJdkIsNotRemoved() {
        Jdk ms = jdk(Path.of(HOME, ".jdks", "ms-25.0.3"), "microsoft", "25.0.3", false, false);
        Jdk sys = jdk(Path.of("/usr/lib/jvm/java-11-openjdk"), "openjdk", "11.0.33", false, false);
        List<Jdk> all = List.of(ms, sys);
        JpmException e = JavaCommand.notRemovable("ms-25.0.3", List.of(ms), all);
        assertTrue(
                e.getMessage().startsWith("ms-25.0.3 (microsoft-25.0.3) in " + ms.home()
                        + " was not installed by jpm (IntelliJ downloaded it)"),
                e.getMessage()
        );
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

    @Test
    void tellsJdksFromCommands() {
        assertTrue(JavaCommand.looksLikeSpec("21"));
        assertTrue(JavaCommand.looksLikeSpec("temurin-17"));
        assertTrue(JavaCommand.looksLikeSpec("graalvm"));
        assertFalse(JavaCommand.looksLikeSpec("java"));
        assertFalse(JavaCommand.looksLikeSpec("javac"));
        assertFalse(JavaCommand.looksLikeSpec("-jar"));
        assertFalse(JavaCommand.looksLikeSpec("dist/app.jar"));
        assertFalse(JavaCommand.looksLikeSpec("mvn"));
    }
}
