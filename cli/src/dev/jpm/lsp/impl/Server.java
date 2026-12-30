package dev.jpm.lsp.impl;

import dev.jpm.Manifest;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.api.protocol.Frames;
import dev.jpm.lsp.LanguageServer;
import dev.jpm.util.Exec;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;

public final class Server {
    private enum State {
        NEW, INITIALIZING, RUNNING, SHUTDOWN
    }

    private record Pending(Object id, Map<Connection, Connection.Call> calls) {
    }

    private static final long SETTLE_MILLIS = 150, STOP_MILLIS = 2000, JAVA_STARTS_MILLIS = 3000;
    private static final String FORMATTING = "formatting",
            RANGE_FORMATTING = "rangeFormatting",
            CODE_ACTIONS = "codeActions";
    private static final String CLASSES_CHANGED = "jpm/classesChanged";
    private static final List<String> OTHER_LANGUAGES = List.of(".kt", ".groovy", ".scala");
    private static final String OWNER = "jpmExtension", DATA = "data";

    private final InputStream in;
    private final OutputStream out;
    private final Path cwd;
    private final LanguageServer.Host host;
    private final LanguageServer.Limits limits;
    private final BlockingQueue<Runnable> inbox = new LinkedBlockingQueue<>();
    private final ScheduledExecutorService timers = executor("jpm-lsp-timer"),
            checks = executor("jpm-lsp-check"),
            java = executor("jpm-lsp-java");
    private final Map<String, Document> documents = new LinkedHashMap<>();
    private final Map<Object, Pending> pending = new HashMap<>();
    private final Diagnostics diagnostics = new Diagnostics((uri, list) -> send(
            Rpc.notification("textDocument/publishDiagnostics", Map.of("uri", uri, "diagnostics", list))
    ));
    private volatile List<ExtensionServer> extensions = List.of();
    private ManifestAssist assist;
    private State state = State.NEW;
    private ScheduledFuture<?> check, describing, compiling;
    private final long started = System.nanoTime();
    private Path javaFolder, compiledFolder;
    private boolean watch, tellClasses;
    private Integer exit;

    public Server(InputStream in, OutputStream out, Path cwd, LanguageServer.Host host, LanguageServer.Limits limits) {
        this.in = in;
        this.out = out;
        this.cwd = cwd;
        this.host = host;
        this.limits = limits;
    }

    private static ScheduledExecutorService executor(String name) {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    public int run() {
        Thread reader = new Thread(this::read, "jpm-lsp-reader");
        reader.setDaemon(true);
        reader.start();
        Log.configure(null, Log.Color.NEVER);
        Log.sink((level, message) -> send(
                Rpc.notification(
                        "window/logMessage",
                        Map.of("type", switch (level) {
                            case ERROR -> 1;
                            case WARN -> 2;
                            case INFO -> 3;
                            default -> 4;
                        }, "message", message)
                )
        ));
        Thread killer = new Thread(() -> extensions.forEach(ExtensionServer::kill));
        Exec.hooksOnSignals();
        Runtime.getRuntime().addShutdownHook(killer);
        try {
            while (exit == null) {
                try {
                    inbox.take().run();
                } catch (RuntimeException e) {
                    Log.debug(Log.stackTraceText(e));
                }
            }
            return exit;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        } finally {
            stop();
            Log.sink(null);
            unhook(killer);
        }
    }

    private static void unhook(Thread killer) {
        try {
            Runtime.getRuntime().removeShutdownHook(killer);
        } catch (IllegalStateException e) {
            Log.debug("jpm lsp ends with its process");
        }
    }

    private void stop() {
        List<Connection> running = extensions.stream()
                .map(ExtensionServer::shutdown)
                .filter(Objects::nonNull)
                .toList();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_MILLIS);
        for (Connection c : running) c.stop(deadline);
        timers.shutdownNow();
        checks.shutdownNow();
        java.shutdownNow();
    }

    private void read() {
        try {
            String text;
            while ((text = Frames.read(in)) != null) {
                try {
                    Object message = Jsonc.parse(text);
                    inbox.add(() -> handle(message));
                } catch (RuntimeException e) {
                    send(Rpc.error(null, Rpc.PARSE_ERROR, "not JSON: " + e.getMessage()));
                }
            }
        } catch (IOException e) {
            Log.debug("jpm lsp: " + e.getMessage());
        }
        inbox.add(this::disconnected);
    }

    private void disconnected() {
        if (exit == null) exit = state == State.SHUTDOWN ? 0 : 1;
    }

    private void send(Map<String, Object> message) {
        try {
            Frames.write(out, Jsonc.write(message));
        } catch (IOException e) {
            inbox.add(this::disconnected);
        }
    }

    private static Object key(Object id) {
        return id instanceof Number n ? n.toString() : List.of(String.valueOf(id));
    }

    private void handle(Object message) {
        Object id = Rpc.at(message, "id");
        boolean request = message instanceof Map<?, ?> m && m.containsKey("id");
        if (!(Rpc.at(message, "method") instanceof String method)) {
            boolean response = request && (Rpc.at(message, "result") != null || Rpc.at(message, "error") != null);
            if (!response) send(Rpc.error(id, Rpc.INVALID_REQUEST, "not a request: no \"method\""));
            return;
        }
        Object params = Rpc.at(message, "params");
        if (!request) {
            if (method.equals("exit")) disconnected();
            else if (state == State.RUNNING) notified(method, params);
            return;
        }
        try {
            answer(id, method, params);
        } catch (Rpc.Failure e) {
            send(Rpc.error(id, e.code, e.getMessage()));
        } catch (RuntimeException e) {
            Log.debug(Log.stackTraceText(e));
            send(Rpc.error(id, Rpc.INTERNAL_ERROR, "unexpected failure in jpm: " + e));
        }
    }

    private void answer(Object id, String method, Object params) {
        if (state == State.SHUTDOWN)
            throw new Rpc.Failure(Rpc.INVALID_REQUEST, "the server is shutting down; only exit is accepted");
        if (method.equals("initialize")) {
            if (state != State.NEW) throw new Rpc.Failure(Rpc.INVALID_REQUEST, "the server is already initialized");
            initialize(id, params);
            return;
        }
        if (state != State.RUNNING) throw new Rpc.Failure(Rpc.NOT_INITIALIZED, "the first request must be initialize");
        switch (method) {
            case "shutdown" -> {
                state = State.SHUTDOWN;
                send(Rpc.result(id, null));
            }
            case "textDocument/completion" -> {
                Document d = document(params);
                send(Rpc.result(id, d.manifest() ? assist.complete(d, d.offset(params, "position")) : List.of()));
            }
            case "textDocument/hover" -> {
                Document d = document(params);
                send(Rpc.result(id, d.manifest() ? assist.hover(d, d.offset(params, "position")) : null));
            }
            case "textDocument/formatting" -> format(id, method, params, FORMATTING);
            case "textDocument/rangeFormatting" -> format(id, method, params, RANGE_FORMATTING);
            case "textDocument/codeAction" -> codeActions(id, method, params);
            case "codeAction/resolve" -> resolve(id, method, params);
            default -> throw new Rpc.Failure(Rpc.METHOD_NOT_FOUND, "no method \"" + method + "\"");
        }
    }

    private void notified(String method, Object params) {
        switch (method) {
            case "$/cancelRequest" -> cancel(Rpc.at(params, "id"));
            case "textDocument/didOpen" -> {
                Document d = new Document(
                        Rpc.text(params, "textDocument", "uri"),
                        Rpc.text(params, "textDocument", "languageId"),
                        Rpc.number(params, "textDocument", "version"),
                        Rpc.text(params, "textDocument", "text")
                );
                documents.put(d.key, d);
                diagnostics.opened(d.uri);
                extensions.forEach(e -> e.open(d));
                if (d.manifest()) checkManifests();
            }
            case "textDocument/didChange" -> {
                Document d = document(params)
                        .changed(Rpc.number(params, "textDocument", "version"), Rpc.list(params, "contentChanges"));
                documents.put(d.key, d);
                extensions.forEach(e -> e.change(d));
                if (d.manifest()) checkManifests();
            }
            case "textDocument/didSave" -> {
                Document d = document(params);
                extensions.forEach(e -> e.save(d));
                checkManifests();
                if (d.manifest()) describeSoon();
                if (OTHER_LANGUAGES.stream().anyMatch(d.uri::endsWith)) compileSoon();
            }
            case "textDocument/didClose" -> {
                Document d = document(params);
                documents.remove(d.key);
                extensions.forEach(e -> e.close(d));
                diagnostics.closed(d.uri);
                if (d.manifest()) checkManifests();
            }
            case "workspace/didChangeWatchedFiles" -> {
                extensions.forEach(e -> e.send(method, params));
                checkManifests();
                describeSoon();
            }
            case "initialized" -> watchProject();
            default -> Log.trace("ignored " + method);
        }
    }

    private Document document(Object params) {
        String uri = Rpc.text(params, "textDocument", "uri");
        Document d = documents.get(Document.key(uri));
        if (d == null) throw new Rpc.Failure(Rpc.INVALID_PARAMS, uri + " is not open");
        return d;
    }

    private void initialize(Object id, Object params) {
        state = State.INITIALIZING;
        if (Rpc.at(params, "processId") instanceof Number pid)
            ProcessHandle.of(pid.longValue()).ifPresent(p -> p.onExit().thenRun(() -> inbox.add(this::disconnected)));
        Object client = Rpc.at(params, "capabilities");
        assist = new ManifestAssist(
                host.schema().get(),
                Boolean.TRUE.equals(Rpc.at(client, "textDocument", "completion", "completionItem", "snippetSupport"))
        );
        Path folder = folder(params);
        if (Boolean.TRUE.equals(Rpc.at(params, "initializationOptions", "eclipseFiles"))) {
            javaFolder = folder;
            watch = Boolean.TRUE.equals(Rpc.at(client, "workspace", "didChangeWatchedFiles", "dynamicRegistration"));
            java.execute(() -> describe(false));
            java.execute(() -> describe(true));
        }
        tellClasses = Boolean.TRUE.equals(Rpc.at(params, "initializationOptions", "otherClasses"));
        if (tellClasses || javaFolder != null) {
            compiledFolder = folder;
            java.execute(this::compile);
        }
        CompletableFuture<List<LanguageServer.Provider>> loading = new CompletableFuture<>();
        Thread loader = new Thread(() -> {
            try {
                loading.complete(host.providers().apply(folder));
            } catch (RuntimeException e) {
                loading.completeExceptionally(e);
            }
        }, "jpm-lsp-load");
        loader.setDaemon(true);
        loader.start();
        loading.orTimeout(limits.load().toMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((found, e) -> inbox.add(() -> initialized(id, client, found, e)));
    }

    private Path folder(Object params) {
        Object first = Rpc.at(params, "workspaceFolders") instanceof List<?> l && !l.isEmpty()
                ? Rpc.at(l.getFirst(), "uri")
                : null;
        Object uri = Rpc.at(params, "rootUri") instanceof String root ? root : first;
        Path p = uri instanceof String s ? Document.path(s) : null;
        if (p != null) return p;
        return Rpc.at(params, "rootPath") instanceof String s ? Path.of(s).toAbsolutePath().normalize() : cwd;
    }

    private void initialized(Object id, Object client, List<LanguageServer.Provider> providers, Throwable failure) {
        if (state != State.INITIALIZING) return;
        if (failure != null) Log.warn("the extensions could not be read, so only project.jsonc is served: " + failure);
        List<ExtensionServer> all = new ArrayList<>();
        for (LanguageServer.Provider p : providers == null ? List.<LanguageServer.Provider>of() : providers)
            all.add(new ExtensionServer(
                    p,
                    all.size(),
                    limits,
                    extensionParams(p, client),
                    timers,
                    inbox::add,
                    diagnostics
            ));
        extensions = List.copyOf(all);
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("positionEncoding", "utf-16");
        capabilities.put(
                "textDocumentSync",
                Map.of("openClose", true, "change", 2, "save", Map.of("includeText", false))
        );
        capabilities.put("completionProvider", Map.of("triggerCharacters", List.of("\"")));
        capabilities.put("hoverProvider", true);
        if (offered(FORMATTING)) capabilities.put("documentFormattingProvider", true);
        if (offered(RANGE_FORMATTING)) capabilities.put("documentRangeFormattingProvider", true);
        if (offered(CODE_ACTIONS)) {
            boolean literals = Rpc.at(client, "textDocument", "codeAction", "codeActionLiteralSupport") != null;
            capabilities.put("codeActionProvider", literals ? Map.of("resolveProvider", true) : true);
        }
        state = State.RUNNING;
        send(Rpc.result(
                id,
                Map.of("capabilities", capabilities, "serverInfo", Map.of("name", "jpm", "version", host.version()))
        ));
    }

    private boolean offered(String feature) {
        return extensions.stream().anyMatch(e -> e.offers(feature));
    }

    private Map<String, Object> extensionParams(LanguageServer.Provider p, Object client) {
        Map<String, Object> textDocument = new LinkedHashMap<>();
        for (String name : List.of(
                "synchronization",
                "publishDiagnostics",
                "formatting",
                "rangeFormatting",
                "codeAction"
        )) {
            if (!(Rpc.at(client, "textDocument", name) instanceof Map<?, ?> m)) continue;
            Map<Object, Object> copy = new LinkedHashMap<>(m);
            copy.remove("dynamicRegistration");
            textDocument.put(name, copy);
        }
        Map<String, Object> workspace = new LinkedHashMap<>();
        if (Rpc.at(client, "workspace", "workspaceEdit") instanceof Map<?, ?> edit)
            workspace.put("workspaceEdit", edit);
        String uri = p.root().toUri().toString();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("processId", ProcessHandle.current().pid());
        out.put("clientInfo", Map.of("name", "jpm", "version", host.version()));
        out.put("rootUri", uri);
        out.put("workspaceFolders", List.of(Map.of("uri", uri, "name", String.valueOf(p.root().getFileName()))));
        out.put(
                "capabilities",
                Map.of(
                        "general",
                        Map.of("positionEncodings", List.of("utf-16")),
                        "textDocument",
                        textDocument,
                        "workspace",
                        workspace
                )
        );
        return out;
    }

    private void format(Object id, String method, Object params, String feature) {
        Document d = document(params);
        ExtensionServer first = extensions.stream()
                .filter(e -> e.offers(feature) && e.has(d))
                .findFirst()
                .orElse(null);
        if (first == null) {
            send(Rpc.result(id, null));
            return;
        }
        ask(id, List.of(first), method, params, answers -> {
            Answer a = answers.getFirst();
            if (a.failure() != null)
                throw new Rpc.Failure(Rpc.REQUEST_FAILED, first.provider.id() + ": " + a.failure());
            if (documents.get(d.key) != d)
                throw new Rpc.Failure(Rpc.CONTENT_MODIFIED, "the file changed while it was formatted");
            if (a.result() != null && !(a.result() instanceof List<?> l && l.stream().allMatch(Rpc::isEdit)))
                throw new Rpc.Failure(
                        Rpc.REQUEST_FAILED,
                        first.provider.id() + " answered with something other than text edits"
                );
            return a.result();
        });
    }

    private void codeActions(Object id, String method, Object params) {
        Document d = document(params);
        List<ExtensionServer> asked = extensions.stream()
                .filter(e -> e.offers(CODE_ACTIONS) && e.has(d))
                .toList();
        ask(id, asked, method, params, answers -> {
            List<Object> all = new ArrayList<>();
            for (Answer a : answers) {
                if (a.failure() != null) Log.debug("no code actions of " + a.from().provider.id() + ": " + a.failure());
                if (!(a.result() instanceof List<?> actions)) continue;
                for (Object action : actions) {
                    if (Rpc.at(action, "title") instanceof String && Rpc.at(action, "command") == null)
                        all.add(a.resolves() ? owned(a.from(), (Map<?, ?>) action) : action);
                }
            }
            return all;
        });
    }

    private static Map<Object, Object> owned(ExtensionServer owner, Map<?, ?> action) {
        Map<Object, Object> out = new LinkedHashMap<>(action);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put(OWNER, owner.provider.id());
        if (action.containsKey(DATA)) data.put(DATA, action.get(DATA));
        out.put(DATA, data);
        return out;
    }

    private void resolve(Object id, String method, Object action) {
        Object owner = Rpc.at(action, DATA, OWNER);
        ExtensionServer e = extensions.stream()
                .filter(x -> x.provider.id().equals(owner))
                .findFirst()
                .orElse(null);
        if (e == null || !(action instanceof Map<?, ?> given)) {
            send(Rpc.result(id, action));
            return;
        }
        Map<Object, Object> own = new LinkedHashMap<>(given);
        own.remove(DATA);
        if (Rpc.at(action, DATA) instanceof Map<?, ?> data && data.containsKey(DATA)) own.put(DATA, data.get(DATA));
        ask(id, List.of(e), method, own, answers -> {
            Answer a = answers.getFirst();
            if (a.failure() != null) throw new Rpc.Failure(Rpc.REQUEST_FAILED, e.provider.id() + ": " + a.failure());
            if (!(a.result() instanceof Map<?, ?> resolved))
                throw new Rpc.Failure(Rpc.REQUEST_FAILED, e.provider.id() + " answered without a code action");
            return owned(e, resolved);
        });
    }

    private record Answer(ExtensionServer from, Object result, String failure, boolean resolves) {
    }

    private void ask(
            Object id,
            List<ExtensionServer> asked,
            String method,
            Object params,
            Function<List<Answer>, Object> merge
    ) {
        Map<Connection, Connection.Call> calls = new LinkedHashMap<>();
        List<CompletableFuture<Answer>> answers = new ArrayList<>();
        for (ExtensionServer e : asked) {
            Connection c = e.connect();
            if (c == null) {
                answers.add(CompletableFuture.completedFuture(
                        new Answer(e, null, "its language server is not running", false)
                ));
                continue;
            }
            Connection.Call call = c.request(method, params);
            calls.put(c, call);
            answers.add(
                    call.result().handle((r, x) -> new Answer(e, r, x == null ? null : x.getMessage(), c.resolves()))
            );
        }
        Pending p = new Pending(id, calls);
        pending.put(key(id), p);
        CompletableFuture.allOf(answers.toArray(CompletableFuture[]::new)).whenComplete((v, x) -> inbox.add(() -> {
            if (!pending.remove(key(id), p)) return;
            try {
                send(Rpc.result(id, merge.apply(answers.stream().map(CompletableFuture::join).toList())));
            } catch (Rpc.Failure e) {
                send(Rpc.error(id, e.code, e.getMessage()));
            }
        }));
    }

    private void cancel(Object id) {
        Pending p = pending.remove(key(id));
        if (p == null) return;
        p.calls().forEach((connection, call) -> connection.cancel(call.id()));
        send(Rpc.error(p.id(), Rpc.CANCELLED, "cancelled"));
    }

    private void watchProject() {
        if (!watch) return;
        List<Object> watchers = Stream.of(Manifest.FILE, Manifest.LOCK)
                .map(name -> (Object) Map.of("globPattern", "**/" + name))
                .toList();
        Map<String, Object> registration = Map.of(
                "id",
                "jpm-project",
                "method",
                "workspace/didChangeWatchedFiles",
                "registerOptions",
                Map.of("watchers", watchers)
        );
        send(Rpc.request("jpm-project", "client/registerCapability", Map.of("registrations", List.of(registration))));
    }

    private void describeSoon() {
        if (javaFolder == null) return;
        if (describing != null) describing.cancel(false);
        describing = java.schedule(() -> describe(true), SETTLE_MILLIS, TimeUnit.MILLISECONDS);
    }

    private void describe(boolean sources) {
        try {
            boolean created = host.java().write(javaFolder, sources);
            if (!created || System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(JAVA_STARTS_MILLIS)) return;
            String text = "jpm described new modules to the Java language server: restart it if it does not find them";
            send(Rpc.notification("window/showMessage", Map.of("type", 3, "message", text)));
        } catch (JpmException e) {
            Log.warn("the Java language server keeps what it knew of this project: " + e.getMessage());
        } catch (RuntimeException e) {
            Log.warn("the project could not be described to the Java language server: " + e);
            Log.debug(Log.stackTraceText(e));
        }
    }

    private void compileSoon() {
        if (compiledFolder == null) return;
        if (compiling != null) compiling.cancel(false);
        compiling = java.schedule(this::compile, SETTLE_MILLIS, TimeUnit.MILLISECONDS);
    }

    private void compile() {
        try {
            List<Path> changed = host.java().compile(compiledFolder);
            if (tellClasses && !changed.isEmpty())
                send(Rpc.notification(
                        CLASSES_CHANGED,
                        Map.of("folders", changed.stream().map(Path::toString).toList())
                ));
        } catch (JpmException e) {
            Log.info("Java sees the Kotlin, Groovy and Scala classes of the last build that worked: " + e.getMessage());
        } catch (RuntimeException e) {
            Log.warn("the Kotlin, Groovy and Scala sources could not be compiled for Java: " + e);
            Log.debug(Log.stackTraceText(e));
        }
    }

    private void checkManifests() {
        if (check != null) check.cancel(false);
        check = timers.schedule(() -> inbox.add(this::checkNow), SETTLE_MILLIS, TimeUnit.MILLISECONDS);
    }

    private void checkNow() {
        List<Document> open = documents.values().stream().filter(Document::manifest).toList();
        Map<Path, String> unsaved = new HashMap<>();
        for (Document d : open) unsaved.put(d.path, d.text);
        for (Document d : open) {
            checks.execute(() -> {
                try {
                    List<Object> found = ManifestProblems.of(d, unsaved);
                    inbox.add(() -> {
                        if (documents.get(d.key) == d) diagnostics.set(d.uri, Diagnostics.OWN, found);
                    });
                } catch (RuntimeException e) {
                    Log.debug("checking " + d.path + ": " + Log.stackTraceText(e));
                }
            });
        }
    }
}
