package dev.jpm.testing;

import dev.jpm.api.json.Jsonc;
import dev.jpm.api.protocol.Frames;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The editor's side of an LSP connection: sends messages, and waits for the ones it gets, which a thread of its own
 * reads. Anything but frames of JSON on the stream fails the test that waits next.
 */
@SuppressWarnings("unchecked")
public final class LspClient {
    private static final long PATIENCE_MILLIS = 60_000;

    private final OutputStream to;
    private final List<Map<String, Object>> received = new ArrayList<>();
    private String broken;
    private boolean ended;
    private int ids;

    public LspClient(InputStream from, OutputStream to) {
        this.to = to;
        Thread t = new Thread(() -> read(from), "lsp-client");
        t.setDaemon(true);
        t.start();
    }

    private void read(InputStream from) {
        String failure = null;
        try {
            String text;
            while ((text = frame(from)) != null) {
                Map<String, Object> message = (Map<String, Object>) Jsonc.parse(text);
                synchronized (received) {
                    received.add(message);
                    received.notifyAll();
                }
            }
        } catch (IOException | RuntimeException e) {
            failure = e.toString();
        }
        synchronized (received) {
            broken = failure;
            ended = true;
            received.notifyAll();
        }
    }

    /**
     * One frame, with exactly the header jpm writes: {@link Frames#read} would take other output before it for headers.
     */
    private static String frame(InputStream from) throws IOException {
        StringBuilder header = new StringBuilder();
        while (header.indexOf("\r\n\r\n") < 0) {
            int c = from.read();
            if (c < 0 && header.isEmpty()) return null;
            if (c < 0 || !"Content-Length: ".startsWith(header.substring(0, Math.min(16, header.length()))))
                throw new IOException("not a frame: " + header);
            header.append((char) c);
        }
        byte[] body = from.readNBytes(Integer.parseInt(header.substring(16).strip()));
        return new String(body, StandardCharsets.UTF_8);
    }

    /**
     * Waits for a message and takes it out of those received.
     */
    public Map<String, Object> await(String what, Predicate<Map<String, Object>> wanted) {
        long deadline = System.currentTimeMillis() + PATIENCE_MILLIS;
        synchronized (received) {
            while (true) {
                for (Map<String, Object> m : received) {
                    if (!wanted.test(m)) continue;
                    received.remove(m);
                    return m;
                }
                long left = deadline - System.currentTimeMillis();
                if (ended || left <= 0)
                    throw new AssertionError(
                            "no " + what + (broken == null ? "" : " (" + broken + ")") + " in " + received
                    );
                try {
                    received.wait(left);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        }
    }

    /**
     * What has been received and not awaited yet.
     */
    public List<Map<String, Object>> rest() {
        synchronized (received) {
            return List.copyOf(received);
        }
    }

    public void raw(String json) {
        try {
            Frames.write(to, json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void notify(String method, Object params) {
        raw(Jsonc.write(Map.of("jsonrpc", "2.0", "method", method, "params", params)));
    }

    public int request(String method, Object params) {
        int id = ++ids;
        raw(Jsonc.write(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params)));
        return id;
    }

    public Map<String, Object> response(int id) {
        return await(
                "response " + id,
                m -> !m.containsKey("method") && m.get("id") instanceof Number n && n.intValue() == id
        );
    }

    /**
     * Sends a request and gives its result; fails on an error.
     */
    public Object call(String method, Object params) {
        Map<String, Object> r = response(request(method, params));
        if (r.containsKey("error")) throw new AssertionError(method + ": " + r.get("error"));
        return r.get("result");
    }

    /**
     * Sends a request and gives the code of the error it is answered with.
     */
    public int errorOf(String method, Object params) {
        return code(response(request(method, params)));
    }

    public static int code(Map<String, Object> response) {
        if (!(response.get("error") instanceof Map<?, ?> e)) throw new AssertionError("no error: " + response);
        return ((Number) e.get("code")).intValue();
    }

    /**
     * Connects as an editor that resolves code actions, for a folder.
     */
    public Map<String, Object> initialize(String rootUri) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("processId", null);
        params.put("rootUri", rootUri);
        params.put(
                "capabilities",
                Map.of(
                        "textDocument",
                        Map.of(
                                "codeAction",
                                Map.of(
                                        "codeActionLiteralSupport",
                                        Map.of("codeActionKind", Map.of("valueSet", List.of("quickfix"))),
                                        "resolveSupport",
                                        Map.of("properties", List.of("edit"))
                                )
                        )
                )
        );
        Map<String, Object> result = (Map<String, Object>) call("initialize", params);
        notify("initialized", Map.of());
        return (Map<String, Object>) result.get("capabilities");
    }

    public void open(String uri, String language, String text) {
        notify(
                "textDocument/didOpen",
                Map.of("textDocument", Map.of("uri", uri, "languageId", language, "version", 1, "text", text))
        );
    }

    public void change(String uri, int version, String text) {
        notify(
                "textDocument/didChange",
                Map.of(
                        "textDocument",
                        Map.of("uri", uri, "version", version),
                        "contentChanges",
                        List.of(Map.of("text", text))
                )
        );
    }

    /**
     * Waits until a file is published with exactly these messages, in this order, and gives its diagnostics.
     */
    public List<Object> diagnostics(String uri, String... messages) {
        Map<String, Object> m = await("diagnostics " + List.of(messages) + " for " + uri, x -> {
            if (!"textDocument/publishDiagnostics".equals(x.get("method"))) return false;
            Map<String, Object> params = (Map<String, Object>) x.get("params");
            return uri.equals(params.get("uri"))
                    && List.of(messages).equals(((List<Map<String, Object>>) params.get("diagnostics"))
                            .stream()
                            .map(d -> d.get("message"))
                            .toList());
        });
        return (List<Object>) ((Map<String, Object>) m.get("params")).get("diagnostics");
    }

    /**
     * Waits for a log message that contains a text.
     */
    public void log(String part) {
        await("log message with \"" + part + "\"", x -> "window/logMessage".equals(x.get("method"))
                && String.valueOf(((Map<String, Object>) x.get("params")).get("message")).contains(part));
    }

    public static Map<String, Object> range(int line, int start, int end) {
        return Map.of("start", Map.of("line", line, "character", start), "end", Map.of("line", line, "character", end));
    }

    /**
     * The {@code range} of a diagnostic or edit as {@code line:character-line:character}.
     */
    public static String place(Object of) {
        Map<String, Object> range = (Map<String, Object>) ((Map<String, Object>) of).get("range");
        List<String> ends = new ArrayList<>();
        for (String side : List.of("start", "end")) {
            Map<String, Object> position = (Map<String, Object>) range.get(side);
            ends.add(position.get("line") + ":" + position.get("character"));
        }
        return String.join("-", ends);
    }
}
