package dev.jpm.api.log;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogTest {
    private static UnaryOperator<String> env(String... pairs) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put(pairs[i], pairs[i + 1]);
        return m::get;
    }

    @Test
    void colorOnATerminalUnlessSomethingSaysOtherwise() {
        assertTrue(Log.Color.decide(null, env(), true));
        assertFalse(Log.Color.decide(null, env(), false));
        assertFalse(Log.Color.decide(null, env("TERM", "dumb"), true));
        assertFalse(Log.Color.decide(null, env("NO_COLOR", "1"), true));
        assertTrue(Log.Color.decide(null, env("NO_COLOR", ""), true), "an empty NO_COLOR does not count");
        assertTrue(Log.Color.decide(null, env("FORCE_COLOR", "1"), false));
        assertFalse(Log.Color.decide(null, env("FORCE_COLOR", "0"), true));
    }

    @Test
    void theFlagWinsOverJpmColorWhichWinsOverTheRest() {
        assertTrue(Log.Color.decide(Log.Color.ALWAYS, env("NO_COLOR", "1", "JPM_COLOR", "0"), false));
        assertFalse(Log.Color.decide(Log.Color.NEVER, env("FORCE_COLOR", "1", "JPM_COLOR", "1"), true));
        assertTrue(Log.Color.decide(null, env("JPM_COLOR", "1", "NO_COLOR", "1"), false));
        assertFalse(Log.Color.decide(null, env("JPM_COLOR", "never", "FORCE_COLOR", "1"), true));
        assertFalse(Log.Color.decide(Log.Color.AUTO, env("JPM_COLOR", "auto", "NO_COLOR", "1"), true));
        assertNull(Log.Color.parse("sometimes"));
    }

    @Test
    void warningsAreOrangeWhereTheTerminalHas256Colors() {
        assertTrue(Log.Color.has256(env("TERM", "xterm-256color")));
        assertTrue(Log.Color.has256(env("COLORTERM", "truecolor")));
        assertFalse(Log.Color.has256(env("TERM", "xterm")));
    }

    @Test
    void verboseEnvironment() {
        assertEquals(Log.Level.INFO, Log.Level.fromVerboseEnv(null));
        assertEquals(Log.Level.INFO, Log.Level.fromVerboseEnv("0"));
        assertEquals(Log.Level.DEBUG, Log.Level.fromVerboseEnv("1"));
        assertEquals(Log.Level.DEBUG, Log.Level.fromVerboseEnv("yes"));
        assertEquals(Log.Level.TRACE, Log.Level.fromVerboseEnv("trace"));
    }

    @Test
    void ciLogsThatShowColorsGetThemWithoutATerminal() {
        assertTrue(Log.Color.decide(null, env("GITHUB_ACTIONS", "true"), false));
        assertTrue(Log.Color.decide(null, env("GITLAB_CI", "true"), false));
        assertFalse(Log.Color.decide(null, env("GITHUB_ACTIONS", "true", "NO_COLOR", "1"), false));
        assertFalse(Log.Color.decide(null, env("CI", "true"), false), "a CI that is not known to show colors");
        assertFalse(Log.Color.decide(null, env("TRAVIS", "false"), false));
        assertTrue(Log.Color.has256(env("GITHUB_ACTIONS", "true")), "orange in GitHub's log");
        assertTrue(Log.Color.has256(env("TERM_PROGRAM", "vscode")));
    }

    @Test
    void annotationsInGitHubActionsUnlessTurnedOff() {
        assertTrue(Log.annotations(env("GITHUB_ACTIONS", "true")));
        assertFalse(Log.annotations(env("GITHUB_ACTIONS", "true", "JPM_ANNOTATIONS", "0")));
        assertFalse(Log.annotations(env()));
        assertFalse(Log.annotations(env("GITLAB_CI", "true")));
    }

    @Test
    void annotationsEscapeWhatGitHubReads() {
        assertEquals(
                "::error file=a/project.jsonc,line=3,title=jpm::bad \"x\"",
                Log.annotation("error", "bad \"x\"", Path.of("a/project.jsonc"), 3)
        );
        assertEquals("::warning title=jpm::50%25 done%0Anext", Log.annotation("warning", "50% done\nnext", null, 0));
        assertEquals(
                "::error file=C%3A/w/a%2Cb.java,title=jpm::m",
                Log.annotation("error", "m", Path.of("C:/w/a,b.java"), 0)
        );
    }

    @Test
    void stackTracesWithoutPrintStackTrace() {
        IllegalStateException inner = new IllegalStateException("inner");
        RuntimeException outer = new RuntimeException("outer", inner);
        outer.addSuppressed(new IllegalArgumentException("closing"));
        String t = Log.stackTraceText(outer);
        assertTrue(t.startsWith("java.lang.RuntimeException: outer\n\tat "), t);
        assertTrue(t.contains("\tSuppressed: java.lang.IllegalArgumentException: closing\n"), t);
        assertTrue(t.contains("Caused by: java.lang.IllegalStateException: inner\n"), t);
        assertTrue(t.contains("stackTracesWithoutPrintStackTrace"), "frames name the methods");
    }

    @Test
    void annotationFilesAreRelativeToTheWorkspaceThroughSymlinks(@TempDir Path dir) throws Exception {
        Path real = Files.createDirectories(dir.resolve("real/ws"));
        Files.writeString(real.resolve("project.jsonc"), "{}");
        assertEquals(
                "::error file=project.jsonc,line=2,title=jpm::m",
                Log.annotation("error", "m", real.resolve("project.jsonc"), 2, real.toString())
        );
        Path link;
        try {
            link = Files.createSymbolicLink(dir.resolve("link"), real);
        } catch (IOException | UnsupportedOperationException e) {
            return;
        }
        assertEquals(
                "::error file=project.jsonc,line=2,title=jpm::m",
                Log.annotation("error", "m", real.resolve("project.jsonc"), 2, link.toString()),
                "as on macOS, where /var is /private/var"
        );
        assertEquals(
                "::error file=a/b.java,title=jpm::m",
                Log.annotation("error", "m", link.resolve("a/b.java"), 0, real.toString()),
                "a file that does not exist"
        );
    }

    @Test
    void progressBarsCountThingsOrBytes() {
        assertEquals("[============>           ] 2/4 modules: app", Log.render("modules", "app", 2, 4, false));
        assertEquals("[========================] 4/4 modules", Log.render("modules", null, 4, 4, false));
        assertEquals("[>                       ] 0/8 packages", Log.render("packages", null, 0, 8, false));
        assertEquals(
                "[======>                 ] 1.0/4.0 MB Temurin 21",
                Log.render("Temurin 21", null, 1 << 20, 4 << 20, true)
        );
    }

    @Test
    void withoutATotalOnlyTheCountShows() {
        assertEquals(
                "42 packages: com.google.guava:guava",
                Log.render("packages", "com.google.guava:guava", 42, 0, false)
        );
        assertEquals("2.5 MB Gradle 9.2", Log.render("Gradle 9.2", null, 5 << 19, 0, true));
    }

    @Test
    void whatTakesLongShowsForHowLong() {
        assertEquals("the Gradle build", Log.timed("the Gradle build", 1));
        assertEquals("the Gradle build (12s)", Log.timed("the Gradle build", 12));
        assertEquals("the Gradle build (2m 5s)", Log.timed("the Gradle build", 125));
    }

    @Test
    void aChildsOutputIsPassedOnUnchanged() {
        PrintStream stdout = System.out, stderr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out, true));
            System.setErr(new PrintStream(err, true));
            byte[] bytes = "\u001b[31mred\r\nnot ended".getBytes(StandardCharsets.UTF_8);
            Log.child(bytes, bytes.length, false);
            Log.child("xy".getBytes(StandardCharsets.UTF_8), 1, true);
        } finally {
            System.setOut(stdout);
            System.setErr(stderr);
        }
        assertEquals("\u001b[31mred\r\nnot ended", out.toString(StandardCharsets.UTF_8));
        assertEquals("x", err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theTerminalsWidthFromColumns() {
        assertEquals(132, Log.terminalColumns(env("COLUMNS", "132")));
    }
}
