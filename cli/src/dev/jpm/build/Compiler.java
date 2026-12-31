package dev.jpm.build;

import dev.jpm.api.log.Log;
import dev.jpm.build.impl.ClassInfo;
import dev.jpm.build.impl.CompileState;
import dev.jpm.build.impl.Helpers;
import dev.jpm.build.impl.JavacDriver;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Incremental javac driver. It runs javac through a small program on the project's JDK ({@link JavacDriver}), which
 * reports what javac knows about every source: the classes and names it uses, the classes it became, and what
 * annotation processors generated from it.
 *
 * <ul>
 *   <li>Per module: if the inputs key (classpath, defines, JDK, flags, {@code module-info.java}) changes, everything is
 *       rebuilt.</li>
 *   <li>Per file: changed sources are recompiled, and with them every source that uses a class whose signature or
 *       constants changed, directly or through the signatures of other classes, and every source that uses the name of
 *       a class that is new. That class may be from another workspace module, a class directory on the classpath
 *       ({@link Visible}). The sources recompiled so far are always compiled together, so the result does not depend
 *       on the order.</li>
 *   <li>Annotation processors that declare themselves incremental (as Gradle defines it) keep a module incremental:
 *       what they generated belongs to its source, and the sources an aggregating processor reads are part of every
 *       compile. With any other processor every source is compiled.</li>
 * </ul>
 */
public final class Compiler {
    private Compiler() {
    }

    /**
     * What code compiled against class directories sees of them: {@code classes} with their signatures and constants, by
     * name, and {@code rest}, a hash of what is not a class or cannot be read as one, {@code module-info.class} most of
     * all. Resources, private members and method bodies are in neither.
     */
    public record Visible(String rest, Map<String, ClassInfo> classes) {
        static final Visible NOTHING = new Visible("", Map.of());

        /**
         * What is seen of one directory: taken from the {@code <dir>.state.json} this compiler wrote for it, or read from
         * the class files (Kotlin, Groovy and Scala classes copied in, or a directory without a state).
         */
        static Visible in(Path dir) {
            CompileState st = CompileState.read(dir.resolveSibling(dir.getFileName() + ".state.json"));
            Map<String, ClassInfo> classes = new TreeMap<>();
            Hash rest = new Hash();
            for (Path f : Fs.files(dir, ".class")) {
                String c = Fs.slash(dir.relativize(f));
                c = c.substring(0, c.length() - ".class".length());
                ClassInfo ci = st == null || c.endsWith("module-info") ? null : st.classes.get(c);
                if (ci == null && !c.endsWith("module-info")) {
                    try {
                        ci = ClassInfo.read(Files.readAllBytes(f));
                    } catch (IOException | RuntimeException e) {
                        ci = null;
                    }
                }
                if (ci == null) rest.add(c).add(Hash.sha256(f));
                else classes.put(c, ci);
            }
            return new Visible(rest.hex(), classes);
        }

        /**
         * What is seen of several directories, where the first one that has a class wins.
         */
        static Visible all(List<Visible> dirs) {
            Map<String, ClassInfo> classes = new TreeMap<>();
            for (Visible v : dirs) v.classes.forEach(classes::putIfAbsent);
            return new Visible("", classes);
        }

        /**
         * A hash of all that is seen.
         */
        String hash() {
            Hash h = new Hash().add(rest);
            hashes().forEach((name, hash) -> h.add(name).add(hash));
            return h.hex();
        }

        private Map<String, String> hashes() {
            Map<String, String> out = new TreeMap<>();
            classes.forEach(
                    (name, c) -> out.put(name, new Hash().add(c.abi()).add(c.constants()).hex().substring(0, 16))
            );
            return out;
        }
    }

    /**
     * How a request runs javac: {@code run} runs the command of a process, {@code output} gets what javac printed. Both are
     * called on the thread that compiles.
     */
    public record Runner(Function<List<String>, Exec.Result> run, Consumer<String> output) {
    }

    /**
     * One javac run. The files annotation processors write next to the classes go to {@code filesDir}, or with the
     * classes into {@code outDir} when it is null. The module's classes from other languages are in {@code otherClasses},
     * folders on the classpath whose changes recompile the sources that use them. {@code upstream} is
     * what the module sees of the class directories on its classpath, and {@code runner} runs javac.
     */
    public record Request(
            String label,
            Jdk jdk,
            int release,
            List<Path> sourceRoots,
            List<Path> classpath,
            List<Path> processorPath,
            Path outDir,
            Path stateFile,
            List<String> extraArgs,
            String inputsKey,
            List<Path> excludes,
            Path filesDir,
            List<Path> otherClasses,
            Visible upstream,
            Runner runner
    ) {
        /**
         * A request whose javac gets a process of its own, and which logs what it prints when it ends.
         */
        public Request(
                String label,
                Jdk jdk,
                int release,
                List<Path> sourceRoots,
                List<Path> classpath,
                List<Path> processorPath,
                Path outDir,
                Path stateFile,
                List<String> extraArgs,
                String inputsKey,
                List<Path> excludes,
                Path filesDir,
                List<Path> otherClasses
        ) {
            this(
                    label,
                    jdk,
                    release,
                    sourceRoots,
                    classpath,
                    processorPath,
                    outDir,
                    stateFile,
                    extraArgs,
                    inputsKey,
                    excludes,
                    filesDir,
                    otherClasses,
                    Visible.NOTHING,
                    new Runner(command -> Exec.capture(null, command), Log::tool)
            );
        }

        /**
         * This request with javac run by {@code runner}.
         */
        Request with(Runner runner) {
            return new Request(
                    label,
                    jdk,
                    release,
                    sourceRoots,
                    classpath,
                    processorPath,
                    outDir,
                    stateFile,
                    extraArgs,
                    inputsKey,
                    excludes,
                    filesDir,
                    otherClasses,
                    upstream,
                    runner
            );
        }

        /**
         * This request with the classes of other modules on its classpath, whose changes recompile the sources that use
         * them. They are not in {@code inputsKey}.
         */
        Request seeing(Visible upstream) {
            return new Request(
                    label,
                    jdk,
                    release,
                    sourceRoots,
                    classpath,
                    processorPath,
                    outDir,
                    stateFile,
                    extraArgs,
                    inputsKey,
                    excludes,
                    filesDir,
                    otherClasses,
                    upstream,
                    runner
            );
        }

        /**
         * A request that puts the files processors write with the classes.
         */
        public Request(
                String label,
                Jdk jdk,
                int release,
                List<Path> sourceRoots,
                List<Path> classpath,
                List<Path> processorPath,
                Path outDir,
                Path stateFile,
                List<String> extraArgs,
                String inputsKey,
                List<Path> excludes
        ) {
            this(
                    label,
                    jdk,
                    release,
                    sourceRoots,
                    classpath,
                    processorPath,
                    outDir,
                    stateFile,
                    extraArgs,
                    inputsKey,
                    excludes,
                    null,
                    List.of()
            );
        }

        /**
         * A request without folders to leave out of the sources.
         */
        public Request(
                String label,
                Jdk jdk,
                int release,
                List<Path> sourceRoots,
                List<Path> classpath,
                List<Path> processorPath,
                Path outDir,
                Path stateFile,
                List<String> extraArgs,
                String inputsKey
        ) {
            this(
                    label,
                    jdk,
                    release,
                    sourceRoots,
                    classpath,
                    processorPath,
                    outDir,
                    stateFile,
                    extraArgs,
                    inputsKey,
                    List.of(),
                    null,
                    List.of()
            );
        }
    }

    /**
     * What one javac run reported and wrote: classes in {@code classes}, generated sources in {@code generated}.
     */
    private record Compiled(CompileState state, Path classes, Path generated) {
    }

    /**
     * Compiles if needed. Returns true if javac ran.
     */
    public static boolean compile(Request r) {
        Map<String, Path> sources = sources(r.sourceRoots, r.excludes);
        String key = key(r);
        Map<String, String> hashes = new TreeMap<>();
        for (Map.Entry<String, Path> e : sources.entrySet()) hashes.put(e.getKey(), Hash.sha256(e.getValue()));

        CompileState old = CompileState.read(r.stateFile);
        if (sources.isEmpty()) {
            Fs.deleteTree(r.outDir);
            Fs.mkdirs(r.outDir);
            CompileState s = new CompileState();
            s.key = key;
            s.write(r.stateFile);
            return false;
        }
        String stamp = r.otherClasses.isEmpty() ? "" : Builder.treeKey(r.otherClasses);
        if (old == null || !key.equals(old.key) || !Files.isDirectory(r.outDir)) {
            full(r, sources, hashes, key, stamp, old == null ? "no build to start from" : "the inputs changed");
            return true;
        }
        Set<String> changed = new TreeSet<>(), removed = new TreeSet<>(old.sources.keySet());
        for (Map.Entry<String, String> e : hashes.entrySet()) {
            CompileState.Source before = old.sources.get(e.getKey());
            if (before == null || !e.getValue().equals(before.hash)) changed.add(e.getKey());
        }
        removed.removeAll(hashes.keySet());
        removed.remove(JavacDriver.AGGREGATING);
        boolean othersChanged = !stamp.equals(old.otherStamp);
        Map<String, String> upstream = r.upstream.hashes();
        boolean upstreamChanged = !upstream.equals(old.upstream);
        if (changed.isEmpty() && removed.isEmpty() && !othersChanged && !upstreamChanged) return false;
        if (old.alwaysFull != null && !(changed.isEmpty() && removed.isEmpty())) {
            full(r, sources, hashes, key, stamp, old.alwaysFull);
            return true;
        }
        Map<String, CompileState.Other> others =
                othersChanged ? CompileState.readOthers(r.otherClasses) : Map.copyOf(old.others);
        Changes start = new Changes();
        for (String c : union(old.others.keySet(), others.keySet())) {
            CompileState.Other was = old.others.get(c), now = others.get(c);
            start.compare(c, was == null ? null : was.info(), now == null ? null : now.info());
            if (was == null || now == null || !was.bytes().equals(now.bytes())) start.declarations.add(c);
        }
        if (upstreamChanged) start.compareUpstream(old.upstream, upstream);
        if (old.alwaysFull != null && !start.isEmpty()) {
            full(r, sources, hashes, key, stamp, old.alwaysFull);
            return true;
        }
        for (String s : removed)
            for (String c : old.sources.get(s).classes) start.compare(c, old.classes.get(c), null);
        for (String s : removed) start.declarations.addAll(old.sources.get(s).classes);
        List<ClassInfo> otherInfos =
                concat(others.values().stream().map(CompileState.Other::info).toList(), r.upstream.classes().values());
        Set<String> batch = new TreeSet<>(changed);
        batch.addAll(dependents(old, start, otherInfos));
        batch.removeAll(removed);
        if (batch.isEmpty() && removed.isEmpty()) {
            old.others.clear();
            old.others.putAll(others);
            old.otherStamp = stamp;
            old.upstream.clear();
            old.upstream.putAll(r.upstream.hashes());
            old.write(r.stateFile);
            return false;
        }
        String reason = incremental(r, sources, hashes, old, others, otherInfos, stamp, start, removed, batch);
        if (reason != null) full(r, sources, hashes, key, stamp, reason);
        return true;
    }

    /**
     * What changed between two builds, as the sources that were not compiled again see it.
     */
    private static final class Changes {
        /**
         * classes that are gone, or whose signatures or constants changed
         */
        final Set<String> classes = new TreeSet<>();
        /**
         * simple names of classes that are new
         */
        final Set<String> names = new TreeSet<>();
        /**
         * classes with a changed declaration that javac does not look at, but annotation processors may
         */
        final Set<String> declarations = new TreeSet<>();

        void compare(String name, ClassInfo before, ClassInfo now) {
            if (before == null && now == null) return;
            if (before == null) names.add(simpleName(name));
            else if (!before.seenAs(now)) classes.add(name);
        }

        /**
         * Compares the classes of other modules by their hashes.
         */
        void compareUpstream(Map<String, String> before, Map<String, String> now) {
            Set<String> packages = new TreeSet<>();
            for (String c : now.keySet()) packages.add(packageOf(c));
            for (String c : union(before.keySet(), now.keySet())) {
                String was = before.get(c), is = now.get(c);
                if (was != null && was.equals(is)) continue;
                declarations.add(c);
                if (was == null) names.add(simpleName(c));
                else classes.add(c);
                if (is == null && !packages.contains(packageOf(c))) classes.add(packageOf(c) + "/*");
            }
        }

        private static String simpleName(String cls) {
            return cls.substring(Math.max(cls.lastIndexOf('/'), cls.lastIndexOf('$')) + 1);
        }

        boolean isEmpty() {
            return classes.isEmpty() && names.isEmpty() && declarations.isEmpty();
        }
    }

    /**
     * Compiles {@code batch} and the sources it affects. Returns null, or why every source has to be compiled instead.
     * Then, and when the compilation fails, the classes and the state are as they were. A build that is interrupted
     * leaves no state, so the next one compiles everything.
     */
    private static String incremental(
            Request r,
            Map<String, Path> sources,
            Map<String, String> hashes,
            CompileState old,
            Map<String, CompileState.Other> others,
            List<ClassInfo> otherInfos,
            String stamp,
            Changes start,
            Set<String> removed,
            Set<String> batch
    ) {
        for (String s : sources.keySet()) {
            CompileState.Source before = old.sources.get(s);
            if (before != null && before.aggregated
                    || s.endsWith("module-info.java")
                    || s.endsWith("package-info.java"))
                batch.add(s);
        }
        CompileState.Source aggregate = old.sources.get(JavacDriver.AGGREGATING);
        Path moduleInfo = Modules.moduleInfo(r.sourceRoots);
        Path aside = r.outDir.resolveSibling(r.outDir.getFileName() + ".old");
        Fs.deleteTree(aside);
        Set<String> gone = new TreeSet<>();
        SetAside moved = new SetAside(r, aside);
        boolean installing = false;
        try {
            Files.deleteIfExists(r.stateFile);
            if (moduleInfo != null)
                for (String c : union(old.others.keySet(), others.keySet())) moved.drop(c);
            while (true) {
                if (batch.containsAll(sources.keySet())) return "every source is affected";
                gone.addAll(removed);
                gone.addAll(batch);
                if (old.aggregating) gone.add(JavacDriver.AGGREGATING);
                for (String s : gone)
                    if (old.sources.containsKey(s)) moved.aside(old.sources.get(s));
                if (batch.isEmpty()) {
                    if (aggregate != null) return "an annotation processor has nothing left to read";
                    break;
                }
                Log.debug(r.label + ": recompiling " + batch.size() + " of " + sources.size() + " file(s)");
                Compiled c = javac(r, sources, batch, r.outDir);
                CompileState now = c.state;
                if (now.alwaysFull != null) return now.alwaysFull;
                if (aggregate != null && batch.stream().noneMatch(s -> now.sources.get(s).aggregated))
                    return "an annotation processor has nothing left to read";
                for (String cls : now.classes.keySet()) {
                    if (old.ownerOf(cls, gone) != null) return cls + " is declared twice";
                    if (moduleInfo != null && newPackage(old, cls)) return "the module has a new package";
                    if (renamedInCase(old, cls)) return "the case of a package changed to " + packageOf(cls);
                }
                for (CompileState.Source s : now.sources.values())
                    for (String f : s.files)
                        if (moved.exists(f)) return f + " is generated twice";
                Changes all = changes(old, now, gone, start);
                Set<String> next = new TreeSet<>(batch);
                next.addAll(dependents(old, all, concat(otherInfos, now.classes.values())));
                next.removeAll(removed);
                if (next.equals(batch)) {
                    installing = true;
                    for (String s : gone) {
                        CompileState.Source src = old.sources.remove(s);
                        if (src != null) old.classes.keySet().removeAll(src.classes);
                    }
                    old.sources.putAll(now.sources);
                    old.classes.putAll(now.classes);
                    old.aggregating |= now.aggregating;
                    install(r, c);
                    break;
                }
                batch = next;
            }
            installing = true;
            for (String s : removed) {
                CompileState.Source src = old.sources.remove(s);
                if (src != null) old.classes.keySet().removeAll(src.classes);
            }
            for (String s : sources.keySet()) old.sources.get(s).hash = hashes.get(s);
            old.others.clear();
            old.others.putAll(others);
            old.otherStamp = stamp;
            old.upstream.clear();
            old.upstream.putAll(r.upstream.hashes());
            old.write(r.stateFile);
            return null;
        } catch (IOException e) {
            throw JpmException.io("Could not update " + r.outDir, e);
        } finally {
            if (!installing) {
                moved.restore();
                old.write(r.stateFile);
            }
            Fs.deleteTree(aside);
            Fs.deleteTree(temporary(r.outDir));
            Fs.deleteTree(temporary(generatedDir(r)));
        }
    }

    private static Changes changes(CompileState old, CompileState now, Set<String> gone, Changes start) {
        Changes all = new Changes();
        all.classes.addAll(start.classes);
        all.names.addAll(start.names);
        all.declarations.addAll(start.declarations);
        Set<String> before = new TreeSet<>();
        for (String s : gone) {
            CompileState.Source was = old.sources.get(s), is = now.sources.get(s);
            if (was != null) before.addAll(was.classes);
            if (was == null
                    || is == null
                    || !was.declarations.equals(is.declarations)
                    || !was.generated.equals(is.generated)) {
                if (was != null) all.declarations.addAll(was.classes);
                if (is != null) all.declarations.addAll(is.classes);
            }
        }
        for (String c : union(before, now.classes.keySet()))
            all.compare(c, before.contains(c) ? old.classes.get(c) : null, now.classes.get(c));
        Set<String> packages = new TreeSet<>();
        for (Map.Entry<String, CompileState.Source> e : old.sources.entrySet())
            if (!gone.contains(e.getKey()))
                for (String c : e.getValue().classes) packages.add(packageOf(c));
        for (String c : now.classes.keySet()) packages.add(packageOf(c));
        for (String c : before)
            if (!packages.contains(packageOf(c))) all.classes.add(packageOf(c) + "/*");
        return all;
    }

    private static String packageOf(String cls) {
        return cls.substring(0, Math.max(0, cls.lastIndexOf('/')));
    }

    private static boolean newPackage(CompileState old, String cls) {
        return !cls.endsWith("module-info")
                && old.classes.keySet().stream().noneMatch(c -> packageOf(c).equals(packageOf(cls)));
    }

    /**
     * Whether only the case of a package's name changed. Windows and macOS keep the folder of the old name then.
     */
    private static boolean renamedInCase(CompileState old, String cls) {
        String now = packageOf(cls);
        return old.classes.keySet().stream()
                .map(Compiler::packageOf)
                .anyMatch(p -> p.equalsIgnoreCase(now) && !p.equals(now));
    }

    /**
     * Sources that have to be compiled again because of {@code changes}: those that use a changed class or the name of
     * a new one, and of those an annotation processor read, also the ones that use a class with a changed declaration.
     */
    private static Set<String> dependents(CompileState st, Changes changes, List<ClassInfo> moreClasses) {
        Set<String> classes = st.withAbiDependents(changes.classes, moreClasses);
        Set<String> declarations = st.withAbiDependents(changes.declarations, moreClasses);
        Set<String> out = new TreeSet<>();
        for (Map.Entry<String, CompileState.Source> e : st.sources.entrySet()) {
            CompileState.Source s = e.getValue();
            if (e.getKey().equals(JavacDriver.AGGREGATING)) continue;
            if (!Collections.disjoint(s.refs, classes)
                    || !Collections.disjoint(s.names, changes.names)
                    || s.processed && !Collections.disjoint(s.refs, declarations))
                out.add(e.getKey());
        }
        return out;
    }

    /**
     * The files of recompiled sources, set aside so that javac does not see them and a failed build can put them back.
     */
    private static final class SetAside {
        private final Request r;
        private final Path aside;
        private final Map<Path, Path> moved = new LinkedHashMap<>();

        SetAside(Request r, Path aside) {
            this.r = r;
            this.aside = aside;
        }

        void drop(String cls) throws IOException {
            move(r.outDir.resolve(cls + ".class"));
        }

        void aside(CompileState.Source s) throws IOException {
            for (String c : s.classes) drop(c);
            for (String f : s.files) move(target(r, f));
        }

        boolean exists(String file) {
            return Files.exists(target(r, file));
        }

        private void move(Path f) throws IOException {
            if (moved.containsKey(f) || !Files.isRegularFile(f)) return;
            Path to = aside.resolve(Integer.toString(moved.size()));
            Files.createDirectories(aside);
            Fs.replace(f, to);
            moved.put(f, to);
        }

        void restore() {
            for (Map.Entry<Path, Path> e : moved.entrySet()) moveInto(e.getValue(), e.getKey());
        }
    }

    private static void full(
            Request r,
            Map<String, Path> sources,
            Map<String, String> hashes,
            String key,
            String stamp,
            String reason
    ) {
        Log.debug(r.label + ": full compile of " + sources.size() + " file(s): " + reason);
        try {
            Compiled c = javac(r, sources, sources.keySet(), null);
            CompileState st = c.state;
            st.key = key;
            st.otherStamp = stamp;
            st.upstream.putAll(r.upstream.hashes());
            st.others.putAll(CompileState.readOthers(r.otherClasses));
            for (Map.Entry<String, String> e : hashes.entrySet()) st.sources.get(e.getKey()).hash = e.getValue();
            Files.deleteIfExists(r.stateFile);
            Fs.deleteTree(r.outDir);
            Fs.mkdirs(r.outDir);
            if (r.filesDir != null) Fs.deleteTree(r.filesDir);
            Fs.deleteTree(generatedDir(r));
            install(r, c);
            st.write(r.stateFile);
        } catch (IOException e) {
            throw JpmException.io("Could not delete " + r.stateFile, e);
        } finally {
            Fs.deleteTree(temporary(r.outDir));
            Fs.deleteTree(temporary(generatedDir(r)));
        }
    }

    private static Map<String, Path> sources(List<Path> roots, List<Path> excludes) {
        Map<String, Path> out = new TreeMap<>();
        for (int i = 0; i < roots.size(); i++) {
            Path root = roots.get(i);
            for (Path p : Fs.files(root, ".java"))
                if (excludes.stream().noneMatch(p::startsWith)) out.put(i + ":" + Fs.slash(root.relativize(p)), p);
        }
        return out;
    }

    /**
     * What every class of the module depends on. Lombok reads {@code lombok.config} files in and above the sources.
     */
    private static String key(Request r) {
        Hash h = new Hash()
                .add(r.inputsKey)
                .add(r.jdk.id())
                .add(Integer.toString(r.release))
                .add(String.join("\u0001", r.extraArgs));
        Path moduleInfo = Modules.moduleInfo(r.sourceRoots);
        if (moduleInfo != null) h.add(moduleInfo.toString()).addFile(moduleInfo);
        if (!r.processorPath.isEmpty()) {
            Set<Path> configs = new TreeSet<>();
            for (Path root : r.sourceRoots) {
                for (Path f : Fs.files(root, "lombok.config")) configs.add(f.toAbsolutePath());
                for (Path d = root.toAbsolutePath().getParent(); d != null; d = d.getParent()) {
                    if (Files.isRegularFile(d.resolve("lombok.config"))) configs.add(d.resolve("lombok.config"));
                }
            }
            for (Path f : configs) h.add(f.toString()).addFile(f);
        }
        return h.hex();
    }

    private static Path generatedDir(Request r) {
        return r.outDir.resolveSibling(r.outDir.getFileName() + "-generated");
    }

    private static Path temporary(Path dir) {
        return dir.resolveSibling(dir.getFileName() + ".tmp");
    }

    private static final String GENERATED_SOURCE = "generated/", OUTPUT_FILE = "files/";

    /**
     * Where a file that an annotation processor wrote goes: its name in the state says whether it is a source.
     */
    private static Path target(Request r, String file) {
        if (file.startsWith(GENERATED_SOURCE))
            return generatedDir(r).resolve(file.substring(GENERATED_SOURCE.length()));
        return (r.filesDir != null ? r.filesDir : r.outDir).resolve(file.substring(OUTPUT_FILE.length()));
    }

    /**
     * Moves what a javac run wrote into place.
     */
    private static void install(Request r, Compiled c) {
        for (Path f : Fs.files(c.classes, null)) {
            String rel = Fs.slash(c.classes.relativize(f));
            moveInto(f, rel.endsWith(".class") ? r.outDir.resolve(rel) : target(r, OUTPUT_FILE + rel));
        }
        for (Path f : Fs.files(c.generated, null)) moveInto(f, generatedDir(r).resolve(c.generated.relativize(f)));
    }

    private static void moveInto(Path from, Path to) {
        try {
            Files.createDirectories(to.getParent());
            Fs.replace(from, to);
        } catch (IOException e) {
            throw JpmException.io("Could not move " + from + " to " + to, e);
        }
    }

    private static <T> Set<T> union(Set<T> a, Set<T> b) {
        Set<T> out = new TreeSet<>(a);
        out.addAll(b);
        return out;
    }

    private static <T> List<T> concat(Collection<T> a, Collection<T> b) {
        List<T> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    /**
     * A hash per source of what it declares, everything but the bodies of methods and initializers: while it stays the
     * same, a compiler of another language that reads the source (kotlinc) sees no difference. Empty if javac failed or
     * is too old for the driver.
     */
    public static List<String> declarations(Jdk jdk, List<Path> files, Path list) {
        if (jdk.major() < 9) return List.of();
        Fs.write(list, String.join("\n", files.stream().map(f -> f.toAbsolutePath().toString()).toList()) + "\n");
        List<String> cmd = new ArrayList<>(List.of(
                jdk.java(),
                "-cp",
                join(driver(jdk)),
                JavacDriver.CLASS,
                JavacDriver.DECLARATIONS,
                list.toString()
        ));
        Exec.Result res = Exec.capture(null, cmd);
        Fs.deleteTree(list);
        return res.ok() ? res.out().strip().lines().toList() : List.of();
    }

    /**
     * The {@link #declarations} of the sources as they were last compiled, by path and content hash with a space between.
     */
    public static Map<String, String> recordedDeclarations(List<Path> sourceRoots, Path stateFile) {
        Map<String, String> out = new HashMap<>();
        CompileState st = CompileState.read(stateFile);
        if (st == null) return out;
        for (Map.Entry<String, Path> e : sources(sourceRoots, List.of()).entrySet()) {
            CompileState.Source s = st.sources.get(e.getKey());
            if (s != null && !s.declarations.isEmpty()) out.put(e.getValue() + " " + s.hash, s.declarations);
        }
        return out;
    }

    private static List<Path> driver(Jdk jdk) {
        return Helpers.classpath(jdk, JavacDriver.CLASS, JavacDriver.SOURCE, List.of());
    }

    /**
     * Compiles the sources {@code keys} into temporary directories and reads what the driver reported. With
     * {@code compiled}, the module's other classes are there.
     */
    private static Compiled javac(Request r, Map<String, Path> sources, Collection<String> keys, Path compiled) {
        Path tmp = temporary(r.outDir), gen = temporary(generatedDir(r));
        Fs.deleteTree(tmp);
        Fs.mkdirs(tmp);
        Fs.deleteTree(gen);
        Path declared = Modules.moduleInfo(r.sourceRoots);
        if (declared != null && r.release < 9) {
            throw JpmException.at(
                    declared,
                    0,
                    r.label + " is a Java module (module-info.java), and modules need target 9 or newer;"
                            + " the target is " + r.release
            )
                    .withHint("set \"target\" to 9 or newer, or remove module-info.java to build for " + r.release);
        }
        List<String> args = new ArrayList<>();
        if (r.jdk.major() >= 9) {
            String refused = r.release < r.jdk.major() ? refusedWithRelease(r.extraArgs) : null;
            if (refused != null) {
                throw new JpmException(r.label + ": \"javacArgs\" has " + refused
                        + ", which javac allows only when the JDK is the"
                        + " target version; build with JDK " + r.release + " (" + r.jdk.id() + " targets " + r.release
                        + " with --release)");
            }
            if (r.release < r.jdk.major()) {
                args.add("--release");
                args.add(Integer.toString(r.release));
            }
        } else {
            args.add("-source");
            args.add(Integer.toString(r.release));
            args.add("-target");
            args.add(Integer.toString(r.release));
        }
        args.add("-encoding");
        args.add("UTF-8");
        args.add("-g");
        args.add("-parameters");
        args.add("-implicit:none");
        args.add("-Xlint:-options");
        args.add("-d");
        args.add(tmp.toString());
        List<Path> cp = new ArrayList<>();
        if (compiled != null && declared == null) cp.add(compiled);
        cp.addAll(r.classpath);
        if (declared != null && r.jdk.major() >= 9) {
            Modules.Declaration decl = Modules.declaration(r.jdk, declared);
            if (compiled != null) {
                args.add("--patch-module");
                args.add(decl.name() + "=" + compiled);
            }
            List<List<Path>> split = Modules.split(decl, cp);
            if (!split.getFirst().isEmpty()) {
                args.add("--module-path");
                args.add(join(split.getFirst()));
            }
            if (!split.get(1).isEmpty()) {
                args.add("-cp");
                args.add(join(split.get(1)));
                if (decl.name() != null) {
                    args.add("--add-reads");
                    args.add(decl.name() + "=ALL-UNNAMED");
                }
            }
        } else if (!cp.isEmpty()) {
            args.add("-cp");
            args.add(join(cp));
        }
        if (r.processorPath.isEmpty()) {
            args.add("-proc:none");
        } else {
            args.add("-processorpath");
            args.add(join(r.processorPath));
            if (r.jdk.major() >= 21) args.add("-proc:full");
            Fs.mkdirs(gen);
            args.add("-s");
            args.add(gen.toString());
        }
        Map<String, String> keyOf = new HashMap<>();
        for (String k : keys) keyOf.put(sources.get(k).toAbsolutePath().toString(), k);
        for (String a : r.extraArgs)
            if (!a.startsWith("-J")) args.add(a);
        Path argFile = r.stateFile.resolveSibling(r.outDir.getFileName() + ".args");
        CompileState st =
                r.jdk.major() < 9 ? plainJavac(r, args, keyOf, argFile) : driver(r, args, keyOf, argFile, tmp, gen);
        if (st.alwaysFull == null && r.extraArgs.stream().anyMatch(a -> a.startsWith("--patch-module")))
            st.alwaysFull = "\"javacArgs\" has --patch-module";
        for (Path f : Fs.files(tmp, ".class")) {
            ClassInfo info = readInfo(f);
            st.classes.put(info.name(), info);
        }
        Set<String> owned = new TreeSet<>();
        for (CompileState.Source s : st.sources.values()) {
            for (String c : s.classes) {
                owned.add(c);
                ClassInfo info = st.classes.get(c);
                if (info == null) continue;
                for (String ref : info.refs())
                    if (!ref.startsWith("java/")) s.refs.add(ref);
            }
        }
        for (String c : st.classes.keySet())
            if (!owned.contains(c) && st.alwaysFull == null)
                st.alwaysFull = "javac did not say which source " + c + " is from";
        return new Compiled(st, tmp, gen);
    }

    private static CompileState driver(
            Request r,
            List<String> args,
            Map<String, String> keyOf,
            Path argFile,
            Path tmp,
            Path gen
    ) {
        Path report = r.stateFile.resolveSibling(r.outDir.getFileName() + ".report");
        List<String> lines =
                new ArrayList<>(List.of(report.toString(), join(r.processorPath), Integer.toString(args.size())));
        lines.addAll(args);
        lines.addAll(sorted(keyOf));
        Fs.write(argFile, String.join("\n", lines) + "\n");
        List<String> command = new ArrayList<>(List.of(r.jdk.java()));
        command.addAll(jvmArgs(r.extraArgs));
        command.addAll(List.of("-cp", join(driver(r.jdk)), JavacDriver.CLASS, argFile.toString()));
        run(r, command);
        CompileState st = report(Fs.read(report), keyOf, tmp, gen);
        Fs.deleteTree(report);
        return st;
    }

    /**
     * The options of the JVM that runs javac, those that {@code "javacArgs"} gives last. It ends after seconds, before the
     * optimizing compiler and a parallel garbage collector pay off, whose threads only slow down the other compilers.
     */
    static List<String> jvmArgs(List<String> javacArgs) {
        List<String> given = javacArgs.stream()
                .filter(a -> a.startsWith("-J"))
                .map(a -> a.substring(2))
                .toList();
        List<String> out = new ArrayList<>(List.of("-XX:TieredStopAtLevel=1"));
        if (given.stream().noneMatch(a -> a.matches("-XX:[+-]Use\\w+GC"))) out.add("-XX:+UseSerialGC");
        out.addAll(given);
        return out;
    }

    /**
     * Compiles with the JDK's own javac command, which reports nothing, so the next build compiles everything too.
     */
    private static CompileState plainJavac(Request r, List<String> args, Map<String, String> keyOf, Path argFile) {
        List<String> all = new ArrayList<>(args);
        all.addAll(sorted(keyOf));
        Fs.write(argFile, String.join("\n", all.stream().map(Compiler::argQuote).toList()) + "\n");
        List<String> command = new ArrayList<>(List.of(r.jdk.javac()));
        for (String a : jvmArgs(r.extraArgs)) command.add("-J" + a);
        command.add("@" + argFile);
        run(r, command);
        CompileState st = new CompileState();
        for (String k : keyOf.values()) st.sources.put(k, new CompileState.Source());
        st.alwaysFull = "incremental builds need JDK 9 or newer, and this is " + r.jdk.id();
        return st;
    }

    /**
     * The files in the order of their keys, so that a processor meets the sources in the same order in every build.
     */
    private static List<String> sorted(Map<String, String> keyOf) {
        return keyOf.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .toList();
    }

    private static void run(Request r, List<String> command) {
        Exec.Result res;
        try (Log.Progress ignored = Log.working("Compiling", r.label)) {
            res = r.runner.run().apply(command);
        }
        r.runner.output().accept((res.out() + res.err()).strip());
        if (!res.ok()) throw new JpmException(r.label + ": compilation failed");
    }

    private static String argQuote(String s) {
        if (s.isEmpty() || s.chars().anyMatch(c -> c == ' ' || c == '"' || c == '\'' || c == '#' || c == '\\')) {
            return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return s;
    }

    /**
     * Reads the driver's report, one fact per line.
     */

    /**
     * The path of {@code file} in {@code dir}, or null when it is elsewhere. javac resolves links in the path of an output
     * folder, and short names on Windows.
     */
    private static String within(Path dir, Path file) {
        Path path = dir.toAbsolutePath().normalize();
        if (file.startsWith(path)) return Fs.slash(path.relativize(file));
        try {
            Path real = dir.toRealPath();
            return file.startsWith(real) ? Fs.slash(real.relativize(file)) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static CompileState report(String text, Map<String, String> keyOf, Path tmp, Path gen) {
        CompileState st = new CompileState();
        for (String k : keyOf.values()) st.sources.put(k, new CompileState.Source());
        CompileState.Source s = new CompileState.Source();
        Map<String, String> byPath = new HashMap<>();
        keyOf.forEach((path, k) -> byPath.put(Path.of(path).normalize().toString(), k));
        for (String line : text.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab < 0) continue;
            String value = line.substring(tab + 1);
            switch (line.substring(0, tab)) {
                case "full" -> st.alwaysFull = value;
                case "aggregating" -> st.aggregating = true;
                case "source" ->
                        s = st.sources.computeIfAbsent(
                                byPath.getOrDefault(value, JavacDriver.AGGREGATING),
                                k -> new CompileState.Source()
                        );
                case "decl" -> s.declarations = value;
                case "generated" -> s.generated = value;
                case "processed" -> s.processed = true;
                case "aggregated" -> s.aggregated = true;
                case "class" -> s.classes.add(value);
                case "ref" -> s.refs.add(value);
                case "name" -> s.names.add(value);
                case "file" -> {
                    Path f = Path.of(value);
                    String source = within(gen, f), rel = within(tmp, f);
                    if (source != null) {
                        s.files.add(GENERATED_SOURCE + source);
                    } else if (rel != null) {
                        if (rel.endsWith(".class")) s.classes.add(rel.substring(0, rel.length() - ".class".length()));
                        else s.files.add(OUTPUT_FILE + rel);
                    } else {
                        st.alwaysFull = "an annotation processor wrote " + value;
                    }
                }
                default -> throw new IllegalStateException(line);
            }
        }
        return st;
    }

    /**
     * Options that javac refuses together with {@code --release}: the JDK's own modules, opened or replaced.
     */
    private static final Set<String> SYSTEM_MODULE_OPTIONS = Set.of("--add-exports", "--add-reads", "--patch-module");

    private static final Set<String> SYSTEM_OPTIONS = Set.of("--system", "--upgrade-module-path");

    /**
     * The first of {@code args} that javac refuses with {@code --release} (ADR 0002), or null.
     */
    static String refusedWithRelease(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i), option = a, value = null;
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 0) {
                option = a.substring(0, eq);
                value = a.substring(eq + 1);
            } else if (i + 1 < args.size()) {
                value = args.get(i + 1);
            }
            if (SYSTEM_OPTIONS.contains(option)) return option;
            if (SYSTEM_MODULE_OPTIONS.contains(option) && value != null) {
                String module = value.split("[/=]", 2)[0];
                if (module.startsWith("java.") || module.startsWith("jdk.")) return option + " " + value;
            }
        }
        return null;
    }

    /**
     * Paths joined with the platform's path separator, for {@code -cp}.
     */
    public static String join(List<Path> paths) {
        return String.join(File.pathSeparator, paths.stream().map(Path::toString).toList());
    }

    private static ClassInfo readInfo(Path file) {
        try {
            return ClassInfo.read(Files.readAllBytes(file));
        } catch (IOException e) {
            throw JpmException.io("Could not read class " + file, e);
        }
    }

    /**
     * Helper for callers to collect a set of class directories and jars.
     */
    public static List<Path> distinct(Collection<Path> in) {
        return new ArrayList<>(new LinkedHashSet<>(in));
    }
}
