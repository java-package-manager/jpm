package words;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The smallest language server that has everything {@code jpm lsp} passes on: a warning for every occurrence of the
 * word it is started with, a quick fix that removes one, one that removes all (resolved later), and formatting that
 * trims the ends of lines. It writes to stderr as it starts, and ends with exit code 7 on a file that says
 * {@code crash}, for the tests.
 */
public final class Lsp {
    private final String word;
    private final Map<String, String> files = new HashMap<>();

    private Lsp(String word) {
        this.word = word;
    }

    public static void main(String[] args) throws IOException {
        System.err.println("flags " + args[0]);
        new Lsp(args[0]).run();
    }

    private void run() throws IOException {
        String text;
        while ((text = read(System.in)) != null) {
            Map<String, Object> message = object(new Json(text).value());
            String method = (String) message.get("method");
            if (method.equals("exit")) return;
            Object result = handle(method, object(message.get("params")));
            if (message.containsKey("id")) send("\"id\": " + message.get("id") + ", \"result\": " + Json.write(result));
        }
    }

    private Object handle(String method, Map<String, Object> params) {
        switch (method) {
            case "initialize":
                return Map.of("capabilities", Map.of("textDocumentSync", 1, "documentFormattingProvider", true,
                        "documentRangeFormattingProvider", true, "codeActionProvider", Map.of("resolveProvider", true)));
            case "textDocument/didOpen":
                check(uri(params), (String) object(params.get("textDocument")).get("text"));
                return null;
            case "textDocument/didChange":
                List<?> changes = (List<?>) params.get("contentChanges");
                check(uri(params), (String) object(changes.get(changes.size() - 1)).get("text"));
                return null;
            case "textDocument/didClose":
                check(uri(params), "");
                return null;
            case "textDocument/formatting":
                return format(uri(params), 0, Integer.MAX_VALUE);
            case "textDocument/rangeFormatting":
                Map<String, Object> range = object(params.get("range"));
                return format(uri(params), line(range, "start"), line(range, "end"));
            case "textDocument/codeAction":
                List<Object> actions = new ArrayList<>();
                for (Object at : found(files.get(uri(params)))) {
                    if (line(object(at), "start") != line(object(params.get("range")), "start")) continue;
                    actions.add(Map.of("title", "Remove " + word, "kind", "quickfix", "edit", changes(uri(params), List.of(at))));
                }
                actions.add(Map.of("title", "Remove every " + word, "kind", "source.fixAll", "data", uri(params)));
                return actions;
            case "codeAction/resolve":
                Map<String, Object> action = new LinkedHashMap<>(params);
                String uri = (String) params.get("data");
                action.put("edit", changes(uri, found(files.get(uri))));
                return action;
            default:
                return null;
        }
    }

    private void check(String uri, String text) {
        if (text.contains("crash")) System.exit(7);
        files.put(uri, text);
        List<Object> diagnostics = new ArrayList<>();
        for (Object range : found(text))
            diagnostics.add(Map.of("range", range, "severity", 2, "source", "words", "message", word + " found"));
        send("\"method\": \"textDocument/publishDiagnostics\", \"params\": " + Json.write(Map.of("uri", uri, "diagnostics", diagnostics)));
    }

    private List<Object> found(String text) {
        List<Object> out = new ArrayList<>();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            for (int at = lines[i].indexOf(word); at >= 0; at = lines[i].indexOf(word, at + 1)) out.add(range(i, at, at + word.length()));
        }
        return out;
    }

    private List<Object> format(String uri, int first, int last) {
        List<Object> edits = new ArrayList<>();
        String[] lines = files.get(uri).split("\n", -1);
        for (int i = first; i < lines.length && i <= last; i++) {
            int end = lines[i].stripTrailing().length();
            if (end < lines[i].length()) edits.add(Map.of("range", range(i, end, lines[i].length()), "newText", ""));
        }
        return edits;
    }

    private static Map<String, Object> changes(String uri, List<Object> ranges) {
        List<Object> edits = new ArrayList<>();
        for (Object range : ranges) edits.add(Map.of("range", range, "newText", ""));
        return Map.of("changes", Map.of(uri, edits));
    }

    private static Map<String, Object> range(int line, int start, int end) {
        return Map.of("start", Map.of("line", line, "character", start), "end", Map.of("line", line, "character", end));
    }

    private static int line(Map<String, Object> range, String side) {
        return ((Number) object(range.get(side)).get("line")).intValue();
    }

    private static String uri(Map<String, Object> params) {
        return (String) object(params.get("textDocument")).get("uri");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return value == null ? Map.of() : (Map<String, Object>) value;
    }

    private static String read(InputStream in) throws IOException {
        int length = 0;
        while (true) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) != '\n') {
                if (c < 0) return null;
                if (c != '\r') line.write(c);
            }
            if (line.size() == 0) return new String(in.readNBytes(length), StandardCharsets.UTF_8);
            length = Integer.parseInt(line.toString().split(": ")[1]);
        }
    }

    private static void send(String members) {
        byte[] body = ("{\"jsonrpc\": \"2.0\", " + members + "}").getBytes(StandardCharsets.UTF_8);
        System.out.print("Content-Length: " + body.length + "\r\n\r\n");
        System.out.write(body, 0, body.length);
        System.out.flush();
    }
}
