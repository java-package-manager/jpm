package dev.jpm.build.impl;

import dev.jpm.Manifest;
import dev.jpm.Manifest.KotlinTarget;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.KotlinLibrary;
import dev.jpm.build.Scripts;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class KotlinTargets {
    private final Builder b;
    private final Map<String, Library> libraries = new HashMap<>();
    private final Map<String, List<Path>> compilers = new HashMap<>();
    private final KotlinMetadata metadata;
    private final CInterop interop;

    record Library(Path klib, Map<String, Path> bindings, Collection<Path> dependencies) {
    }

    public KotlinTargets(Builder b) {
        this.b = b;
        this.metadata = new KotlinMetadata(b, this);
        this.interop = new CInterop(b);
    }

    public static Path output(Project.Module m, String target) {
        return m.dir.resolve("dist").resolve(m.manifest.artifactName + "-" + target);
    }

    public static Path cache(Project.Module m, String target) {
        return m.cacheDir().resolve(target);
    }

    static boolean unbuildable(String target) {
        return KotlinNative.apple(target) && !KotlinNative.mac();
    }

    private KotlinBackend backend(String target) {
        return KotlinBackend.of(b, target, this::compiler);
    }

    List<Path> compiler(String version) {
        return compilers.computeIfAbsent(version, v -> KotlinBackend.compiler(b, v));
    }

    static List<Manifest.Dependency> consumed(Project.Module m, String target) {
        return m.manifest.dependencies(target)
                .stream()
                .filter(d -> d.scope() == Manifest.Scope.RUNTIME)
                .toList();
    }

    public KotlinLibrary publishable(Project.Module m) {
        List<KotlinLibrary.Target> out = new ArrayList<>();
        for (String target : m.manifest.targets.keySet()) {
            boolean jvm = target.equals(KotlinTarget.JVM);
            if (!jvm && unbuildable(target))
                throw new JpmException(m.name() + " cannot be published from here: only macOS builds it for " + target);
            Library library = jvm ? new Library(null, Map.of(), List.of()) : library(m, target);
            out.add(new KotlinLibrary.Target(
                    target,
                    library.klib(),
                    library.bindings(),
                    KotlinMetadata.sources(m, target),
                    consumed(m, target)
            ));
        }
        return new KotlinLibrary(out, metadata.fragments(m));
    }

    private static boolean skipped(Project.Module m, String target) {
        if (!unbuildable(target)) return false;
        Log.warn(m.name() + " is not built for " + target + ": only macOS has what that needs");
        return true;
    }

    public void compile(Project.Module m, String target) {
        if (!skipped(m, target)) library(m, target);
    }

    Library library(Project.Module m, String target) {
        String key = m.name() + " " + target;
        Library known = libraries.get(key);
        if (known != null) return known;
        Library made = compileKlib(m, target);
        libraries.put(key, made);
        return made;
    }

    private Map<String, Path> libraries(List<Graph.Edge> roots, String target, Hash h) {
        Graph graph = b.graph.targets.get(target);
        Map<String, Path> libs = new TreeMap<>();
        for (String id : graph.closure(roots, Graph.Walk.RUNTIME)) {
            Graph.Pkg p = graph.get(id);
            Path klib = null;
            if (p.kind == Graph.Kind.LOCAL) {
                Library other = library(b.project.module(id.substring("workspace:".length())), target);
                klib = other.klib();
                add(other.bindings(), id, libs, h);
            } else if (p.hasJar) klib = p.artifact;
            if (klib == null) continue;
            libs.put(id, klib);
            h.add(id).add(p.kind == Graph.Kind.LOCAL ? Hash.sha256(klib) : p.sha256);
        }
        return libs;
    }

    private static void add(Map<String, Path> bindings, String owner, Map<String, Path> libs, Hash h) {
        bindings.forEach((name, klib) -> {
            libs.put(owner + ":cinterop-" + name, klib);
            h.add(owner + ":cinterop-" + name).add(Hash.sha256(klib));
        });
    }

    private Library compileKlib(Project.Module m, String target) {
        Hash h = new Hash().add("kotlin-klib-v2").add(target);
        Map<String, Path> libs = libraries(ResolveInputs.targetEdges(m, target), target, h);
        Map<String, Path> bindings = interop.klibs(m, target);
        add(bindings, "", libs, h);
        List<Path> roots = new ArrayList<>(m.manifest.sourceDirs(m.dir, target));
        List<Path> resources = m.manifest.resourceDirs(m.dir, target);
        refuseJava(m, target, "Main", roots, resources);
        Path generated = b.generateSources(m);
        if (generated != null) roots.add(generated);
        roots.addAll(Scripts.generate(b, m, "sources"));
        List<Path> sources = KotlinCompiler.sources(roots, resources);
        Path dir = cache(m, target), klib = dir.resolve("klib").resolve(m.manifest.artifactName + ".klib");
        if (sources.isEmpty()) {
            if (bindings.isEmpty()) Fs.deleteTree(dir);
            return new Library(null, bindings, libs.values());
        }
        if (!KotlinTarget.isNative(target)
                && libs.keySet().stream().noneMatch(id -> id.startsWith("org.jetbrains.kotlin:kotlin-stdlib"))) {
            throw new JpmException(m.name()
                    + ": the Kotlin standard library is not among the dependencies for " + target
                    + ". Add \"org.jetbrains.kotlin:kotlin-stdlib\": \"" + m.manifest.kotlin.version()
                    + "\" to \"runtime\"");
        }
        Manifest.Kotlin kotlin = Fragments.ofMain(m.manifest, m.dir, target, roots);
        String module = m.manifest.group == null ? m.name() : m.manifest.group + ":" + m.name();
        if (klib(m, target, "compilation", module, kotlin, klib, libs.values(), null, sources, h))
            Log.step(
                    "Compiled",
                    m.name() + " " + m.version() + " for " + target + Log.dim(" (Kotlin " + kotlin.version() + ")")
            );
        return new Library(klib, bindings, libs.values());
    }

    private boolean klib(
            Project.Module m,
            String target,
            String step,
            String module,
            Manifest.Kotlin kotlin,
            Path klib,
            Collection<Path> libs,
            Path friend,
            List<Path> sources,
            Hash h
    ) {
        Path stamp = klib.getParent().resolveSibling(klib.getParent().getFileName() + ".key");
        Jdk jdk = b.jdk(m.manifest);
        h.add(kotlin.toString()).add(jdk.id()).add(module).add(klib.toString());
        for (Path p : sources) h.add(p.toString()).add(Hash.sha256(p));
        String key = h.hex();
        if (Files.isRegularFile(klib) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(key)) return false;

        Fs.deleteTree(stamp);
        Fs.deleteTree(klib.getParent());
        Fs.mkdirs(klib.getParent());
        List<String> args = new ArrayList<>(backend(target).library(kotlin.version(), module, klib, libs, friend));
        args.add("-Xklib-relative-path-base=" + m.dir);
        for (String coordinates : kotlin.pluginCoordinates())
            args.add("-Xplugin=" + KotlinCompiler.plugin(b, coordinates));
        run(m, target, step, kotlin, jdk, klib.getParent(), args, sources);
        if (!Files.isRegularFile(klib)) throw new JpmException(m.name() + ": the Kotlin compiler wrote no " + klib);
        Fs.write(stamp, key);
        return true;
    }

    private static void refuseJava(
            Project.Module m,
            String target,
            String kind,
            List<Path> roots,
            List<Path> resources
    ) {
        for (Path root : roots) {
            for (Path java : Fs.files(root, ".java")) {
                if (resources.stream().anyMatch(java::startsWith)) continue;
                throw new JpmException(m.name() + " is built for " + target + " from " + m.dir.relativize(root)
                        + ", but " + m.dir.relativize(java) + " is Java, which only the JVM runs")
                        .withHint(
                                m.manifest.jvm()
                                        ? "move it to "
                                                + m.dir.relativize(
                                                        m.manifest.layout.ownSources(m.dir, KotlinTarget.JVM, kind)
                                                                .getLast()
                                                )
                                        : "write it in Kotlin"
                        );
            }
        }
    }

    public void link(Project.Module m, String target, Map<String, String> filterValues, boolean frozen) {
        if (skipped(m, target)) return;
        Library library = library(m, target);
        Path out = output(m, target), dir = cache(m, target), linked = dir.resolve("linked");
        if (library.klib() == null && library.bindings().isEmpty()) {
            Fs.deleteTree(out);
            Log.warn(m.name() + " has no Kotlin sources for " + target + ", so nothing is built for it");
            return;
        }
        String main = m.manifest.targets.get(target).main();
        boolean isLibrary = KotlinTarget.isNative(target) && (main == null || library.klib() == null);
        List<Path> built = new ArrayList<>();
        if (isLibrary) {
            if (library.klib() != null) built.add(library.klib().getParent());
            if (!library.bindings().isEmpty()) built.add(CInterop.folder(m, target));
        } else {
            built.add(linked);
            program(m, target, "linking", library.klib(), library.dependencies(), linked, main, false);
        }
        boolean changed = Resources.sync(built, out, dir.resolve("dist.list"));
        changed |= Resources.sync(
                m.manifest.resourceDirs(m.dir, target),
                out,
                dir.resolve("resources.list"),
                m.manifest.filter,
                filterValues
        );
        Path program = isLibrary
                ? library.klib() == null ? out : out.resolve(library.klib().getFileName())
                : out.resolve(linked.relativize(program(m, target, linked)));
        if (changed) Log.step(isLibrary ? "Packaged" : "Linked", Fs.slash(m.dir.relativize(program)));
        if (target.equals(KotlinTarget.JS) || target.equals(KotlinTarget.WASM_JS)) npm(m, target, library, out, frozen);
    }

    private static void npm(Project.Module m, String target, Library library, Path out, boolean frozen) {
        Path dir = cache(m, target).resolve("npm"), into = out.resolve("node_modules");
        Path stamp = cache(m, target).resolve("npm-dist.key"), key = dir.resolve("npm.key");
        Path installed = NpmPackages.install(
                m,
                target,
                NpmPackages.needed(library.dependencies(), scripts(cache(m, target).resolve("linked"))),
                dir,
                false,
                frozen
        );
        if (installed == null) {
            if (Files.isRegularFile(stamp)) {
                Fs.deleteTree(into);
                Fs.deleteTree(out.resolve("package.json"));
                Fs.deleteTree(stamp);
            }
            return;
        }
        if (Files.isDirectory(into) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(Fs.read(key))) return;
        Fs.deleteTree(into);
        Fs.copyTree(installed, into);
        Fs.write(out.resolve("package.json"), Fs.read(dir.resolve("package.json")));
        Fs.write(stamp, Fs.read(key));
    }

    private void program(
            Project.Module m,
            String target,
            String step,
            Path klib,
            Collection<Path> libs,
            Path linked,
            String main,
            boolean tests
    ) {
        Path stamp = linked.resolveSibling(linked.getFileName() + ".key");
        Manifest.Kotlin base = m.manifest.kotlin;
        List<String> own = new ArrayList<>(base.args());
        own.addAll(m.manifest.targets.get(target).args());
        Manifest.Kotlin kotlin = new Manifest.Kotlin(base.version(), base.plugins(), own);
        Jdk jdk = b.jdk(m.manifest);
        Hash h = new Hash()
                .add("kotlin-link-v2")
                .add(target)
                .add(kotlin.toString())
                .add(String.valueOf(main))
                .add(jdk.id())
                .add(m.manifest.artifactName)
                .add(Hash.sha256(klib));
        for (Path p : libs) h.add(p.toString()).add(Hash.sha256(p));
        String key = h.hex();
        if (Files.isDirectory(linked) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(key)) return;
        Fs.deleteTree(stamp);
        Fs.deleteTree(linked);
        Fs.mkdirs(linked);
        List<String> args =
                new ArrayList<>(backend(target).program(linked, m.manifest.artifactName, klib, libs, main, tests));
        if (target.equals(KotlinTarget.JS) && !own.contains("-module-kind")) args.addAll(List.of("-module-kind", "es"));
        run(m, target, step, kotlin, jdk, linked, args, List.of());
        Path kexe = linked.resolve(m.manifest.artifactName + ".kexe");
        if (Files.isRegularFile(kexe)) {
            try {
                Files.move(kexe, linked.resolve(m.manifest.artifactName));
            } catch (IOException e) {
                throw JpmException.io("Could not rename " + kexe, e);
            }
        }
        program(m, target, linked);
        Fs.write(stamp, key);
    }

    static Path program(Project.Module m, String target, Path dir) {
        String name = m.manifest.artifactName;
        List<String> names =
                KotlinTarget.isNative(target) ? List.of(name, name + ".exe") : List.of(name + ".mjs", name + ".js");
        for (String n : names)
            if (Files.isRegularFile(dir.resolve(n))) return dir.resolve(n);
        throw new JpmException(m.name() + ": the Kotlin compiler wrote no program for " + target + " to " + dir);
    }

    private static List<Path> scripts(Path dir) {
        return Fs.files(dir, null)
                .stream()
                .filter(p -> p.toString().endsWith(".mjs") || p.toString().endsWith(".js"))
                .toList();
    }

    public Path tests(Project.Module m, String target) {
        if (!ResolveInputs.hasTests(m, target)) return null;
        Library main = library(m, target);
        Hash h = new Hash().add("kotlin-test-klib-v1").add(target);
        Map<String, Path> libs = libraries(ResolveInputs.targetEdges(m, target), target, h);
        libs.putAll(libraries(ResolveInputs.targetTestEdges(m, target), target, h));
        List<Path> roots = new ArrayList<>(m.manifest.testSourceDirs(m.dir, target));
        List<Path> resources = m.manifest.testResourceDirs(m.dir, target);
        refuseJava(m, target, "Test", roots, resources);
        List<Path> sources = KotlinCompiler.sources(roots, resources), all = new ArrayList<>(libs.values());
        main.bindings().forEach((name, binding) -> {
            all.add(binding);
            h.add(name).add(Hash.sha256(binding));
        });
        if (main.klib() != null) {
            all.addFirst(main.klib());
            h.add(Hash.sha256(main.klib()));
        }
        Path dir = cache(m, target), klib = dir.resolve("test-klib").resolve(m.manifest.artifactName + "_test.klib");
        String module = (m.manifest.group == null ? m.name() : m.manifest.group + ":" + m.name()) + "_test";
        Manifest.Kotlin kotlin = Fragments.ofTests(m.manifest, m.dir, target, roots);
        klib(m, target, "compilation of the tests", module, kotlin, klib, all, main.klib(), sources, h);
        Path linked = dir.resolve("tests").resolve("linked");
        program(m, target, "linking of the tests", klib, all, linked, null, true);
        if (target.equals(KotlinTarget.JS) || target.equals(KotlinTarget.WASM_JS)) {
            Path npm = dir.resolve("tests").resolve("npm"), into = dir.resolve("tests").resolve("node_modules");
            Path installed = NpmPackages.install(m, target, NpmPackages.needed(all, scripts(linked)), npm, true, false);
            Fs.deleteTree(into);
            if (installed != null) Fs.copyTree(installed, into);
        }
        return program(m, target, linked);
    }

    private void run(
            Project.Module m,
            String target,
            String step,
            Manifest.Kotlin kotlin,
            Jdk jdk,
            Path out,
            List<String> args,
            List<Path> sources
    ) {
        KotlinBackend backend = backend(target);
        run(m, target, step, kotlin, jdk, backend.command(kotlin.version()), backend.environment(), out, args, sources);
    }

    void run(
            Project.Module m,
            String what,
            String step,
            Manifest.Kotlin kotlin,
            Jdk jdk,
            List<String> compiler,
            Map<String, String> environment,
            Path out,
            List<String> args,
            List<Path> sources
    ) {
        List<String> command = new ArrayList<>(List.of(jdk.java())), lines = new ArrayList<>();
        for (String a : kotlin.args()) {
            if (a.startsWith("-J")) command.add(a.substring(2));
            else lines.add(a);
        }
        if (jdk.major() >= 24)
            command.addAll(List.of("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow"));
        lines.addAll(args);
        for (Path p : sources) lines.add(p.toString());
        Path argFile = out.resolveSibling(out.getFileName() + ".args");
        Fs.write(argFile, String.join("\n", lines.stream().map(KotlinCompiler::quote).toList()) + "\n");
        command.add("-Djava.awt.headless=true");
        command.addAll(compiler);
        command.add("@" + argFile);
        Log.debug(m.name() + ": " + what + " " + step + " with kotlinc " + kotlin.version());
        Exec.Result res;
        try (Log.Progress ignored = Log.working("Compiling", m.name() + " for " + what)) {
            res = Exec.capture(null, command, environment);
        }
        Log.tool(messages(res));
        if (res.ok()) return;
        Fs.deleteTree(out);
        throw new JpmException(m.name() + ": Kotlin " + step + " for " + what + " failed");
    }

    static String messages(Exec.Result res) {
        return String.join(
                "\n",
                (res.out() + res.err())
                        .lines()
                        .filter(l -> !l.startsWith("info: ")
                                && !l.contains("ownloading dependency")
                                && !l.contains("ownloading native dependencies")
                                && !l.startsWith("Extracting dependency"))
                        .toList()
        )
                .strip();
    }
}
