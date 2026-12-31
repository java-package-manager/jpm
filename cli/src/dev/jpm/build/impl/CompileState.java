package dev.jpm.build.impl;

import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class CompileState {
    public static final class Source {
        public String hash = "";
        public String declarations = "";
        public String generated = "";
        public boolean processed;
        public boolean aggregated;
        public final Set<String> classes = new TreeSet<>();
        public final Set<String> files = new TreeSet<>();
        public final Set<String> refs = new TreeSet<>();
        public final Set<String> names = new TreeSet<>();
    }

    public record Other(ClassInfo info, String bytes) {
    }

    private static final String VERSION = "5";

    public String key = "";
    public String alwaysFull;
    public boolean aggregating;
    public String otherStamp = "";
    public final Map<String, String> upstream = new TreeMap<>();
    public final Map<String, Source> sources = new TreeMap<>();
    public final Map<String, ClassInfo> classes = new TreeMap<>();
    public final Map<String, Other> others = new TreeMap<>();

    public static CompileState read(Path file) {
        if (!Files.isRegularFile(file)) return null;
        try {
            Map<?, ?> root = (Map<?, ?>) Jsonc.parse(Fs.read(file));
            if (!VERSION.equals(root.get("version"))) return null;
            CompileState s = new CompileState();
            s.key = (String) root.get("key");
            s.alwaysFull = (String) root.get("alwaysFull");
            s.aggregating = Boolean.TRUE.equals(root.get("aggregating"));
            s.otherStamp = (String) root.get("otherStamp");
            ((Map<?, ?>) root.get("upstream")).forEach((k, v) -> s.upstream.put((String) k, (String) v));
            for (Map.Entry<?, ?> e : ((Map<?, ?>) root.get("sources")).entrySet()) {
                Map<?, ?> v = (Map<?, ?>) e.getValue();
                Source src = new Source();
                src.hash = (String) v.get("hash");
                src.declarations = (String) v.get("declarations");
                src.generated = (String) v.get("generated");
                src.processed = Boolean.TRUE.equals(v.get("processed"));
                src.aggregated = Boolean.TRUE.equals(v.get("aggregated"));
                strings(v.get("classes"), src.classes);
                strings(v.get("files"), src.files);
                strings(v.get("refs"), src.refs);
                strings(v.get("names"), src.names);
                s.sources.put((String) e.getKey(), src);
            }
            for (Map.Entry<?, ?> e : ((Map<?, ?>) root.get("classes")).entrySet()) {
                s.classes.put((String) e.getKey(), info((String) e.getKey(), (Map<?, ?>) e.getValue()));
            }
            for (Map.Entry<?, ?> e : ((Map<?, ?>) root.get("others")).entrySet()) {
                Map<?, ?> v = (Map<?, ?>) e.getValue();
                s.others.put((String) e.getKey(), new Other(info((String) e.getKey(), v), (String) v.get("bytes")));
            }
            return s;
        } catch (RuntimeException e) {
            Log.debug("ignoring unreadable build state " + file + ": " + e);
            return null;
        }
    }

    public void write(Path file) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", VERSION);
        root.put("key", key);
        if (alwaysFull != null) root.put("alwaysFull", alwaysFull);
        if (aggregating) root.put("aggregating", true);
        root.put("otherStamp", otherStamp);
        root.put("upstream", new LinkedHashMap<>(upstream));
        Map<String, Object> srcs = new LinkedHashMap<>();
        sources.forEach((k, src) -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("hash", src.hash);
            v.put("declarations", src.declarations);
            v.put("generated", src.generated);
            if (src.processed) v.put("processed", true);
            if (src.aggregated) v.put("aggregated", true);
            v.put("classes", new ArrayList<>(src.classes));
            if (!src.files.isEmpty()) v.put("files", new ArrayList<>(src.files));
            v.put("refs", new ArrayList<>(src.refs));
            v.put("names", new ArrayList<>(src.names));
            srcs.put(k, v);
        });
        root.put("sources", srcs);
        Map<String, Object> infos = new LinkedHashMap<>();
        classes.forEach((k, c) -> infos.put(k, json(c)));
        root.put("classes", infos);
        Map<String, Object> foreign = new LinkedHashMap<>();
        others.forEach((k, o) -> {
            Map<String, Object> v = json(o.info());
            v.put("bytes", o.bytes());
            foreign.put(k, v);
        });
        root.put("others", foreign);
        Fs.write(file, Jsonc.write(root) + "\n");
    }

    public String ownerOf(String cls, Collection<String> except) {
        for (Map.Entry<String, Source> e : sources.entrySet())
            if (e.getValue().classes.contains(cls) && !except.contains(e.getKey())) return e.getKey();
        return null;
    }

    public Set<String> withAbiDependents(Set<String> changed, Collection<ClassInfo> moreClasses) {
        Map<String, Set<String>> users = new TreeMap<>();
        List<ClassInfo> all = new ArrayList<>(classes.values());
        others.values().forEach(o -> all.add(o.info()));
        all.addAll(moreClasses);
        for (ClassInfo c : all)
            for (String r : c.abiRefs()) users.computeIfAbsent(r, k -> new HashSet<>()).add(c.name());
        Set<String> out = new TreeSet<>();
        List<String> todo = new ArrayList<>(changed);
        while (!todo.isEmpty()) {
            String c = todo.removeLast();
            if (!out.add(c)) continue;
            todo.addAll(users.getOrDefault(c, Set.of()));
            int nested = c.lastIndexOf('$');
            if (nested > c.lastIndexOf('/') + 1) todo.add(c.substring(0, nested));
        }
        return out;
    }

    public static Map<String, Other> readOthers(List<Path> dirs) {
        Map<String, Other> out = new TreeMap<>();
        for (Path dir : dirs) {
            for (Path f : Fs.files(dir, ".class")) {
                try {
                    byte[] b = Files.readAllBytes(f);
                    ClassInfo info = ClassInfo.read(b);
                    out.putIfAbsent(info.name(), new Other(info, Hash.sha256(b)));
                } catch (IOException e) {
                    throw JpmException.io("Could not read " + f, e);
                }
            }
        }
        return out;
    }

    private static Map<String, Object> json(ClassInfo c) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("abi", c.abi());
        v.put("constants", c.constants());
        v.put("abiRefs", new ArrayList<>(c.abiRefs()));
        return v;
    }

    private static ClassInfo info(String name, Map<?, ?> v) {
        Set<String> abiRefs = new TreeSet<>();
        strings(v.get("abiRefs"), abiRefs);
        return new ClassInfo(name, Set.of(), abiRefs, (String) v.get("abi"), (String) v.get("constants"));
    }

    private static void strings(Object list, Set<String> out) {
        if (list instanceof List<?> l)
            for (Object o : l) out.add((String) o);
    }
}
