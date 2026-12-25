package dev.jpm.lsp.impl;

import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The problems of an unsaved {@code project.jsonc}: jpm's own validation, each at the text it is about.
 */
class ManifestProblemsTest {
    @TempDir
    Path dir;

    private Document doc(String file, String text) {
        return new Document(dir.toAbsolutePath().normalize().resolve(file).toUri().toString(), "jsonc", 1, text);
    }

    private static List<String> problems(Document d, Document... others) {
        Map<Path, String> unsaved = new HashMap<>(Map.of(d.path, d.text));
        for (Document o : others) unsaved.put(o.path, o.text);
        return ManifestProblems.of(d, unsaved)
                .stream()
                .map(p -> {
                    Object range = Rpc.at(p, "range");
                    return d.text.substring(d.offset(range, "start"), d.offset(range, "end"))
                            + " | " + Rpc.at(p, "message");
                })
                .toList();
    }

    @Test
    void readsTheUnsavedTextAndNeedsNoFile() {
        assertEquals(List.of(), problems(doc("project.jsonc", "{ \"name\": \"a\" }")));
        assertEquals(
                List.of("\"runtim\": {} | unknown field \"runtim\" (did you mean \"runtime\"?)"),
                problems(doc("project.jsonc", "{\n  \"name\": \"a\", \"runtim\": {}, \"version\": \"1\"\n}"))
        );
    }

    @Test
    void rangesCountUtf16Units() {
        Document d = doc("project.jsonc", "{ \"description\": \"\uD83D\uDE00\", \"nam\": \"a\" }");
        Object range = Rpc.at(ManifestProblems.of(d, Map.of(d.path, d.text)).getFirst(), "range");
        assertEquals(
                Map.of("start", Map.of("line", 0, "character", 23), "end", Map.of("line", 0, "character", 33)),
                range
        );
    }

    @Test
    void syntaxErrorsAreWhereReadingStopped() {
        assertEquals(
                List.of("x | Unexpected character 'x'"),
                problems(doc("project.jsonc", "{\r\n  \"name\": x\r\n}"))
        );
        assertEquals(1, problems(doc("project.jsonc", "{ \"name\": ")).size());
        assertEquals(1, problems(doc("project.jsonc", "")).size());
        assertEquals(1, problems(doc("project.jsonc", "{ \"name\": \"\\uZZZZ\" }")).size());
    }

    @Test
    void warningsOfJpmCheckAreIncluded() {
        List<String> found = problems(
                doc("project.jsonc", "{\n  \"name\": \"a\",\n  \"license\": \"MTI\",\n  \"sources\": [\"gen\"]\n}")
        );
        assertTrue(
                found.stream().anyMatch(p -> p.startsWith("\"license\": \"MTI\" | \"MTI\" is not an SPDX license id")),
                found.toString()
        );
        assertTrue(
                found.stream()
                        .anyMatch(p -> p.contains("\"sources\": [\"gen\"] | the source folder gen does not exist")),
                found.toString()
        );
    }

    @Test
    void aModuleIsCheckedWithItsUnsavedWorkspace() {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"root\", \"workspace\": [\"a\"] }");
        Fs.write(dir.resolve("a/project.jsonc"), "{ \"name\": \"a\" }");
        Fs.write(dir.resolve("b/project.jsonc"), "{ \"name\": \"b\" }");
        Document module = doc("a/project.jsonc", "{\n\"name\": \"a\",\n\"runtime\": { \"workspace:b\": \"*\" }\n}");
        assertEquals(
                List.of("\"workspace:b\": \"*\" | no workspace module named \"b\" (the modules are a)"),
                problems(module)
        );
        Document root = doc("project.jsonc", "{ \"name\": \"root\", \"workspace\": [\"a\", \"b\"] }");
        assertEquals(List.of(), problems(module, root));
        assertEquals(List.of(), problems(root, module));
        Document broken = doc("project.jsonc", "{ \"name\": \"root\", \"workspace\": 1 }");
        assertEquals(List.of(), problems(module, broken), "the root's error is shown in the root");
        assertEquals(1, problems(broken, module).size());
    }
}
