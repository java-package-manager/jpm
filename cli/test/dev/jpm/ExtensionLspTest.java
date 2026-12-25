package dev.jpm;

import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code "lsp"} in an extension's manifest: the language server it has for {@code jpm lsp}.
 */
class ExtensionLspTest {
    private static Manifest.ExtensionDescriptor extension(String lsp) {
        return Manifest.parse(
                Path.of("project.jsonc"),
                "{ \"name\": \"lint\", \"extension\": {\n\"id\": \"me/lint\", \"native\": true"
                        + (lsp == null ? "" : ",\n\"lsp\": " + lsp) + " } }"
        ).extension;
    }

    @Test
    void declaresWhatItIsForAndWhatItDoes() {
        Manifest.ExtensionLsp lsp =
                extension("{ \"run\": [\"java:lint.Lsp\"], \"files\": [\"*.java\", \"config/**.yml\"],"
                        + " \"languages\": [\"kotlin\"], \"features\": [\"diagnostics\"] }")
                        .lsp();
        assertEquals(List.of("java:lint.Lsp"), lsp.run());
        assertEquals(List.of("diagnostics"), lsp.features());
        assertTrue(lsp.handles(Path.of("src/a/App.java"), "java"));
        assertTrue(lsp.handles(Path.of("config/a/b.yml"), "yaml"));
        assertFalse(lsp.handles(Path.of("b.yml"), "yaml"));
        assertTrue(lsp.handles(Path.of("build.kts"), "kotlin"));
        assertFalse(lsp.handles(Path.of("build.kts"), null));
    }

    @Test
    void itsClassIsBuiltNativelyToo() {
        assertEquals(
                List.of("lint.Lsp"),
                extension("{ \"run\": [\"java:lint.Lsp\"], \"files\": [\"*\"], \"features\": [\"formatting\"] }")
                        .javaMains()
        );
        assertNull(extension(null).lsp());
        assertEquals(List.of(), extension(null).javaMains());
    }

    @Test
    void mistakesAreErrorsAtTheirLine() {
        String run = "\"run\": [\"java:lint.Lsp\"]",
                files = "\"files\": [\"*.java\"]",
                features = "\"features\": [\"formatting\"]";
        for (String[] c : new String[][]{
            {"true", "must be an object"},
            {"{ " + files + ", " + features + " }", "needs a \"run\""},
            {"{ " + run + ", " + features + " }", "needs \"files\" or \"languages\""},
            {"{ " + run + ", " + files + " }", "needs \"features\""},
            {"{ " + run + ", " + files + ", \"features\": [\"rename\"] }", "not \"rename\""},
            {"{ " + run + ", \"files\": [\"[a\"], " + features + " }", "not \"[a\""},
            {"{ " + run + ", \"files\": [\"/etc/*\"], " + features + " }", "not \"/etc/*\""},
            {"{ " + run + ", " + files + ", " + features + ", \"port\": 1 }", "unknown field \"port\""}}) {
            JpmException e = assertThrows(JpmException.class, () -> extension(c[0]), c[0]);
            assertTrue(e.getMessage().contains(c[1]), e.getMessage());
            assertEquals(3, e.line(), c[0]);
        }
    }
}
