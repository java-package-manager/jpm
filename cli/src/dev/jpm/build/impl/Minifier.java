package dev.jpm.build.impl;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Minifier {
    private static final Pattern VERSIONED = Pattern.compile("^META-INF/versions/\\d+/(.+)\\.class$");
    private static final Pattern DESCRIPTOR = Pattern.compile("L([\\w$/]+)[;<]");
    private static final String SERVICES = "META-INF/services/";

    private final BiPredicate<Integer, String> removable;
    private final Collection<String> roots;
    private int removed;
    private int classes;

    public Minifier(BiPredicate<Integer, String> removable, Collection<String> roots) {
        this.removable = removable;
        this.roots = roots;
    }

    public int removed() {
        return removed;
    }

    public int classes() {
        return classes;
    }

    public void apply(Map<String, byte[]> entries, Map<String, Integer> origins, Map<String, String> originals) {
        Map<String, List<String>> entriesOf = new HashMap<>();
        for (String name : entries.keySet()) {
            String cls = className(name);
            if (cls != null) entriesOf.computeIfAbsent(cls, k -> new ArrayList<>()).add(name);
        }
        classes = entriesOf.size();
        Set<String> candidates = new HashSet<>();
        for (Map.Entry<String, List<String>> e : entriesOf.entrySet()) {
            String cls = e.getKey();
            if (cls.equals("module-info") || cls.endsWith("/module-info") || cls.endsWith("/package-info")) continue;
            String base = cls + ".class";
            if (!entries.containsKey(base)) continue;
            String original = originals.getOrDefault(base, base);
            if (removable.test(origins.getOrDefault(base, 0), original.substring(0, original.length() - 6)))
                candidates.add(cls);
        }
        if (candidates.isEmpty()) return;

        Map<String, List<String>> implementations = new HashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            String name = e.getKey();
            if (!name.startsWith(SERVICES) || name.indexOf('/', SERVICES.length()) >= 0) continue;
            String service = name.substring(SERVICES.length()).replace('.', '/');
            for (String line : new String(e.getValue(), StandardCharsets.UTF_8).split("\r?\n")) {
                String t = line.replaceFirst("#.*", "").strip();
                if (!t.isEmpty())
                    implementations.computeIfAbsent(service, k -> new ArrayList<>()).add(t.replace('.', '/'));
            }
        }

        Set<String> reached = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        for (String cls : entriesOf.keySet())
            if (!candidates.contains(cls)) queue.add(cls);
        for (String root : roots) queue.add(root.replace('.', '/'));
        for (Map.Entry<String, List<String>> e : implementations.entrySet())
            if (!candidates.contains(e.getKey())) queue.addAll(e.getValue());
        while (!queue.isEmpty()) {
            String cls = queue.poll();
            if (!entriesOf.containsKey(cls) || !reached.add(cls)) continue;
            for (String name : entriesOf.get(cls)) {
                for (String ref : references(entries.get(name))) {
                    if (entriesOf.containsKey(ref) && !reached.contains(ref)) queue.add(ref);
                }
            }
            List<String> impls = implementations.get(cls);
            if (impls != null) queue.addAll(impls);
        }

        Set<String> drop = new HashSet<>(candidates);
        drop.removeAll(reached);
        if (drop.isEmpty()) return;
        removed = drop.size();
        for (String cls : drop)
            for (String name : entriesOf.get(cls)) entries.remove(name);
        Iterator<Map.Entry<String, byte[]>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, byte[]> e = it.next();
            String name = e.getKey();
            if (!name.startsWith(SERVICES) || name.indexOf('/', SERVICES.length()) >= 0) continue;
            if (drop.contains(name.substring(SERVICES.length()).replace('.', '/'))) {
                it.remove();
                continue;
            }
            StringBuilder kept = new StringBuilder();
            for (String line : new String(e.getValue(), StandardCharsets.UTF_8).split("\r?\n")) {
                String t = line.replaceFirst("#.*", "").strip();
                if (!t.isEmpty() && drop.contains(t.replace('.', '/'))) continue;
                kept.append(line).append('\n');
            }
            if (kept.toString().isBlank()) it.remove();
            else e.setValue(kept.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    static String className(String entry) {
        if (!entry.endsWith(".class")) return null;
        Matcher m = VERSIONED.matcher(entry);
        if (m.matches()) return m.group(1);
        if (entry.startsWith("META-INF/")) return null;
        return entry.substring(0, entry.length() - 6);
    }

    static Set<String> references(byte[] b) {
        Set<String> out = new LinkedHashSet<>();
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
            if (in.readInt() != 0xCAFEBABE) return out;
            in.readUnsignedShort();
            in.readUnsignedShort();
            int count = in.readUnsignedShort();
            for (int i = 1; i < count; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8(in.readUTF(), out);
                    case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                    case 15 -> in.skipNBytes(3);
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                    case 5, 6 -> {
                        in.skipNBytes(8);
                        i++;
                    }
                    default -> {
                        return out;
                    }
                }
            }
        } catch (IOException e) {
            return out;
        }
        return out;
    }

    private static void utf8(String v, Set<String> out) {
        if (v.isEmpty()) return;
        String slashed = v.replace('.', '/');
        out.add(slashed);
        if (slashed.startsWith("[")) out.add(slashed.replaceFirst("^\\[+L?", "").replaceFirst(";$", ""));
        if (v.indexOf('L') >= 0 && v.indexOf(';') >= 0) {
            Matcher m = DESCRIPTOR.matcher(v);
            while (m.find()) out.add(m.group(1));
        }
    }
}
