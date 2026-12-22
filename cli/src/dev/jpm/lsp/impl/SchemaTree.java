package dev.jpm.lsp.impl;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class SchemaTree {
    private static final String DEFINITIONS = "#/definitions/";

    private final Map<?, ?> root;

    SchemaTree(Object root) {
        this.root = root instanceof Map<?, ?> m ? m : Map.of();
    }

    List<Map<?, ?>> at(List<String> path) {
        List<Map<?, ?>> nodes = List.of(root);
        for (String step : path) {
            List<Map<?, ?>> next = new ArrayList<>();
            for (Map<?, ?> node : expand(nodes)) {
                if (step.equals(JsonCursor.ITEM)) {
                    if (node.get("items") instanceof Map<?, ?> items) next.add(items);
                } else {
                    child(node, step, next);
                }
            }
            nodes = next;
        }
        return nodes;
    }

    private static void child(Map<?, ?> node, String key, List<Map<?, ?>> out) {
        if (Rpc.at(node, "properties", key) instanceof Map<?, ?> property) {
            out.add(property);
            return;
        }
        if (node.get("patternProperties") instanceof Map<?, ?> patterns) {
            for (Map.Entry<?, ?> e : patterns.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> m && Pattern.compile((String) e.getKey()).matcher(key).find()) {
                    out.add(m);
                    return;
                }
            }
        }
        if (node.get("additionalProperties") instanceof Map<?, ?> any) out.add(any);
    }

    Set<Map<?, ?>> expand(List<Map<?, ?>> nodes) {
        Set<Map<?, ?>> out = new LinkedHashSet<>();
        for (Map<?, ?> n : nodes) expand(n, out);
        return out;
    }

    private void expand(Map<?, ?> node, Set<Map<?, ?>> out) {
        if (!out.add(node)) return;
        if (node.get("$ref") instanceof String ref
                && ref.startsWith(DEFINITIONS)
                && Rpc.at(root, "definitions", ref.substring(DEFINITIONS.length())) instanceof Map<?, ?> target)
            expand(target, out);
        for (String some : List.of("oneOf", "anyOf", "allOf")) {
            if (!(node.get(some) instanceof List<?> alternatives)) continue;
            for (Object a : alternatives)
                if (a instanceof Map<?, ?> m) expand(m, out);
        }
    }

    Map<String, Map<?, ?>> properties(List<String> path) {
        Map<String, Map<?, ?>> out = new LinkedHashMap<>();
        for (Map<?, ?> node : expand(at(path))) {
            if (!(node.get("properties") instanceof Map<?, ?> properties)) continue;
            for (Map.Entry<?, ?> e : properties.entrySet())
                if (e.getValue() instanceof Map<?, ?> m) out.putIfAbsent((String) e.getKey(), m);
        }
        return out;
    }

    String description(List<Map<?, ?>> nodes) {
        for (Map<?, ?> n : expand(nodes))
            if (n.get("description") instanceof String s) return s;
        return null;
    }

    String type(List<Map<?, ?>> nodes) {
        for (Map<?, ?> n : expand(nodes)) {
            if (n.get("type") instanceof String s) return s;
            if (n.get("type") instanceof List<?> l && !l.isEmpty() && l.getFirst() instanceof String s) return s;
            if (n.get("enum") instanceof List<?> l && !l.isEmpty() && l.getFirst() instanceof String) return "string";
        }
        return "";
    }

    Set<Object> values(List<Map<?, ?>> nodes, boolean examples) {
        Set<Object> out = new LinkedHashSet<>();
        for (Map<?, ?> n : expand(nodes)) {
            if (n.get("enum") instanceof List<?> l) out.addAll(l);
            if (n.containsKey("const")) out.add(n.get("const"));
            if ("boolean".equals(n.get("type"))) out.addAll(List.of(true, false));
            if (examples && n.get("examples") instanceof List<?> l) out.addAll(l);
        }
        out.removeIf(v -> !(v instanceof String || v instanceof Boolean || v instanceof Number));
        return out;
    }
}
