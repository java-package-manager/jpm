package dev.jpm.lsp.impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;

final class Diagnostics {
    static final String JPM = "jpm";
    static final int OWN = -1;

    private record Entry(String uri, TreeMap<Integer, List<Object>> bySource) {
    }

    private final Map<String, Entry> files = new HashMap<>();
    private final Map<String, String> open = new HashMap<>();
    private final Map<String, List<Object>> published = new HashMap<>();
    private final BiConsumer<String, List<Object>> publisher;

    Diagnostics(BiConsumer<String, List<Object>> publisher) {
        this.publisher = publisher;
    }

    void set(String uri, int source, List<Object> diagnostics) {
        String key = Document.key(uri);
        Entry entry = files.computeIfAbsent(key, k -> new Entry(uri, new TreeMap<>()));
        if (diagnostics.isEmpty()) entry.bySource().remove(source);
        else entry.bySource().put(source, diagnostics);
        publish(key, entry);
    }

    void clear(int source) {
        for (Map.Entry<String, Entry> e : new ArrayList<>(files.entrySet())) {
            if (e.getValue().bySource().remove(source) != null) publish(e.getKey(), e.getValue());
        }
    }

    void opened(String uri) {
        open.put(Document.key(uri), uri);
    }

    void closed(String uri) {
        String key = Document.key(uri);
        Entry entry = files.get(key);
        if (entry != null) {
            entry.bySource().clear();
            publish(key, entry);
        }
        open.remove(key);
    }

    private void publish(String key, Entry entry) {
        List<Object> all = new ArrayList<>();
        entry.bySource().values().forEach(all::addAll);
        if (all.isEmpty()) files.remove(key);
        if (all.equals(published.getOrDefault(key, List.of()))) return;
        if (all.isEmpty()) published.remove(key);
        else published.put(key, all);
        publisher.accept(open.getOrDefault(key, entry.uri()), all);
    }
}
