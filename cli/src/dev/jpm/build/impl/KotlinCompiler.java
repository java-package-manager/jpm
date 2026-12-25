package dev.jpm.build.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Compiler;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Resolver;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class KotlinCompiler {
    private KotlinCompiler() {
    }

    public static final String MAIN = "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler";

    public record Request(
            String label,
            String moduleName,
            Manifest.Kotlin kotlin,
            Jdk jdk,
            int release,
            List<Path> sourceRoots,
            List<Path> excludes,
            List<Path> classpath,
            List<Path> friends,
            Path outDir,
            Path stateFile,
            Path javaState
    ) {
    }

    record State(
            String key,
            String classpath,
            Map<String, String> kotlin,
            Map<String, String> java,
            Map<String, String> declarations
    ) {
    }

    public static List<Path> sources(List<Path> roots, List<Path> excludes) {
        List<Path> out = new ArrayList<>();
        for (Path root : roots) {
            for (Path p : Fs.files(root, ".kt")) {
                if (excludes.stream().noneMatch(p::startsWith)) out.add(p);
            }
        }
        return out;
    }

    public static boolean compile(Builder b, Request r) {
        List<Path> kt = sources(r.sourceRoots, r.excludes);
        if (kt.isEmpty()) {
            Fs.deleteTree(r.outDir);
            Fs.deleteTree(r.stateFile);
            Fs.deleteTree(work(r));
            return false;
        }
        if (r.kotlin == null) {
            throw new JpmException(r.label + " has Kotlin sources (" + kt.getFirst()
                    + "), but no \"kotlin\" version in its " + Manifest.FILE
                    + ". Add one, e.g. \"kotlin\": \"2.2.20\", and the standard library,"
                    + " org.jetbrains.kotlin:kotlin-stdlib, to \"runtime\"");
        }
        List<Path> java = new ArrayList<>();
        for (Path root : r.sourceRoots) {
            for (Path p : Fs.files(root, ".java"))
                if (r.excludes.stream().noneMatch(p::startsWith)) java.add(p);
        }
        Hash h = new Hash()
                .add("kotlinc-v3")
                .add(r.kotlin.toString())
                .add(r.jdk.id())
                .add(Integer.toString(r.release))
                .add(r.moduleName);
        for (Path p : r.friends) h.add("friend " + p);
        String key = h.hex();
        Hash cp = new Hash();
        for (Path p : r.classpath) cp.add(p + " " + stamp(p));
        String classpath = cp.hex();
        State now = new State(key, classpath, hashes(kt), hashes(java), new TreeMap<>());

        State before = Files.isDirectory(r.outDir) ? readState(r.stateFile) : null;
        if (before != null && !before.key().equals(key)) before = null;
        if (before != null && before.classpath().equals(classpath) && before.kotlin().equals(now.kotlin())) {
            if (before.java().equals(now.java())) return false;
            if (sameDeclarations(r, before, now)) {
                Log.debug(r.label + ": kotlinc is not needed, only the bodies of Java methods changed");
                writeState(r.stateFile, now);
                return false;
            }
        }

        if (r.classpath.stream().noneMatch(p -> p.getFileName().toString().startsWith("kotlin-stdlib"))) {
            throw new JpmException(r.label + ": the Kotlin standard library is not on the classpath. Add"
                    + " \"org.jetbrains.kotlin:kotlin-stdlib\": \"" + r.kotlin.version()
                    + "\" to \"runtime\" (or to \"dev\""
                    + " when the platform provides it, as Gradle does for plugins)");
        }
        List<Path> plugins = new ArrayList<>();
        for (String coords : r.kotlin.pluginCoordinates()) plugins.add(plugin(b, coords));
        List<Path> driver = driver(b, r, java);
        if (driver == null || !incremental(r, driver, plugins, kt, java, before, now)) {
            List<Path> compiler = b.resolveTool(
                    List.of(new Resolver.Root(
                            "kotlinc " + r.kotlin.version(),
                            DepKey.maven("org.jetbrains.kotlin", "kotlin-compiler-embeddable"),
                            r.kotlin.version()
                    )),
                    null,
                    Graph.Walk.RUNTIME
            );
            full(r, compiler, plugins, kt, java);
        }
        writeState(r.stateFile, now);
        return true;
    }

    private static Map<String, String> hashes(List<Path> files) {
        Map<String, String> out = new TreeMap<>();
        for (Path p : files) out.put(p.toString(), Hash.sha256(p));
        return out;
    }

    private static boolean sameDeclarations(Request r, State before, State now) {
        if (r.javaState == null || !before.java().keySet().equals(now.java().keySet())) return false;
        now.declarations().putAll(before.declarations());
        Map<String, String> recorded = Compiler.recordedDeclarations(r.sourceRoots, r.javaState);
        List<Path> changed = new ArrayList<>();
        for (Map.Entry<String, String> e : before.java().entrySet()) {
            if (e.getValue().equals(now.java().get(e.getKey()))) continue;
            String known = recorded.get(e.getKey() + " " + e.getValue());
            if (known != null) now.declarations().put(e.getKey(), known);
            if (!now.declarations().containsKey(e.getKey())) return false;
            changed.add(Path.of(e.getKey()));
        }
        return Compiler.declarations(
                r.jdk,
                changed,
                r.stateFile.resolveSibling(r.stateFile.getFileName() + ".declarations")
        )
                .equals(changed.stream().map(p -> now.declarations().get(p.toString())).toList());
    }

    private static List<Path> driver(Builder b, Request r, List<Path> java) {
        if (r.javaState == null
                || r.kotlin.args().contains(Fragments.MULTIPLATFORM)
                || java.stream().anyMatch(p -> p.toString().contains(",")))
            return null;
        String version = r.kotlin.version();
        if (version.startsWith("0.") || version.startsWith("1.")) return null;
        try {
            List<Path> tools = b.resolveTool(
                    List.of(new Resolver.Root(
                            "Kotlin build tools " + version,
                            DepKey.maven("org.jetbrains.kotlin", "kotlin-build-tools-impl"),
                            version
                    )),
                    null,
                    Graph.Walk.RUNTIME
            );
            return Helpers.classpath(r.jdk, KotlinDriver.CLASS, KotlinDriver.SOURCE, tools);
        } catch (JpmException e) {
            Log.debug(r.label + ": compiling every Kotlin file, without Kotlin's build tools: " + e.getMessage());
            return null;
        }
    }

    private static boolean incremental(
            Request r,
            List<Path> driver,
            List<Path> plugins,
            List<Path> kt,
            List<Path> java,
            State before,
            State now
    ) {
        Path work = work(r);
        if (before == null || !Files.isDirectory(work.resolve("caches"))) {
            Fs.deleteTree(work);
            Fs.deleteTree(r.outDir);
            before = null;
        }
        Fs.mkdirs(r.outDir);
        Fs.mkdirs(work);
        String outputs = Builder.treeKey(List.of(r.outDir)), state = before == null ? null : Fs.read(r.stateFile);
        Fs.deleteTree(r.stateFile);

        List<String> lines =
                new ArrayList<>(List.of(work.toString(), r.stateFile.toAbsolutePath().getParent().toString()));
        List<String> entries = new ArrayList<>(), snapshots = new ArrayList<>();
        Set<String> own = new TreeSet<>();
        for (Path p : r.classpath) {
            if (!Files.exists(p)) continue;
            String name = new Hash().add(p.toString()).add(stamp(p)).hex().substring(0, 32) + ".bin";
            entries.add(p.toString());
            if (Files.isDirectory(p)) {
                snapshots.add(work.resolve("snapshots").resolve(name).toString());
                own.add(name);
            } else {
                snapshots.add(Fs.home()
                        .resolve("cache")
                        .resolve("kotlin-snapshots")
                        .resolve(r.kotlin.version())
                        .resolve(name)
                        .toString());
            }
        }
        for (Path p : Fs.files(work.resolve("snapshots"), null))
            if (!own.contains(p.getFileName().toString())) Fs.deleteTree(p);
        List<String> args = arguments(r, plugins, r.outDir);
        if (!java.isEmpty())
            args.add("-Xjava-source-roots=" + String.join(",", java.stream().map(Path::toString).toList()));
        for (List<String> list : List.of(entries, snapshots, args)) add(lines, list);
        if (before == null) {
            lines.add("unknown");
        } else {
            List<String> modified = new ArrayList<>(), removed = new ArrayList<>();
            difference(before.kotlin(), now.kotlin(), modified, removed);
            difference(before.java(), now.java(), modified, removed);
            lines.add("known");
            add(lines, modified);
            add(lines, removed);
        }
        for (Path p : kt) lines.add(p.toString());
        for (Path p : java) lines.add(p.toString());
        Path argFile = r.stateFile.resolveSibling(r.outDir.getFileName() + ".args");
        Fs.write(argFile, String.join("\n", lines) + "\n");
        Log.debug(r.label + ": kotlinc " + r.kotlin.version() + (before == null ? " on " : ", incrementally, on ")
                + kt.size() + " Kotlin and " + java.size() + " Java file(s)");
        List<String> command = command(r, driver, KotlinDriver.CLASS);
        command.add(argFile.toString());
        Exec.Result res = kotlinc(r, command);
        String out = (res.out() + res.err()).strip();
        if (res.ok()) {
            Log.tool(out);
            return true;
        }
        if (res.exit() == KotlinDriver.COMPILATION_FAILED) {
            if (state != null && Builder.treeKey(List.of(r.outDir)).equals(outputs)) Fs.write(r.stateFile, state);
            Log.tool(out);
            throw new JpmException(r.label + ": Kotlin compilation failed");
        }
        Log.debug(r.label + ": Kotlin's build tools failed, compiling every file:\n" + out);
        Fs.deleteTree(work);
        return false;
    }

    private static void add(List<String> lines, List<String> list) {
        lines.add(Integer.toString(list.size()));
        lines.addAll(list);
    }

    private static void difference(
            Map<String, String> before,
            Map<String, String> now,
            List<String> modified,
            List<String> removed
    ) {
        for (Map.Entry<String, String> e : now.entrySet())
            if (!e.getValue().equals(before.get(e.getKey()))) modified.add(e.getKey());
        for (String f : before.keySet())
            if (!now.containsKey(f)) removed.add(f);
    }

    private static Path work(Request r) {
        return r.outDir.resolveSibling(r.outDir.getFileName() + "-incremental");
    }

    private static void full(Request r, List<Path> compiler, List<Path> plugins, List<Path> kt, List<Path> java) {
        Log.debug(r.label + ": kotlinc " + r.kotlin.version() + " on " + kt.size() + " Kotlin and " + java.size()
                + " Java file(s)");
        Path tmp = r.outDir.resolveSibling(r.outDir.getFileName() + ".tmp");
        Fs.deleteTree(r.stateFile);
        Fs.deleteTree(work(r));
        run(r, compiler, plugins, kt, java, tmp);
        Fs.deleteTree(r.outDir);
        try {
            Fs.replace(tmp, r.outDir);
        } catch (IOException e) {
            throw JpmException.io("Could not move " + tmp + " to " + r.outDir, e);
        }
    }

    private static List<String> arguments(Request r, List<Path> plugins, Path out) {
        List<String> args = new ArrayList<>();
        args.add("-d");
        args.add(out.toString());
        if (!r.classpath.isEmpty()) {
            args.add("-classpath");
            args.add(Compiler.join(r.classpath));
        }
        args.add("-jdk-home");
        args.add(r.jdk.home().toString());
        args.add("-jvm-target");
        args.add(r.release <= 8 ? "1.8" : Integer.toString(r.release));
        if (r.release < r.jdk.major())
            args.add("-Xjdk-release=" + (r.release <= 8 ? "1.8" : Integer.toString(r.release)));
        args.add("-module-name");
        args.add(r.moduleName);
        args.add("-no-stdlib");
        args.add("-no-reflect");
        args.add("-java-parameters");
        for (Path p : plugins) args.add("-Xplugin=" + p);
        if (!r.friends.isEmpty())
            args.add("-Xfriend-paths=" + String.join(",", r.friends.stream().map(Path::toString).toList()));
        for (String a : r.kotlin.args())
            if (!a.startsWith("-J")) args.add(a);
        return args;
    }

    private static List<String> command(Request r, List<Path> classpath, String main) {
        List<String> command = new ArrayList<>();
        command.add(r.jdk.java());
        for (String a : r.kotlin.args())
            if (a.startsWith("-J")) command.add(a.substring(2));
        command.add("-Djava.awt.headless=true");
        command.add("-cp");
        command.add(Compiler.join(classpath));
        command.add(main);
        return command;
    }

    private static void run(
            Request r,
            List<Path> compiler,
            List<Path> plugins,
            List<Path> kt,
            List<Path> java,
            Path tmp
    ) {
        Fs.deleteTree(tmp);
        Fs.mkdirs(tmp);
        List<String> args = arguments(r, plugins, tmp);
        List<String> command = command(r, compiler, MAIN);
        for (Path p : kt) args.add(p.toString());
        for (Path p : java) args.add(p.toString());
        Path argFile = r.stateFile.resolveSibling(r.outDir.getFileName() + ".args");
        Fs.write(argFile, String.join("\n", args.stream().map(KotlinCompiler::quote).toList()) + "\n");
        command.add("@" + argFile);
        Exec.Result res = kotlinc(r, command);
        String out = (res.out() + res.err()).strip();
        if (!res.ok()) {
            Fs.deleteTree(tmp);
            Log.tool(out);
            throw new JpmException(r.label + ": Kotlin compilation failed");
        }
        Log.tool(out);
    }

    private static Exec.Result kotlinc(Request r, List<String> command) {
        try (Log.Progress ignored = Log.working("Compiling", r.label + " with kotlinc " + r.kotlin.version())) {
            return Exec.capture(null, command);
        }
    }

    private static State readState(Path file) {
        if (!Files.isRegularFile(file)) return null;
        try {
            if (!(Jsonc.parse(Fs.read(file)) instanceof Map<?, ?> root)) return null;
            return new State(
                    String.valueOf(root.get("key")),
                    String.valueOf(root.get("classpath")),
                    strings(root.get("kotlin")),
                    strings(root.get("java")),
                    strings(root.get("declarations"))
            );
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, String> strings(Object o) {
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) out.put((String) e.getKey(), (String) e.getValue());
        return out;
    }

    private static void writeState(Path file, State st) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("key", st.key());
        root.put("classpath", st.classpath());
        root.put("kotlin", st.kotlin());
        root.put("java", st.java());
        root.put("declarations", st.declarations());
        Fs.write(file, Jsonc.write(root) + "\n");
    }

    static Path plugin(Builder b, String coords) {
        String[] p = coords.split(":");
        List<Path> jars = b.resolveTool(
                List.of(new Resolver.Root("kotlin plugin " + coords, DepKey.maven(p[0], p[1]), p[2])),
                null,
                Graph.Walk.RUNTIME
        );
        String prefix = p[1] + "-" + p[2];
        for (Path j : jars)
            if (j.getFileName().toString().startsWith(prefix)) return j;
        if (jars.isEmpty()) throw new JpmException("Kotlin compiler plugin " + coords + " has no jar");
        return jars.getFirst();
    }

    private static String stamp(Path p) {
        try {
            if (Files.isDirectory(p)) return Builder.treeKey(List.of(p));
            return Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return "missing";
        }
    }

    static String quote(String s) {
        if (s.isEmpty() || s.chars().anyMatch(c -> c == ' ' || c == '"' || c == '\'' || c == '\\' || c == '\t')) {
            return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return s;
    }
}
