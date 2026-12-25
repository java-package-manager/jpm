package dev.jpm.lsp.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.maven.MavenRepo;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ManifestAssist {
    private static final int PROPERTY = 10, VALUE = 12, SNIPPET = 2;

    private final SchemaTree schema;
    private final boolean snippets;

    ManifestAssist(String schema, boolean snippets) {
        this.schema = new SchemaTree(Jsonc.parse(schema));
        this.snippets = snippets;
    }

    List<Object> complete(Document doc, int offset) {
        JsonCursor at = JsonCursor.at(doc.text, offset);
        return switch (at.kind) {
            case KEY -> keys(doc, at);
            case VALUE -> values(doc, at);
            case NONE -> List.of();
        };
    }

    private List<Object> keys(Document doc, JsonCursor at) {
        List<Object> out = new ArrayList<>();
        int next = skipBlank(doc.text, at.end);
        boolean hasValue = next < doc.text.length() && doc.text.charAt(next) == ':';
        String comma = next < doc.text.length() && doc.text.charAt(next) == '"' ? "," : "";
        for (Map.Entry<String, Map<?, ?>> e : schema.properties(at.path).entrySet()) {
            if (at.siblings.contains(e.getKey())) continue;
            List<Map<?, ?>> node = List.of(e.getValue());
            String quoted = Jsonc.quote(e.getKey());
            Map<String, Object> item = item(doc, at, e.getKey(), PROPERTY, quoted);
            if (!hasValue) {
                String[] around = switch (schema.type(node)) {
                    case "object" -> new String[]{"{", "}"};
                    case "array" -> new String[]{"[", "]"};
                    case "string" -> new String[]{"\"", "\""};
                    default -> new String[]{"", ""};
                };
                if (snippets) {
                    edit(
                            item,
                            doc,
                            at,
                            quoted.replace("$", "\\$") + ": " + around[0].replace("{", "{ ")
                                    + "$0" + around[1].replace("}", " }") + comma
                    );
                    item.put("insertTextFormat", SNIPPET);
                } else {
                    edit(item, doc, at, quoted + ": " + around[0] + around[1] + (around[0].isEmpty() ? "" : comma));
                }
            }
            String description = schema.description(node);
            if (description != null) item.put("documentation", markdown(description));
            out.add(item);
        }
        return out;
    }

    private List<Object> values(Document doc, JsonCursor at) {
        List<Object> out = new ArrayList<>();
        String dependency = dependency(at.path);
        if (dependency != null) {
            List<Version> versions = versions(doc, dependency);
            for (int i = versions.size() - 1; i >= 0; i--) {
                Map<String, Object> item =
                        item(doc, at, versions.get(i).toString(), VALUE, Jsonc.quote(versions.get(i).toString()));
                item.put("sortText", String.format("%05d", versions.size() - i));
                out.add(item);
            }
        }
        for (Object v : schema.values(schema.at(at.path), dependency == null)) {
            if (at.token.startsWith("\"") && !(v instanceof String)) continue;
            out.add(
                    item(doc, at, String.valueOf(v), VALUE, v instanceof String s ? Jsonc.quote(s) : String.valueOf(v))
            );
        }
        return out;
    }

    private static String dependency(List<String> path) {
        boolean direct = path.size() == 2, object = path.size() == 3 && path.getLast().equals("version");
        if (!direct && !object) return null;
        return Arrays.stream(Manifest.Scope.values()).anyMatch(s -> s.key.equals(path.getFirst())) ? path.get(1) : null;
    }

    private static List<Version> versions(Document doc, String dependency) {
        DepKey key;
        try {
            key = DepKey.parse(dependency);
        } catch (JpmException e) {
            return List.of();
        }
        if (!key.isMaven()) return List.of();
        return new MavenRepo(repositories(doc)).cachedVersions(key.group(), key.artifact());
    }

    private static List<String> repositories(Document doc) {
        try {
            return Project.find(doc.path.getParent()).repositories();
        } catch (JpmException e) {
            return List.of();
        }
    }

    Map<String, Object> hover(Document doc, int offset) {
        JsonCursor at = JsonCursor.at(doc.text, offset);
        if (at.kind == JsonCursor.Kind.NONE || at.token.isEmpty()) return null;
        List<String> path = new ArrayList<>(at.path);
        if (at.kind == JsonCursor.Kind.KEY) path.add(at.word());
        String description = schema.description(schema.at(path));
        if (description == null) return null;
        String name = String.join(".", path).replace("." + JsonCursor.ITEM, "");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contents", markdown("**" + name + "**\n\n" + description));
        out.put("range", doc.range(at.start, at.end));
        return out;
    }

    private static Map<String, Object> item(Document doc, JsonCursor at, String label, int kind, String text) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("label", label);
        item.put("kind", kind);
        item.put("filterText", text);
        edit(item, doc, at, text);
        return item;
    }

    private static void edit(Map<String, Object> item, Document doc, JsonCursor at, String text) {
        item.put("textEdit", Map.of("range", doc.range(at.start, at.end), "newText", text));
    }

    private static Map<String, Object> markdown(String text) {
        return Map.of("kind", "markdown", "value", text);
    }

    private static int skipBlank(String text, int from) {
        int i = from;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        return i;
    }
}
