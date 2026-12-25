package dev.jpm.lsp.impl;

import dev.jpm.maven.MavenRepo;
import dev.jpm.testing.Checkout;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Completion and hover in {@code project.jsonc}, at the {@code |} in each text.
 */
class ManifestAssistTest {
    private static final String SCHEMA = Fs.read(Checkout.root().resolve("cli/src/assets/dev/jpm/project.schema.json"));

    @TempDir
    Path dir;

    private Document doc(String text) {
        return new Document(dir.resolve("project.jsonc").toUri().toString(), "jsonc", 1, text.replace("|", ""));
    }

    private List<Object> complete(String text, boolean snippets) {
        return new ManifestAssist(SCHEMA, snippets).complete(doc(text), text.indexOf('|'));
    }

    private List<String> labels(String text) {
        return complete(text, true).stream().map(i -> (String) Rpc.at(i, "label")).toList();
    }

    private String accept(String text, String label, boolean snippets) {
        Object item = complete(text, snippets)
                .stream()
                .filter(i -> label.equals(Rpc.at(i, "label")))
                .findFirst()
                .orElseThrow();
        Document d = doc(text);
        Object range = Rpc.at(item, "textEdit", "range");
        return d.text.substring(0, d.offset(range, "start")) + Rpc.at(item, "textEdit", "newText")
                + d.text.substring(d.offset(range, "end"));
    }

    private String hover(String text) {
        Map<String, Object> h = new ManifestAssist(SCHEMA, true).hover(doc(text), text.indexOf('|'));
        return h == null ? null : (String) Rpc.at(h, "contents", "value");
    }

    @Test
    void offersTheFieldsThatAreNotThereYet() {
        List<String> top = labels("{\n  \"name\": \"a\",\n  |\n  \"java\": \"21\"\n}");
        assertTrue(top.containsAll(List.of("version", "runtime", "extension")), top.toString());
        assertFalse(top.contains("name") || top.contains("java"), top.toString());
        assertEquals(List.of("file", "schema", "affectsBuild"), labels("{ \"extension\": { \"settings\": { | } } }"));
        assertTrue(labels("{ \"extension\": { \"commands\": { \"lint\": { \"| } } } }").contains("requires"));
        assertEquals(
                List.of("argument", "repeatable", "description", "short", "breaks"),
                labels("{ \"extension\": { \"commands\": { \"lint\": { \"options\": { \"--fix\": {|} } } } } }")
        );
    }

    @Test
    void writesTheFieldWithItsValue() {
        assertEquals("{ \"version\": \"$0\" }", accept("{ \"ver|\" }", "version", true));
        assertEquals("{ \"version\": \"\" }", accept("{ ver| }", "version", false));
        assertEquals("{ \"runtime\": { $0 },\n\"name\": \"a\" }", accept("{ |\n\"name\": \"a\" }", "runtime", true));
        assertEquals("{ \"version\": \"1\" }", accept("{ \"vers|\": \"1\" }", "version", true));
        assertEquals("{ \"\\$schema\": \"$0\" }", accept("{ | }", "$schema", true));
        assertEquals("{ \"name\": \"$0\",\n \"java\": \"21\" }", accept("{ \"na|\n \"java\": \"21\" }", "name", true));
    }

    @Test
    void offersValues() {
        assertEquals(List.of("public", "internal"), labels("{ \"visibility\": \"|\" }"));
        assertEquals(List.of("true", "false"), labels("{ \"isolated\": | }"));
        assertTrue(labels("{ \"license\": \"|\" }").contains("MIT"));
        assertEquals("{ \"visibility\": \"internal\" }", accept("{ \"visibility\": \"pub|\" }", "internal", true));
        assertEquals(
                List.of("diagnostics", "formatting", "rangeFormatting", "codeActions"),
                labels("{ \"extension\": { \"lsp\": { \"features\": [\"diagnostics\", \"|\"] } } }")
        );
    }

    @Test
    void offersNothingWhereNothingFits() {
        for (String text : List.of(
                "|",
                "{ } |",
                "{ \"name\" | }",
                "{ // na|\n }",
                "{ /* | */ }",
                "{ \"nope\": { | } }",
                "[|"
        ))
            assertEquals(List.of(), labels(text), text);
    }

    @Test
    void offersVersionsJpmHasCachedWithoutAskingARepository(@TempDir Path tmp) {
        TestRepo repo = new TestRepo(tmp.resolve("repo"))
                .publish("org.example:money:1.0.0")
                .publish("org.example:money:1.10.0")
                .publish("org.example:money:1.9.0");
        System.setProperty("jpm.mavenCentral", repo.uri());
        String text = "{ \"name\": \"a\", \"runtime\": { \"org.example:money\": \"|\" } }";
        assertEquals(List.of(), labels(text), "nothing cached");
        new MavenRepo(List.of()).versions("org.example", "money");
        Fs.deleteTree(repo.root());
        assertEquals(List.of("1.10.0", "1.9.0", "1.0.0"), labels(text));
        assertEquals(
                List.of("1.10.0", "1.9.0", "1.0.0"),
                labels("{ \"test\": { \"org.example:money\": { \"version\": | } } }")
        );
        assertEquals(List.of(), labels("{ \"runtime\": { \"github:me/x\": \"|\" } }"));
    }

    @Test
    void explainsFieldsOnHover() {
        assertTrue(hover("{ \"ja|va\": \"21\" }").startsWith("**java**\n\nThe JDK the project builds and runs with"));
        assertTrue(hover("{ \"java\": \"2|1\" }").startsWith("**java**"));
        assertTrue(hover("{ \"extension\": { \"lsp\": { \"fil|es\": [] } } }")
                .startsWith("**extension.lsp.files**\n\nGlobs"));
        assertNull(hover("{ \"nope|\": 1 }"));
        assertNull(hover("{ | }"));
    }
}
