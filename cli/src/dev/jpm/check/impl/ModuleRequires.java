package dev.jpm.check.impl;

import dev.jpm.build.Modules;
import dev.jpm.toolchain.Jdk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ModuleRequires {
    private static final Set<String> KEYWORDS = Set.of(
            "abstract",
            "assert",
            "boolean",
            "break",
            "byte",
            "case",
            "catch",
            "char",
            "class",
            "const",
            "continue",
            "default",
            "do",
            "double",
            "else",
            "enum",
            "extends",
            "false",
            "final",
            "finally",
            "float",
            "for",
            "goto",
            "if",
            "implements",
            "import",
            "instanceof",
            "int",
            "interface",
            "long",
            "native",
            "new",
            "null",
            "package",
            "private",
            "protected",
            "public",
            "return",
            "short",
            "static",
            "strictfp",
            "super",
            "switch",
            "synchronized",
            "this",
            "throw",
            "throws",
            "transient",
            "true",
            "try",
            "void",
            "volatile",
            "while",
            "_"
    );

    private ModuleRequires() {
    }

    public record Missing(Path jar, String module, String usedClass) {
    }

    public static List<Missing> missing(
            Modules.Declaration declaration,
            Path classes,
            List<Path> classpath,
            Jdk jdk,
            int release
    ) throws IOException {
        Map<Path, String> names = new LinkedHashMap<>();
        for (Path p : classpath) {
            String declared = Modules.declaredName(p);
            if (declared != null || !Files.isDirectory(p))
                names.put(p, declared != null ? declared : Modules.automaticName(p));
        }
        Set<String> readable = readable(declaration, names);
        Set<String> used = new TreeSet<>(ClassFiles.namedClasses(classes));
        used.removeAll(ClassFiles.classesIn(classes).keySet());
        Map<Path, Set<String>> unread = new LinkedHashMap<>();
        Map<String, Path> packages = new HashMap<>();
        for (Path p : classpath) {
            Set<String> provided = ClassFiles.classesIn(p).keySet();
            String name = names.get(p);
            boolean read = name == null || readable.contains(name);
            if (read) used.removeAll(provided);
            else unread.put(p, provided);
            if (name != null && (read || Modules.declaredName(p) != null))
                for (String c : provided) packages.putIfAbsent(packageOf(c), p);
        }
        List<Missing> out = new ArrayList<>();
        Set<String> platform = null;
        for (Map.Entry<Path, Set<String>> e : unread.entrySet()) {
            Path jar = e.getKey();
            Optional<String> hit = used.stream().filter(e.getValue()::contains).findFirst();
            if (hit.isEmpty()) continue;
            used.removeAll(e.getValue());
            if (platform == null) platform = platformPackages(jdk, release);
            Set<String> own = new HashSet<>();
            for (String c : e.getValue()) own.add(packageOf(c));
            boolean split = own.stream().anyMatch(platform::contains)
                    || own.stream().anyMatch(x -> !packages.getOrDefault(x, jar).equals(jar));
            if (split || !isModuleName(names.get(jar))) continue;
            own.forEach(x -> packages.put(x, jar));
            out.add(new Missing(jar, names.get(jar), hit.get().replace('/', '.')));
        }
        return out;
    }

    private static Set<String> readable(Modules.Declaration declaration, Map<Path, String> names) {
        Map<String, Path> byName = new LinkedHashMap<>();
        names.forEach((p, n) -> byName.putIfAbsent(n, p));
        Set<String> out = new HashSet<>();
        Deque<String> next = new ArrayDeque<>(declaration.requires());
        while (!next.isEmpty()) {
            String name = next.remove();
            if (!out.add(name) || !byName.containsKey(name)) continue;
            Modules.Descriptor d = Modules.descriptor(byName.get(name));
            if (d != null) {
                next.addAll(d.transitive());
                continue;
            }
            for (Map.Entry<Path, String> e : names.entrySet()) {
                if (Modules.declaredName(e.getKey()) != null && Modules.descriptor(e.getKey()) == null)
                    next.add(e.getValue());
            }
        }
        return out;
    }

    private static Set<String> platformPackages(Jdk jdk, int release) throws IOException {
        Path symbols = jdk.home().resolve("lib").resolve("ct.sym");
        if (!Files.isRegularFile(symbols)) return Set.of();
        Set<String> out = new HashSet<>(), before = new HashSet<>();
        char wanted = versionCode(release), previous = versionCode(release - 1);
        try (ZipFile z = new ZipFile(symbols.toFile())) {
            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                String[] path = e.nextElement().getName().split("/", 3);
                if (path.length < 3 || !path[2].endsWith(".sig") || !path[2].contains("/")) continue;
                if (path[0].indexOf(wanted) >= 0) out.add(packageOf(path[2]));
                if (path[0].indexOf(previous) >= 0) before.add(packageOf(path[2]));
            }
        }
        return out.isEmpty() ? before : out;
    }

    private static boolean isModuleName(String name) {
        for (String part : name.split("\\.", -1)) {
            if (!part.matches("[\\p{L}_$][\\p{L}\\p{Nd}_$]*") || KEYWORDS.contains(part)) return false;
        }
        return true;
    }

    private static char versionCode(int release) {
        return Character.toUpperCase(Character.forDigit(release, Character.MAX_RADIX));
    }

    private static String packageOf(String path) {
        return path.substring(0, Math.max(0, path.lastIndexOf('/')));
    }
}
