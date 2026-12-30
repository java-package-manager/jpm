package dev.jpm.lsp;

import dev.jpm.Manifest;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.testing.Checkout;
import dev.jpm.testing.LspClient;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The language server with extensions that behave and extensions that do not ({@link FakeExtension}), each a real
 * process.
 */
class LanguageServerTest {
    private static final LanguageServer.Limits PATIENT =
            new LanguageServer.Limits(Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(60), 2);

    @TempDir
    Path dir;

    private final List<LanguageServer.Provider> providers = new ArrayList<>();
    private final BlockingQueue<String> described = new LinkedBlockingQueue<>();
    private final AtomicInteger starts = new AtomicInteger();
    private LspClient client;
    private PipedOutputStream toServer;
    private CompletableFuture<Integer> exit;

    private Path root() {
        return dir.toAbsolutePath().normalize();
    }

    private String uri(String file) {
        return root().resolve(file).toUri().toString();
    }

    private void extension(String name, String behavior, String... features) {
        Manifest.ExtensionLsp lsp =
                new Manifest.ExtensionLsp(List.of("x"), List.of("*.txt"), List.of(), List.of(features));
        List<String> command = List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1",
                "-cp",
                System.getProperty("java.class.path"),
                FakeExtension.class.getName(),
                behavior,
                name
        );
        providers.add(new LanguageServer.Provider("me/" + name, root(), lsp, () -> {
            starts.incrementAndGet();
            return new InstalledExtension.Launch(command, Map.of());
        }));
    }

    private void start(LanguageServer.Limits limits) throws IOException {
        toServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(toServer, 1 << 16), clientIn = new PipedInputStream(1 << 16);
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        LanguageServer.Host host = new LanguageServer.Host(
                "1.2.3",
                () -> Fs.read(Checkout.root().resolve("cli/src/assets/dev/jpm/project.schema.json")),
                folder -> providers,
                new LanguageServer.JavaProjects() {
                    @Override
                    public boolean write(Path folder, boolean sources) {
                        described.add(root().relativize(folder) + (sources ? "with sources" : ""));
                        return false;
                    }

                    @Override
                    public List<Path> compile(Path folder) {
                        return List.of(folder.resolve("kotlin-classes"));
                    }
                }
        );
        exit = new CompletableFuture<>();
        Thread t = new Thread(
                () -> exit.complete(LanguageServer.run(serverIn, serverOut, root(), host, limits)),
                "server"
        );
        t.setDaemon(true);
        t.start();
        client = new LspClient(clientIn, toServer);
    }

    @AfterEach
    void stop() throws Exception {
        if (toServer == null) return;
        toServer.close();
        exit.get(30, TimeUnit.SECONDS);
    }

    private Object format(String file) {
        return client.call(
                "textDocument/formatting",
                Map.of("textDocument", Map.of("uri", uri(file)), "options", Map.of("tabSize", 4))
        );
    }

    private int formatting(String file) {
        return client.request(
                "textDocument/formatting",
                Map.of("textDocument", Map.of("uri", uri(file)), "options", Map.of("tabSize", 4))
        );
    }

    private Map<String, Object> actions(String file) {
        return Map.of(
                "textDocument",
                Map.of("uri", uri(file)),
                "range",
                LspClient.range(0, 0, 0),
                "context",
                Map.of("diagnostics", List.of())
        );
    }

    private static List<Object> inserted(String text) {
        return List.of(Map.of(
                "range",
                Map.of(
                        "start",
                        Map.of("line", number(0), "character", number(0)),
                        "end",
                        Map.of("line", number(0), "character", number(0))
                ),
                "newText",
                text
        ));
    }

    private static Object number(int n) {
        return BigDecimal.valueOf(n);
    }

    @Test
    void lifecycle() throws Exception {
        start(PATIENT);
        assertEquals(-32002, client.errorOf("textDocument/hover", Map.of()));
        Map<String, Object> capabilities = client.initialize(root().toUri().toString());
        assertEquals("utf-16", capabilities.get("positionEncoding"));
        assertFalse(capabilities.containsKey("documentFormattingProvider"), "nothing formats");
        assertFalse(capabilities.containsKey("codeActionProvider"));
        assertEquals(-32600, client.errorOf("initialize", Map.of()));
        assertEquals(-32601, client.errorOf("textDocument/rename", Map.of()));
        assertEquals(-32602, client.errorOf("textDocument/hover", Map.of()));
        client.raw("{ nope");
        assertEquals(
                -32700,
                LspClient.code(client.await("parse error", m -> m.containsKey("id") && m.get("id") == null))
        );
        client.raw("[]");
        assertEquals(
                -32600,
                LspClient.code(client.await("invalid request", m -> m.containsKey("id") && m.get("id") == null))
        );
        client.notify("no/such", Map.of());
        client.notify("textDocument/didChange", Map.of());
        assertNull(client.call("shutdown", Map.of()));
        assertEquals(-32600, client.errorOf("textDocument/hover", Map.of()));
        client.notify("exit", Map.of());
        assertEquals(0, exit.get(30, TimeUnit.SECONDS));
    }

    @Test
    void endsWhenTheEditorDoes() throws Exception {
        extension("a", "good", "diagnostics");
        start(PATIENT);
        client.initialize(root().toUri().toString());
        client.open(uri("a.txt"), "text", "x");
        client.diagnostics(uri("a.txt"), "a: x");
        long child = ProcessHandle.current()
                .children()
                .filter(p -> p.info().commandLine().orElse("").contains("FakeExtension"))
                .map(ProcessHandle::pid)
                .findFirst()
                .orElse(-1L);
        toServer.close();
        assertEquals(1, exit.get(30, TimeUnit.SECONDS));
        if (child > 0)
            assertFalse(ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false), "the extension ended too");
    }

    @Test
    void validatesTheManifestAsItIsTyped() throws Exception {
        start(PATIENT);
        client.initialize(root().toUri().toString());
        String manifest = uri("project.jsonc");
        client.open(manifest, "jsonc", "{ \"name\": \"a\", \"runtim\": {} }");
        client.diagnostics(manifest, "unknown field \"runtim\" (did you mean \"runtime\"?)");
        client.notify(
                "textDocument/didChange",
                Map.of(
                        "textDocument",
                        Map.of("uri", manifest, "version", 2),
                        "contentChanges",
                        List.of(Map.of("range", LspClient.range(0, 22, 22), "text", "e"))
                )
        );
        client.diagnostics(manifest);
        Object hover = client.call(
                "textDocument/hover",
                Map.of("textDocument", Map.of("uri", manifest), "position", Map.of("line", 0, "character", 4))
        );
        assertTrue(hover.toString().contains("**name**"), hover.toString());
        assertNull(client.call("textDocument/formatting", Map.of("textDocument", Map.of("uri", manifest))));
    }

    @Test
    void mergesExtensionsAndFormatsWithTheFirst() throws Exception {
        extension("lint", "good", "diagnostics", "codeActions");
        extension("one", "good", "diagnostics", "formatting", "codeActions");
        extension("two", "good", "formatting");
        start(PATIENT);
        Map<String, Object> capabilities = client.initialize(root().toUri().toString());
        assertTrue((Boolean) capabilities.get("documentFormattingProvider"));
        assertFalse(capabilities.containsKey("documentRangeFormattingProvider"));
        assertEquals(0, starts.get(), "nothing is started before a file needs it");
        client.open(uri("a.txt"), "text", "x");
        client.diagnostics(uri("a.txt"), "lint: x", "one: x");
        client.change(uri("a.txt"), 2, "y");
        client.diagnostics(uri("a.txt"), "lint: y", "one: y");
        assertEquals(inserted("one"), format("a.txt"));
        List<?> actions = (List<?>) client.call("textDocument/codeAction", actions("a.txt"));
        assertEquals(List.of("lint", "one"), actions.stream().map(a -> ((Map<?, ?>) a).get("title")).toList());
        Map<?, ?> resolved = (Map<?, ?>) client.call("codeAction/resolve", actions.get(1));
        assertEquals(Map.of("changes", Map.of("of", "one")), resolved.get("edit"));
        client.notify("textDocument/didSave", Map.of("textDocument", Map.of("uri", uri("a.txt"))));
        client.diagnostics(uri("a.txt"), "lint: saved y", "one: saved y");
        client.notify("textDocument/didClose", Map.of("textDocument", Map.of("uri", uri("a.txt"))));
        client.diagnostics(uri("a.txt"));
        assertEquals(3, starts.get(), "each runs once, whatever is asked of it");
    }

    @Test
    void filesAnExtensionIsNotForDoNotReachIt() throws Exception {
        extension("one", "good", "diagnostics", "formatting");
        start(PATIENT);
        client.initialize(root().toUri().toString());
        client.open(uri("a.md"), "markdown", "x");
        client.open(root().getParent().resolve("outside.txt").toUri().toString(), "text", "x");
        client.open("untitled:a.txt", "text", "x");
        assertNull(format("a.md"));
        assertEquals(0, starts.get());
    }

    @Test
    void aBrokenExtensionLeavesTheOthersAlone() throws Exception {
        extension("exits", "exits", "diagnostics", "codeActions");
        extension("babbles", "babbles", "diagnostics", "codeActions");
        extension("malformed", "malformed", "diagnostics", "codeActions");
        extension("cannot", "cannot", "codeActions");
        extension("fine", "good", "diagnostics", "formatting", "codeActions");
        start(PATIENT);
        client.initialize(root().toUri().toString());
        client.open(uri("a.txt"), "text", "x");
        client.diagnostics(uri("a.txt"), "fine: x");
        assertEquals(inserted("fine"), format("a.txt"));
        client.log("me/exits stopped: it ended (exit 3); it failed 3 times and is not started again");
        client.log("me/babbles stopped: it wrote what is not LSP: message without a Content-Length header; it failed 3 "
                + "times");
        List<?> actions = (List<?>) client.call("textDocument/codeAction", actions("a.txt"));
        assertEquals(List.of("cannot", "fine"), actions.stream().map(a -> ((Map<?, ?>) a).get("title")).toList());
    }

    @Test
    void aCrashedExtensionIsStartedAgainWithTheOpenFiles() throws Exception {
        extension("one", "crashes", "diagnostics", "formatting");
        start(PATIENT);
        client.initialize(root().toUri().toString());
        client.open(uri("a.txt"), "text", "x");
        client.open(uri("b.txt"), "text", "y");
        client.diagnostics(uri("a.txt"), "one: x");
        client.diagnostics(uri("b.txt"), "one: y");
        client.change(uri("b.txt"), 2, "crash");
        client.log("the language server of me/one stopped: it ended (exit 4); starting it again");
        client.diagnostics(uri("a.txt"));
        client.change(uri("b.txt"), 3, "z");
        client.diagnostics(uri("a.txt"), "one: x");
        client.diagnostics(uri("b.txt"), "one: z");
        assertEquals(inserted("one"), format("b.txt"));
    }

    @Test
    void aFormatterThatFailsIsAnError() throws Exception {
        extension("one", "malformed", "formatting");
        extension("two", "good", "formatting");
        start(PATIENT);
        client.initialize(root().toUri().toString());
        client.open(uri("a.txt"), "text", "x");
        assertEquals(-32803, LspClient.code(client.response(formatting("a.txt"))));
    }

    @Test
    void aSilentExtensionTimesOutWhileTheRestGoesOn() throws Exception {
        extension("silent", "silent", "formatting", "codeActions");
        extension("fine", "good", "diagnostics", "codeActions");
        start(new LanguageServer.Limits(Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(4), 2));
        client.initialize(root().toUri().toString());
        client.open(uri("a.txt"), "text", "x");
        client.diagnostics(uri("a.txt"), "fine: x");
        int slow = formatting("a.txt");
        List<?> actions = (List<?>) client.call("textDocument/codeAction", actions("a.txt"));
        assertEquals(List.of("fine"), actions.stream().map(a -> ((Map<?, ?>) a).get("title")).toList());
        Map<String, Object> failed = client.response(slow);
        assertEquals(-32803, LspClient.code(failed));
        assertTrue(
                failed.toString().contains("me/silent: it did not answer textDocument/formatting in 4 s"),
                failed.toString()
        );
    }

    @Test
    void cancelledRequestsAreAnsweredAtOnce() throws Exception {
        extension("silent", "silent", "formatting");
        extension("deaf", "deaf", "diagnostics");
        start(PATIENT);
        client.initialize(root().toUri().toString());
        client.open(uri("a.txt"), "text", "x".repeat(1 << 20));
        int id = formatting("a.txt");
        client.notify("$/cancelRequest", Map.of("id", id));
        assertEquals(-32800, LspClient.code(client.response(id)));
        client.notify("$/cancelRequest", Map.of("id", 999));
        assertEquals(-32601, client.errorOf("textDocument/rename", Map.of()));
    }

    @Test
    void theProjectIsDescribedToJavaOnlyForEditorsThatAsk() throws Exception {
        start(PATIENT);
        client.initialize(root().toUri().toString());
        client.open(uri("project.jsonc"), "jsonc", "{}");
        client.notify("textDocument/didSave", Map.of("textDocument", Map.of("uri", uri("project.jsonc"))));
        assertNull(described.poll(500, TimeUnit.MILLISECONDS));
    }

    @Test
    void theProjectIsDescribedToJavaAgainWhenItChanges() throws Exception {
        start(PATIENT);
        client.call(
                "initialize",
                Map.of(
                        "rootUri",
                        root().toUri().toString(),
                        "initializationOptions",
                        Map.of("eclipseFiles", true),
                        "capabilities",
                        Map.of("workspace", Map.of("didChangeWatchedFiles", Map.of("dynamicRegistration", true)))
                )
        );
        assertEquals("", described.poll(30, TimeUnit.SECONDS), "first without waiting for sources");
        assertEquals("with sources", described.poll(30, TimeUnit.SECONDS));
        client.notify("initialized", Map.of());
        client.await("the watchers", m -> "client/registerCapability".equals(m.get("method")));
        client.notify("workspace/didChangeWatchedFiles", Map.of("changes", List.of()));
        assertEquals("with sources", described.poll(30, TimeUnit.SECONDS));
        client.open(uri("project.jsonc"), "jsonc", "{}");
        client.notify("textDocument/didSave", Map.of("textDocument", Map.of("uri", uri("project.jsonc"))));
        assertEquals("with sources", described.poll(30, TimeUnit.SECONDS));
    }

    @Test
    void theClassesOfOtherLanguagesAreCompiledWhenTheirSourcesAreSaved() throws Exception {
        start(PATIENT);
        client.call(
                "initialize",
                Map.of(
                        "rootUri",
                        root().toUri().toString(),
                        "initializationOptions",
                        Map.of("otherClasses", true),
                        "capabilities",
                        Map.of()
                )
        );
        Object folders = List.of(root().resolve("kotlin-classes").toString());
        for (boolean saved : List.of(false, true)) {
            if (saved) {
                client.open(uri("A.kt"), "kotlin", "class A");
                client.notify("textDocument/didSave", Map.of("textDocument", Map.of("uri", uri("A.kt"))));
            }
            Map<String, Object> told = client.await("the classes", m -> "jpm/classesChanged".equals(m.get("method")));
            assertEquals(folders, ((Map<?, ?>) told.get("params")).get("folders"));
        }
    }
}
