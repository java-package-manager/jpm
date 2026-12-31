package dev.jpm.build.impl;

import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestProgressTest {
    private static String events(String text) {
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    @Test
    void theEventsAreCounted() {
        TestProgress p = new TestProgress();
        assertEquals("starting the test JVM", p.text());
        p.read(events("t 3\ns CartTest adds()\nd 1\ns CartTest größer()\nd"));
        assertEquals(3, p.total());
        assertEquals(1, p.done());
        assertEquals("CartTest größer()", p.text());
        p.read(events(" 1\nf\nt 2\nd 3\n"));
        assertEquals(5, p.total());
        assertEquals(5, p.done());
        assertEquals("1 failed, CartTest größer()", p.text());
    }

    @Test
    void theEncodingOfTheTerminalIsNotForOutputThatGoesElsewhere() {
        String before = System.getProperty("stdout.encoding");
        System.setProperty("stdout.encoding", "Cp1252");
        try {
            assertEquals(List.of("java", "Main"), TestProgress.relayed(List.of("java", "Main"), null));
        } finally {
            if (before == null) System.clearProperty("stdout.encoding");
            else System.setProperty("stdout.encoding", before);
        }
    }

    @Test
    void theListenerReportsEachTest(@TempDir Path dir) {
        List<Path> cp = Stream.of(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(Path::of)
                .toList();
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Path listener = TestProgress.listener(jdk, cp);
        assertEquals(listener, TestProgress.listener(jdk, cp));
        Path events = dir.resolve("events");
        String test = "dev.jpm.build.TestSelectionTest";
        Exec.Result r = Exec.capture(
                dir,
                List.of(
                        jdk.java(),
                        "-Djpm.test.progress=" + events,
                        "-cp",
                        System.getProperty("java.class.path") + File.pathSeparator + listener,
                        "org.junit.platform.console.ConsoleLauncher",
                        "execute",
                        "--disable-banner",
                        "--select-class=" + test
                )
        );
        assertTrue(r.ok(), r.out() + r.err());
        List<String> lines = Fs.read(events).lines().toList();
        assertEquals("t 3", lines.getFirst());
        assertTrue(lines.contains("s TestSelectionTest classesAndMethodsAreSelectedByName()"), lines.toString());
        assertEquals(3, lines.stream().filter("d 1"::equals).count());
    }

    @Test
    void withoutTheLauncherThereIsNoListener(@TempDir Path dir) {
        assertNull(TestProgress.listener(Toolchain.require(JavaSpec.any()), List.of(dir)));
        assertTrue(Fs.files(Fs.home().resolve("cache").resolve("test-progress"), "").isEmpty());
        assertTrue(Files.isDirectory(dir));
    }
}
