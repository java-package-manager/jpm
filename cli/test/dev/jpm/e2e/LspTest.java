package dev.jpm.e2e;

import dev.jpm.testing.LspClient;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An editor's session with {@code jpm lsp} over its real stdin and stdout, in a project that declares the extension in
 * {@code fixtures/lsp-extension} twice, once for each word it flags.
 */
@Tag("e2e")
@Execution(ExecutionMode.CONCURRENT)
class LspTest {
    private Process process;

    private LspClient start(Session s) throws IOException {
        List<String> cmd = new ArrayList<>(Session.binary());
        cmd.addAll(List.of("lsp", "--stdio"));
        ProcessBuilder pb =
                new ProcessBuilder(cmd).directory(s.project.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().keySet().removeIf(k -> k.startsWith("JPM_"));
        pb.environment().putAll(s.env());
        process = pb.start();
        return new LspClient(process.getInputStream(), process.getOutputStream());
    }

    @AfterEach
    void stop() {
        if (process != null) Session.stop(process);
    }

    private static void extension(Path tmp, String name, String word) {
        extension(tmp, name, word, "1.0.0", "");
    }

    /**
     * Releases a version of the extension {@code me/<name>}, which flags {@code word}, with {@code fields} in its manifest.
     */
    private static void extension(Path tmp, String name, String word, String version, String fields) {
        Path to = tmp.resolve("git/me").resolve(name), from = Session.FIXTURES.resolve("lsp-extension");
        boolean first = !Files.exists(to);
        for (String file : List.of("src/words/Lsp.java", "src/words/Json.java", "project.jsonc")) {
            String text = new String(bytes(from.resolve(file)), StandardCharsets.UTF_8);
            Fs.write(
                    to.resolve(file),
                    file.equals("project.jsonc")
                            ? text.replace("me/words", "me/" + name)
                                    .replace("TODO", word)
                                    .replace("1.0.0", version)
                                    .replaceFirst("\\{", "{" + fields)
                            : text
            );
        }
        if (first) git(to, "init", "-q", "-b", "main");
        git(to, "add", "-A");
        git(to, "commit", "-qm", version);
        git(to, "tag", version);
    }

    private static void git(Path dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of(
                "git",
                "-c",
                "user.name=e2e",
                "-c",
                "user.email=e2e@example.com",
                "-c",
                "commit.gpgsign=false",
                "-c",
                "tag.gpgsign=false"
        ));
        cmd.addAll(List.of(args));
        Exec.Result r = Exec.capture(dir, cmd);
        assertEquals(0, r.exit(), r.err());
    }

    private static byte[] bytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, Object> at(String uri, Object... more) {
        Map<String, Object> params = new LinkedHashMap<>(Map.of("textDocument", Map.of("uri", uri)));
        for (int i = 0; i < more.length; i += 2) params.put((String) more[i], more[i + 1]);
        return params;
    }

    private static List<Object> titles(Object actions) {
        return ((List<?>) actions)
                .stream()
                .map(a -> (Object) ((Map<?, ?>) a).get("title"))
                .toList();
    }

    @Test
    void anEditorsSession(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        extension(tmp, "todo", "TODO");
        extension(tmp, "fixme", "FIXME");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Path manifest = s.project.resolve("project.jsonc");
        Fs.write(
                manifest,
                "{\n  \"name\": \"app\",\n  \"java\": \"21\",\n  \"extensions\": { \"github:me/todo\": \"1.0.0\", "
                        + "\"github:me/fixme\": \"1.0.0\" }\n}\n"
        );
        String installed = s.jpm("install");
        assertFalse(installed.contains("error"), installed);

        LspClient editor = start(s);
        Map<String, Object> capabilities = editor.initialize(s.project.toUri().toString());
        assertTrue((Boolean) capabilities.get("documentFormattingProvider"));
        assertTrue((Boolean) capabilities.get("documentRangeFormattingProvider"));
        assertTrue(capabilities.containsKey("codeActionProvider"));

        String project = manifest.toUri().toString();
        editor.open(project, "jsonc", "{\n  \"name\": \"app\",\n  \"jva\": \"21\"\n}\n");
        Object problem = editor.diagnostics(project, "unknown field \"jva\" (did you mean \"java\"?)").getFirst();
        assertEquals("2:2-2:13", LspClient.place(problem));
        editor.change(project, 2, "{\n  \"name\": \"app\",\n  \"ja\n}\n");
        editor.diagnostics(project, "Newline in string");
        Map<?, ?> offered =
                editor.call(
                        "textDocument/completion",
                        at(project, "position", Map.of("line", 2, "character", 5))
                ) instanceof List<?> items
                        ? (Map<?, ?>) items.stream()
                                .filter(i -> "java".equals(((Map<?, ?>) i).get("label")))
                                .findFirst()
                                .orElseThrow()
                        : Map.of();
        assertEquals("\"java\": \"\"", ((Map<?, ?>) offered.get("textEdit")).get("newText"));

        String notes = s.project.resolve("notes.txt").toUri().toString();
        editor.open(notes, "plaintext", "TODO one  \nü FIXME two \n");
        List<Object> found = editor.diagnostics(notes, "TODO found", "FIXME found");
        assertEquals("1:2-1:7", LspClient.place(found.get(1)));
        editor.log("me/todo: flags TODO");

        Map<String, Object> options = Map.of("tabSize", 4, "insertSpaces", true);
        assertEquals(2, ((List<?>) editor.call("textDocument/formatting", at(notes, "options", options))).size());
        assertEquals(
                1,
                ((List<?>) editor.call(
                        "textDocument/rangeFormatting",
                        at(notes, "options", options, "range", LspClient.range(1, 0, 3))
                ))
                        .size()
        );

        List<?> actions = (List<?>) editor.call(
                "textDocument/codeAction",
                at(notes, "range", LspClient.range(1, 2, 2), "context", Map.of("diagnostics", List.of(found.get(1))))
        );
        assertEquals(List.of("Remove every TODO", "Remove FIXME", "Remove every FIXME"), titles(actions));
        Map<?, ?> resolved = (Map<?, ?>) editor.call("codeAction/resolve", actions.getLast());
        Map<?, ?> changes = (Map<?, ?>) ((Map<?, ?>) resolved.get("edit")).get("changes");
        assertEquals("1:2-1:7", LspClient.place(((List<?>) changes.get(notes)).getFirst()));

        editor.change(notes, 2, "crash");
        try {
            editor.log("the language server of me/todo stopped: it ended (exit 7); starting it again");
        } catch (AssertionError e) {
            throw new AssertionError(
                    "jpm lsp "
                            + (process.waitFor(5, TimeUnit.SECONDS)
                                    ? "ended with exit code " + process.exitValue()
                                    : "still runs"),
                    e
            );
        }
        editor.change(notes, 3, "TODO again");
        editor.diagnostics(notes, "TODO found");

        editor.notify("textDocument/didClose", at(notes));
        editor.diagnostics(notes);
        assertEquals(-32601, editor.errorOf("textDocument/definition", at(notes)));
        editor.call("shutdown", Map.of());
        List<ProcessHandle> children = process.descendants().toList();
        editor.notify("exit", Map.of());
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        for (ProcessHandle child : children) child.onExit().get(10, TimeUnit.SECONDS);
    }

    private static void declares(Session s, String version) {
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"java\": \"21\",\n  \"extensions\": { \"github:me/words\": \"" + version
                        + "\" }\n}\n"
        );
    }

    @Test
    void onlyTheProjectsExtensionsRun(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        extension(tmp, "words", "TODO", "1.0.0", "");
        extension(tmp, "words", "FIXME", "2.0.0", "");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        s.jpm("add", "-g", "github:me/words@1.0.0");
        declares(s, "2.0.0");
        String notes = s.project.resolve("notes.txt").toUri().toString();

        LspClient before = start(s);
        assertFalse(
                before.initialize(s.project.toUri().toString()).containsKey("documentFormattingProvider"),
                "the global version does not stand in"
        );
        before.log(
                "the extension github:me/words is not installed: run `jpm install`, then restart the language server"
        );
        Session.stop(process);

        s.jpm("install");
        LspClient after = start(s);
        after.initialize(s.project.toUri().toString());
        after.open(notes, "plaintext", "TODO FIXME\n");
        assertEquals(1, after.diagnostics(notes, "FIXME found").size());
        Session.stop(process);

        Fs.write(s.project.resolve("project.jsonc"), "{\n  \"name\": \"app\",\n  \"java\": \"21\"\n}\n");
        LspClient none = start(s);
        assertFalse(
                none.initialize(s.project.toUri().toString()).containsKey("documentFormattingProvider"),
                "a global extension is for jpm x"
        );
    }

    @Test
    void anExtensionsOwnRepositoriesHaveItsDependencies(@TempDir Path tmp) throws Exception {
        TestRepo repo = new TestRepo(tmp.resolve("own-repository")).publish("g:dep:1.0.0");
        Session s = new Session(tmp);
        extension(
                tmp,
                "words",
                "TODO",
                "1.0.0",
                " \"repositories\": [\"" + repo.uri() + "\"], \"runtime\": { \"g:dep\": \"1.0.0\" },"
        );
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        declares(s, "1.0.0");
        String installed = s.jpm("install");
        assertFalse(installed.contains("error"), installed);
        LspClient editor = start(s);
        editor.initialize(s.project.toUri().toString());
        String notes = s.project.resolve("notes.txt").toUri().toString();
        editor.open(notes, "plaintext", "TODO\n");
        editor.diagnostics(notes, "TODO found");
    }

    @Test
    void endsWhenItsInputDoes(@TempDir Path tmp) throws Exception {
        LspClient editor = start(new Session(tmp));
        editor.initialize(tmp.resolve("project").toUri().toString());
        process.getOutputStream().close();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(1, process.exitValue());
    }

    @Test
    void theProjectIsDescribedToJava(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Path manifest = s.project.resolve("project.jsonc"),
                app = s.project.resolve("app"),
                lib = s.project.resolve("lib");
        Fs.write(manifest, "{\n  \"name\": \"shop\",\n  \"java\": \"21\",\n  \"workspace\": [\"app\", \"lib\"]\n}\n");
        Fs.write(app.resolve("project.jsonc"), "{\n  \"name\": \"app\"\n}\n");
        Fs.write(lib.resolve("project.jsonc"), "{\n  \"name\": \"lib\"\n}\n");
        Fs.write(app.resolve("src/app/Main.java"), "package app;\n\nclass Main {\n}\n");
        Fs.write(lib.resolve("src/lib/Lib.java"), "package lib;\n\nclass Lib {\n}\n");
        git(s.project, "init", "-q");

        LspClient editor = start(s);
        editor.call(
                "initialize",
                Map.of(
                        "rootUri",
                        s.project.toUri().toString(),
                        "initializationOptions",
                        Map.of("eclipseFiles", true),
                        "capabilities",
                        Map.of()
                )
        );
        editor.notify("initialized", Map.of());
        Path classpath = app.resolve(".classpath");
        awaitText(classpath, "path=\"src\"");
        awaitText(lib.resolve(".project"), "<name>lib</name>");
        assertFalse(Fs.read(classpath).contains("path=\"/lib\""));

        Fs.write(
                app.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"runtime\": { \"workspace:lib\": \"*\" }\n}\n"
        );
        editor.notify("workspace/didChangeWatchedFiles", Map.of("changes", List.of()));
        awaitText(classpath, "path=\"/lib\"");
        Exec.Result status = Exec.capture(s.project, List.of("git", "status", "--porcelain", "-uall"));
        assertFalse(status.out().contains(".classpath") || status.out().contains(".settings"), status.out());
    }

    private static void awaitText(Path file, String text) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(file) || !Fs.read(file).contains(text)) {
            assertTrue(System.nanoTime() < end, file + " never said " + text);
            Thread.sleep(50);
        }
    }
}
