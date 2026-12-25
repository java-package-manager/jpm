package dev.jpm.lsp;

import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.api.protocol.Frames;
import dev.jpm.testing.LspClient;

import java.io.IOException;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An extension's language server for {@link LanguageServerTest}, run as a process: {@code <behavior> <name>}.
 */
@SuppressWarnings("unchecked")
final class FakeExtension {
    private static OutputStream out;

    private FakeExtension() {
    }

    public static void main(String[] args) throws Exception {
        out = Log.claimStdout();
        String behavior = args[0], name = args[1];
        switch (behavior) {
            case "exits" -> System.exit(3);
            case "deaf" -> Thread.sleep(600_000);
            case "babbles" -> {
                out.write("hello, this is not LSP\n\n".getBytes());
                out.flush();
                Thread.sleep(600_000);
            }
            default -> serve(behavior, name);
        }
    }

    private static void serve(String behavior, String name) throws IOException {
        String text;
        while ((text = Frames.read(System.in)) != null) {
            Map<String, Object> m = (Map<String, Object>) Jsonc.parse(text);
            String method = (String) m.get("method");
            Map<String, Object> params = m.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
            if (method == null) continue;
            if (method.equals("exit")) return;
            if (method.equals("initialize")) {
                answer(
                        m,
                        Map.of(
                                "capabilities",
                                Map.of(
                                        "textDocumentSync",
                                        Map.of("openClose", true, "change", 1, "save", Map.of("includeText", true)),
                                        "documentFormattingProvider",
                                        !behavior.equals("cannot"),
                                        "codeActionProvider",
                                        Map.of("resolveProvider", true)
                                )
                        )
                );
                send(Map.of(
                        "jsonrpc",
                        "2.0",
                        "id",
                        "q",
                        "method",
                        "workspace/configuration",
                        "params",
                        Map.of("items", List.of(Map.of()))
                ));
            } else if (method.equals("shutdown")) answer(m, null);
            else if (method.startsWith("textDocument/did")) changed(behavior, name, method, params);
            else if (behavior.equals("silent")) System.err.println("silent about " + method);
            else if (behavior.equals("malformed")) answer(m, "nonsense");
            else if (method.equals("textDocument/formatting"))
                answer(m, List.of(Map.of("range", LspClient.range(0, 0, 0), "newText", name)));
            else if (method.equals("textDocument/codeAction")) {
                answer(
                        m,
                        List.of(
                                Map.of("title", name, "data", Map.of("of", name)),
                                Map.of("title", "runs a command", "command", "x")
                        )
                );
            } else if (method.equals("codeAction/resolve")) {
                Map<String, Object> action = new LinkedHashMap<>(params);
                action.put("edit", Map.of("changes", params.get("data")));
                answer(m, action);
            }
        }
    }

    private static void changed(String behavior, String name, String method, Map<String, Object> params)
            throws IOException {
        Map<String, Object> file = (Map<String, Object>) params.get("textDocument");
        String text = switch (method) {
            case "textDocument/didOpen" -> (String) file.get("text");
            case "textDocument/didChange" ->
                    (String) ((List<Map<String, Object>>) params.get("contentChanges")).getLast().get("text");
            case "textDocument/didSave" -> "saved " + params.get("text");
            default -> "";
        };
        if (behavior.equals("crashes") && text.contains("crash")) System.exit(4);
        Object diagnostics = behavior.equals("malformed")
                ? List.of(1, Map.of("message", "no range"))
                : text.isEmpty()
                ? List.of()
                : List.of(diagnostic(name + ": " + text, name), diagnostic("jpm's own", "jpm"));
        send(Map.of(
                "jsonrpc",
                "2.0",
                "method",
                "textDocument/publishDiagnostics",
                "params",
                Map.of("uri", file.get("uri"), "diagnostics", diagnostics)
        ));
    }

    private static Map<String, Object> diagnostic(String message, String source) {
        return Map.of("range", LspClient.range(0, 0, 1), "message", message, "source", source);
    }

    private static void answer(Map<String, Object> request, Object result) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", request.get("id"));
        m.put("result", result);
        send(m);
    }

    private static void send(Map<String, Object> m) throws IOException {
        Frames.write(out, Jsonc.write(m));
    }
}
