package dev.jpm.build.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Manifest.KotlinTarget;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Compiler;
import dev.jpm.build.Scripts;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.resolve.Resolver;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class KotlinJs {
    public static final String MAIN = "org.jetbrains.kotlin.cli.js.K2JSCompiler";
    private static final Version PACKED_KLIBS = Version.of("2.4.20");

    private final Builder b;
    private final Map<String, Library> libraries = new HashMap<>();
    private final Map<String, List<Path>> tools = new HashMap<>();

    private record Library(Path klib, Collection<Path> dependencies) {}

    public KotlinJs(Builder b) {
        this.b = b;
    }

    public static Path output(Project.Module m) {
        return m.dir.resolve("dist").resolve(m.manifest.artifactName + "-" + KotlinTarget.JS);
    }

    public static Path cache(Project.Module m) {
        return m.cacheDir().resolve(KotlinTarget.JS);
    }

    public void compile(Project.Module m) {
        library(m);
    }

    private Library library(Project.Module m) {
        Library known = libraries.get(m.name());
        if (known != null) return known;
        Library made = compileKlib(m);
        libraries.put(m.name(), made);
        return made;
    }

    private Library compileKlib(Project.Module m) {
        Graph graph = b.graph.targets.get(KotlinTarget.JS);
        List<String> ids = graph.closure(ResolveInputs.targetEdges(m, KotlinTarget.JS), Graph.Walk.RUNTIME);
        Map<String, Path> libs = new TreeMap<>();
        Hash h = new Hash().add("kotlin-js-v1");
        for (String id : ids) {
            Graph.Pkg p = graph.get(id);
            Path klib = null;
            if (p.kind == Graph.Kind.LOCAL)
                klib = library(b.project.module(id.substring("workspace:".length()))).klib();
            else if (p.hasJar) klib = p.artifact;
            if (klib == null) continue;
            libs.put(id, klib);
            h.add(id).add(p.kind == Graph.Kind.LOCAL ? Hash.sha256(klib) : p.sha256);
        }

        List<Path> roots = new ArrayList<>(m.manifest.sourceDirs(m.dir, KotlinTarget.JS));
        List<Path> resources = m.manifest.resourceDirs(m.dir, KotlinTarget.JS);
        for (Path root : roots) {
            for (Path java : Fs.files(root, ".java")) {
                if (resources.stream().anyMatch(java::startsWith)) continue;
                throw new JpmException(m.name() + " is built for " + KotlinTarget.JS + " from " + m.dir.relativize(root)
                        + ", but " + m.dir.relativize(java) + " is Java, which only the JVM runs")
                        .withHint(
                                m.manifest.jvm()
                                        ? "move it to "
                                                + m.dir.relativize(
                                                        m.manifest.layout.ownSources(m.dir, KotlinTarget.JVM, "Main")
                                                                .getLast())
                                        : "write it in Kotlin");
            }
        }
        Path generated = b.generateSources(m);
        if (generated != null) roots.add(generated);
        roots.addAll(Scripts.generate(b, m, "sources"));
        List<Path> sources = KotlinCompiler.sources(roots, resources);
        Path dir = cache(m),
                klib = dir.resolve("klib").resolve(m.manifest.artifactName + ".klib"),
                stamp = dir.resolve("klib.key");
        if (sources.isEmpty()) {
            Fs.deleteTree(dir);
            return new Library(null, libs.values());
        }
        if (!ids.contains("org.jetbrains.kotlin:kotlin-stdlib")
                && !ids.contains("org.jetbrains.kotlin:kotlin-stdlib-js")) {
            throw new JpmException(m.name()
                    + ": the Kotlin standard library is not among the dependencies for " + KotlinTarget.JS
                    + ". Add \"org.jetbrains.kotlin:kotlin-stdlib\": \"" + m.manifest.kotlin.version()
                    + "\" to \"runtime\"");
        }

        Manifest.Kotlin kotlin = Fragments.ofMain(m.manifest, m.dir, KotlinTarget.JS, roots);
        Jdk jdk = b.jdk(m.manifest);
        String module = m.manifest.group == null ? m.name() : m.manifest.group + ":" + m.name();
        h.add(kotlin.toString()).add(jdk.id()).add(module).add(klib.toString());
        for (Path p : sources) h.add(p.toString()).add(Hash.sha256(p));
        String key = h.hex();
        if (Files.isRegularFile(klib) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(key))
            return new Library(klib, libs.values());

        Fs.deleteTree(stamp);
        Fs.deleteTree(klib.getParent());
        List<String> args = new ArrayList<>();
        if (Version.of(kotlin.version()).compareTo(PACKED_KLIBS) < 0) args.add("-Xir-produce-klib-file");
        args.add("-Xir-module-name=" + module);
        args.add("-Xklib-relative-path-base=" + m.dir);
        List<Path> plugins = new ArrayList<>();
        for (String coordinates : kotlin.pluginCoordinates()) plugins.add(KotlinCompiler.plugin(b, coordinates));
        for (Path p : plugins) args.add("-Xplugin=" + p);
        run(m, "compilation", kotlin, jdk, libs.values(), klib.getParent(), args, sources);
        if (!Files.isRegularFile(klib)) throw new JpmException(m.name() + ": the Kotlin compiler wrote no " + klib);
        Fs.write(stamp, key);
        Log.step(
                "Compiled",
                m.name() + " " + m.version() + " for " + KotlinTarget.JS
                        + Log.dim(" (Kotlin " + kotlin.version() + ")"));
        return new Library(klib, libs.values());
    }

    public void link(Project.Module m, Map<String, String> filterValues) {
        Library library = library(m);
        Path out = output(m), dir = cache(m), linked = dir.resolve("linked"), stamp = dir.resolve("linked.key");
        if (library.klib() == null) {
            Fs.deleteTree(out);
            Log.warn(m.name() + " has no Kotlin sources for " + KotlinTarget.JS + ", so nothing is built for it");
            return;
        }
        Manifest.Kotlin base = m.manifest.kotlin;
        List<String> own = new ArrayList<>(base.args());
        own.addAll(m.manifest.targets.get(KotlinTarget.JS).args());
        Manifest.Kotlin kotlin = new Manifest.Kotlin(base.version(), base.plugins(), own);
        Jdk jdk = b.jdk(m.manifest);
        Hash h = new Hash()
                .add("kotlin-js-link-v1")
                .add(kotlin.toString())
                .add(jdk.id())
                .add(m.manifest.artifactName)
                .add(Hash.sha256(library.klib()));
        for (Path p : library.dependencies()) h.add(p.toString()).add(Hash.sha256(p));
        String key = h.hex();
        boolean fresh = Files.isDirectory(linked) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(key);
        if (!fresh) {
            Fs.deleteTree(stamp);
            Fs.deleteTree(linked);
            List<String> args = new ArrayList<>(
                    List.of("-Xir-produce-js", "-Xinclude=" + library.klib(), "-Xir-dce", "-source-map"));
            if (!own.contains("-module-kind")) args.addAll(List.of("-module-kind", "es"));
            run(m, "linking", kotlin, jdk, library.dependencies(), linked, args, List.of());
            if (programs(linked).isEmpty())
                throw new JpmException(m.name() + ": the Kotlin compiler wrote no JavaScript to " + linked);
            Fs.write(stamp, key);
        }
        boolean changed = Resources.sync(List.of(linked), out, dir.resolve("dist.list"));
        changed |= Resources.sync(
                m.manifest.resourceDirs(m.dir, KotlinTarget.JS),
                out,
                dir.resolve("resources.list"),
                m.manifest.filter,
                filterValues);
        Path program = out.resolve(programs(linked).getFirst().getFileName());
        if (changed) Log.step("Linked", Fs.slash(m.dir.relativize(program)));
        npm(m, library.dependencies(), program);
    }

    private static List<Path> programs(Path dir) {
        return Fs.files(dir, null)
                .stream()
                .filter(p -> p.toString().endsWith(".mjs") || p.toString().endsWith(".js"))
                .toList();
    }

    private void run(
            Project.Module m,
            String step,
            Manifest.Kotlin kotlin,
            Jdk jdk,
            Collection<Path> libs,
            Path out,
            List<String> args,
            List<Path> sources) {
        List<String> command = new ArrayList<>(List.of(jdk.java())), lines = new ArrayList<>();
        for (String a : kotlin.args()) {
            if (a.startsWith("-J")) command.add(a.substring(2));
            else lines.add(a);
        }
        if (jdk.major() >= 24)
            command.addAll(List.of("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow"));
        lines.addAll(args);
        lines.addAll(List.of(
                "-libraries",
                Compiler.join(List.copyOf(libs)),
                "-ir-output-dir",
                out.toString(),
                "-ir-output-name",
                m.manifest.artifactName));
        for (Path p : sources) lines.add(p.toString());
        Path argFile = out.resolveSibling(out.getFileName() + ".args");
        Fs.write(argFile, String.join("\n", lines.stream().map(KotlinCompiler::quote).toList()) + "\n");
        List<Path> compiler = tools.computeIfAbsent(kotlin.version(), v -> b.resolveTool(
                List.of(new Resolver.Root(
                        "kotlinc " + v, DepKey.maven("org.jetbrains.kotlin", "kotlin-compiler-embeddable"), v)),
                null,
                Graph.Walk.RUNTIME));
        command.addAll(List.of("-Djava.awt.headless=true", "-cp", Compiler.join(compiler), MAIN, "@" + argFile));
        Log.debug(m.name() + ": Kotlin/JS " + step + " with kotlinc " + kotlin.version());
        Exec.Result res = Exec.capture(null, command);
        Log.tool(
                String.join("\n", (res.out() + res.err()).lines().filter(l -> !l.startsWith("info: ")).toList())
                        .strip());
        if (res.ok()) return;
        Fs.deleteTree(out);
        throw new JpmException(m.name() + ": Kotlin " + step + " for " + KotlinTarget.JS + " failed");
    }

    private static void npm(Project.Module m, Collection<Path> libs, Path program) {
        String text = null;
        Map<String, String> needed = new TreeMap<>();
        for (Path lib : libs) {
            for (Map.Entry<String, String> e : npmDependencies(lib).entrySet()) {
                if (text == null) text = Fs.read(program);
                if (text.contains("'" + e.getKey() + "'") || text.contains("\"" + e.getKey() + "\""))
                    needed.put(e.getKey(), e.getValue());
            }
        }
        if (needed.isEmpty()) return;
        List<String> packages = needed.entrySet().stream()
                .map(e -> e.getKey() + "@" + e.getValue())
                .toList();
        Log.warn(m.name() + " uses npm packages for " + KotlinTarget.JS
                + ", which jpm does not install: " + String.join(", ", packages)
                + ". Install them where it runs, such as with `npm install " + String.join(" ", packages) + "`");
    }

    private static Map<String, String> npmDependencies(Path klib) {
        Map<String, String> out = new TreeMap<>();
        try (ZipFile zip = new ZipFile(klib.toFile())) {
            ZipEntry entry = zip.getEntry("package.json");
            if (entry == null) return out;
            Object json = Jsonc.parse(new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
            if (json instanceof Map<?, ?> root && root.get("dependencies") instanceof Map<?, ?> deps) {
                deps.forEach((name, version) -> out.put(String.valueOf(name), String.valueOf(version)));
            }
        } catch (Jsonc.ParseException e) {
            Log.debug(klib + ": cannot read its package.json: " + e.getMessage());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }
}
