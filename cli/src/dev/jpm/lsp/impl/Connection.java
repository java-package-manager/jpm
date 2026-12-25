package dev.jpm.lsp.impl;

import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.api.protocol.Frames;
import dev.jpm.lsp.LanguageServer;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.util.JpmException;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

final class Connection {
    interface Listener {
        void diagnostics(Connection from, Object params);

        void closed(Connection from, String reason);
    }

    record Call(int id, CompletableFuture<Object> result) {
    }

    private static final class Message {
        final String method;
        final Map<String, Object> json;
        final Document document;

        Message(String method, Map<String, Object> json, Document document) {
            this.method = method;
            this.json = json;
            this.document = document;
        }
    }

    private static final String CHANGE = "textDocument/didChange", SAVE = "textDocument/didSave";
    private static final Map<String, String> CAPABILITIES = Map.of(
            "textDocument/formatting",
            "documentFormattingProvider",
            "textDocument/rangeFormatting",
            "documentRangeFormattingProvider",
            "textDocument/codeAction",
            "codeActionProvider"
    );
    private static final int SILENT = 3;

    private final LanguageServer.Provider provider;
    private final LanguageServer.Limits limits;
    private final Object initialize;
    private final ScheduledExecutorService timers;
    private final Listener listener;
    private final LinkedBlockingDeque<Message> outbox = new LinkedBlockingDeque<>();
    private final Map<Integer, CompletableFuture<Object>> pending = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger(), unanswered = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile Process process;
    private volatile Object capabilities;

    Connection(
            LanguageServer.Provider provider,
            LanguageServer.Limits limits,
            Object initialize,
            ScheduledExecutorService timers,
            Listener listener
    ) {
        this.provider = provider;
        this.limits = limits;
        this.initialize = initialize;
        this.timers = timers;
        this.listener = listener;
    }

    void start() {
        thread("write", this::serve);
    }

    private void thread(String what, Runnable run) {
        Thread t = new Thread(run, "jpm-lsp-" + what + " " + provider.id());
        t.setDaemon(true);
        t.start();
    }

    void open(Document d) {
        send(
                "textDocument/didOpen",
                Map.of(
                        "textDocument",
                        Map.of("uri", d.uri, "languageId", d.language, "version", d.version, "text", d.text)
                ),
                d
        );
    }

    void change(Document d) {
        Message last = outbox.peekLast();
        if (last != null && last.method.equals(CHANGE) && last.document.key.equals(d.key))
            outbox.removeLastOccurrence(last);
        send(
                CHANGE,
                Map.of(
                        "textDocument",
                        Map.of("uri", d.uri, "version", d.version),
                        "contentChanges",
                        List.of(Map.of("text", d.text))
                ),
                d
        );
    }

    void save(Document d) {
        send(SAVE, new LinkedHashMap<>(Map.of("textDocument", Map.of("uri", d.uri))), d);
    }

    void close(Document d) {
        send("textDocument/didClose", Map.of("textDocument", Map.of("uri", d.uri)), d);
    }

    void send(String method, Object params, Document d) {
        outbox.add(new Message(method, Rpc.notification(method, params), d));
    }

    Call request(String method, Object params) {
        int id = ids.incrementAndGet();
        CompletableFuture<Object> result = new CompletableFuture<>();
        pending.put(id, result);
        outbox.add(new Message(method, Rpc.request(id, method, params), null));
        if (closed.get()) fail(id, "it is not running");
        ScheduledFuture<?> timeout =
                timers.schedule(() -> timeout(id, method), limits.request().toMillis(), TimeUnit.MILLISECONDS);
        result.whenComplete((r, e) -> timeout.cancel(false));
        return new Call(id, result);
    }

    private void timeout(int id, String method) {
        if (!fail(id, "it did not answer " + method + " in " + seconds(limits.request().toMillis()))) return;
        cancel(id);
        if (capabilities != null && unanswered.incrementAndGet() >= SILENT)
            close("it did not answer " + SILENT + " requests in a row");
    }

    private static String seconds(long millis) {
        return millis % 1000 == 0 ? millis / 1000 + " s" : millis + " ms";
    }

    void cancel(int id) {
        CompletableFuture<Object> f = pending.remove(id);
        if (f != null) f.cancel(false);
        if (outbox.removeIf(m -> m.json.containsKey("method") && Integer.valueOf(id).equals(m.json.get("id")))) return;
        send("$/cancelRequest", Map.of("id", id), null);
    }

    private boolean fail(int id, String message) {
        CompletableFuture<Object> f = pending.remove(id);
        return f != null && f.completeExceptionally(new JpmException(message));
    }

    private void serve() {
        try {
            InstalledExtension.Launch launch = provider.launch().get();
            if (closed.get()) return;
            Log.debug("$ " + String.join(" ", launch.command()));
            ProcessBuilder pb = new ProcessBuilder(launch.command()).directory(provider.root().toFile());
            pb.environment().remove("JPM_AS");
            pb.environment().putAll(launch.env());
            Process p = pb.start();
            process = p;
            if (closed.get()) {
                kill(p);
                return;
            }
            thread("read", () -> read(p));
            thread("log", () -> log(p));
            OutputStream to = new BufferedOutputStream(p.getOutputStream());
            handshake(to);
            while (!closed.get()) {
                Message m = outbox.take();
                if (wanted(m)) Frames.write(to, Jsonc.write(m.json));
            }
        } catch (IOException e) {
            close(process == null ? "it could not be started: " + e.getMessage() : ended(process));
        } catch (TimeoutException e) {
            close("it did not answer initialize in " + seconds(limits.start().toMillis()));
        } catch (ExecutionException e) {
            close(e.getCause().getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close("interrupted");
        } catch (RuntimeException e) {
            close(e instanceof JpmException ? e.getMessage() : e.toString());
        }
    }

    private void handshake(OutputStream to)
            throws IOException, InterruptedException, ExecutionException, TimeoutException {
        int id = ids.incrementAndGet();
        CompletableFuture<Object> answer = new CompletableFuture<>();
        pending.put(id, answer);
        if (closed.get()) return;
        Frames.write(to, Jsonc.write(Rpc.request(id, "initialize", initialize)));
        Object result = answer.get(limits.start().toMillis(), TimeUnit.MILLISECONDS);
        if (!(Rpc.at(result, "capabilities") instanceof Map<?, ?> found))
            throw new JpmException("it answered initialize without capabilities");
        Object encoding = found.get("positionEncoding");
        if (encoding != null && !encoding.equals("utf-16"))
            throw new JpmException("it counts positions in " + encoding + ", not utf-16");
        Frames.write(to, Jsonc.write(Rpc.notification("initialized", Map.of())));
        capabilities = found;
    }

    private boolean wanted(Message m) {
        String capability = CAPABILITIES.get(m.method);
        Object sync = Rpc.at(capabilities, "textDocumentSync");
        if (capability != null) {
            Object has = Rpc.at(capabilities, capability);
            if (has != null && !Boolean.FALSE.equals(has)) return true;
            fail((Integer) m.json.get("id"), "it does not offer " + m.method);
            return false;
        }
        if (m.method.equals(CHANGE)) {
            Object kind = sync instanceof Map<?, ?> s ? s.get("change") : sync;
            return kind instanceof Number n && n.intValue() > 0;
        }
        if (m.method.equals(SAVE) && sync instanceof Map<?, ?> s) {
            Object save = s.get("save");
            if (save == null || Boolean.FALSE.equals(save)) return false;
            if (Boolean.TRUE.equals(Rpc.at(save, "includeText")) && m.json.get("params") instanceof Map<?, ?> params) {
                Map<Object, Object> with = new LinkedHashMap<>(params);
                with.put("text", m.document.text);
                m.json.put("params", with);
            }
        }
        return true;
    }

    boolean resolves() {
        return Boolean.TRUE.equals(Rpc.at(capabilities, "codeActionProvider", "resolveProvider"));
    }

    private void read(Process p) {
        try (BufferedInputStream in = new BufferedInputStream(p.getInputStream())) {
            String text;
            while ((text = Frames.read(in)) != null) receive(Jsonc.parse(text));
            close(ended(p));
        } catch (IOException e) {
            close(p.isAlive() ? "it wrote what is not LSP: " + e.getMessage() : ended(p));
        } catch (RuntimeException | StackOverflowError e) {
            close("it wrote what is not LSP: " + e);
        }
    }

    private static String ended(Process p) {
        try {
            if (p.waitFor(1, TimeUnit.SECONDS)) return "it ended (exit " + p.exitValue() + ")";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "it closed its output";
    }

    private void receive(Object message) {
        Object id = Rpc.at(message, "id"), params = Rpc.at(message, "params");
        if (Rpc.at(message, "method") instanceof String method) {
            if (id != null) outbox.add(new Message(method, answer(id, method, params), null));
            else if (method.equals("textDocument/publishDiagnostics")) listener.diagnostics(this, params);
            else if (method.equals("window/logMessage") || method.equals("window/showMessage")) log(params);
            return;
        }
        CompletableFuture<Object> f = id instanceof Number n ? pending.remove(n.intValue()) : null;
        if (f == null) return;
        unanswered.set(0);
        Object error = Rpc.at(message, "error");
        if (error == null) f.complete(Rpc.at(message, "result"));
        else f.completeExceptionally(new JpmException(String.valueOf(Rpc.at(error, "message"))));
    }

    private static Map<String, Object> answer(Object id, String method, Object params) {
        return switch (method) {
            case "workspace/configuration" -> Rpc.result(
                    id,
                    Collections.nCopies(Rpc.at(params, "items") instanceof List<?> items ? items.size() : 0, null)
            );
            case "client/registerCapability", "client/unregisterCapability", "window/workDoneProgress/create" ->
                    Rpc.result(id, null);
            default -> Rpc.error(id, Rpc.METHOD_NOT_FOUND, "jpm lsp does not answer " + method);
        };
    }

    private void log(Object params) {
        String message = provider.id() + ": " + Rpc.at(params, "message");
        int type = Rpc.at(params, "type") instanceof Number n ? n.intValue() : 4;
        switch (type) {
            case 1 -> Log.error(message);
            case 2 -> Log.warn(message);
            case 3 -> Log.info(message);
            default -> Log.debug(message);
        }
    }

    private void log(Process p) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) Log.tool(provider.id() + ": " + line);
        } catch (IOException e) {
            Log.debug("reading the output of " + provider.id() + ": " + e.getMessage());
        }
    }

    void close(String reason) {
        if (!closed.compareAndSet(false, true)) return;
        for (Integer id : new ArrayList<>(pending.keySet())) fail(id, reason);
        outbox.add(new Message("", Map.of(), null));
        if (process != null) kill(process);
        listener.closed(this, reason);
    }

    void finish() {
        if (process == null || capabilities == null) return;
        outbox.add(new Message("shutdown", Rpc.request(ids.incrementAndGet(), "shutdown", null), null));
        send("exit", null, null);
    }

    void stop(long deadline) {
        Process p = process;
        try {
            if (p != null && capabilities != null)
                p.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        close("jpm lsp ended");
    }

    private static void kill(Process p) {
        List<ProcessHandle> tree = new ArrayList<>(p.descendants().toList());
        tree.add(p.toHandle());
        tree.forEach(ProcessHandle::destroy);
        try {
            if (p.waitFor(500, TimeUnit.MILLISECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        tree.forEach(ProcessHandle::destroyForcibly);
    }
}
