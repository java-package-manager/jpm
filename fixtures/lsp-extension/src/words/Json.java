package words;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Just enough JSON for {@link Lsp}; a real extension uses {@code dev.jpm:jpm-api}'s Jsonc and Frames.
 */
final class Json {
    private final String text;
    private int at;

    Json(String text) {
        this.text = text;
    }

    Object value() {
        char c = next();
        if (c == '{') {
            Map<String, Object> out = new LinkedHashMap<>();
            at++;
            while (next() != '}') {
                String key = (String) value();
                next();
                at++;
                out.put(key, value());
                if (next() == ',') at++;
            }
            at++;
            return out;
        }
        if (c == '[') {
            List<Object> out = new ArrayList<>();
            at++;
            while (next() != ']') {
                out.add(value());
                if (next() == ',') at++;
            }
            at++;
            return out;
        }
        if (c == '"') return string();
        int start = at;
        while (at < text.length() && ",]} \n".indexOf(text.charAt(at)) < 0) at++;
        String word = text.substring(start, at);
        return switch (word) {
            case "null" -> null;
            case "true" -> true;
            case "false" -> false;
            default -> Long.valueOf(word);
        };
    }

    private char next() {
        while (Character.isWhitespace(text.charAt(at))) at++;
        return text.charAt(at);
    }

    private String string() {
        StringBuilder out = new StringBuilder();
        for (at++; text.charAt(at) != '"'; at++) {
            char c = text.charAt(at);
            if (c != '\\') {
                out.append(c);
                continue;
            }
            char e = text.charAt(++at);
            switch (e) {
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'u' -> {
                    out.append((char) Integer.parseInt(text.substring(at + 1, at + 5), 16));
                    at += 4;
                }
                default -> out.append(e);
            }
        }
        at++;
        return out.toString();
    }

    static String write(Object value) {
        if (value instanceof Map<?, ?> m) {
            List<String> out = new ArrayList<>();
            m.forEach((k, v) -> out.add(write(k) + ": " + write(v)));
            return "{" + String.join(", ", out) + "}";
        }
        if (value instanceof List<?> l) return "[" + String.join(", ", l.stream().map(Json::write).toList()) + "]";
        if (value instanceof String s) return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
        return String.valueOf(value);
    }
}
