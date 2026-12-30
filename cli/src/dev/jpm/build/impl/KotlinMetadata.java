package dev.jpm.build.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Manifest.KotlinTarget;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Compiler;
import dev.jpm.build.Jars;
import dev.jpm.build.KotlinLibrary;
import dev.jpm.build.KotlinLibrary.Fragment;
import dev.jpm.build.Scripts;
import dev.jpm.maven.KotlinShared;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class KotlinMetadata {
    private static final String COMMON = "common", STDLIB = "org.jetbrains.kotlin:kotlin-stdlib";
    private static final String MAIN = "org.jetbrains.kotlin.cli.metadata.KotlinMetadataCompiler";
    private static final String OLD_MAIN = "org.jetbrains.kotlin.cli.metadata.K2MetadataCompiler";
    private static final Version TARGET_PLATFORMS = Version.of("2.3.20");

    private final Builder b;
    private final KotlinTargets targets;
    private final Map<String, List<Fragment>> known = new HashMap<>();
    private final Map<Path, String> keys = new HashMap<>();

    KotlinMetadata(Builder b, KotlinTargets targets) {
        this.b = b;
        this.targets = targets;
    }

    static String sourceSet(String name) {
        return name + "Main";
    }

    static List<KotlinLibrary.Sources> sources(Project.Module m, String target) {
        List<KotlinLibrary.Sources> out = new ArrayList<>();
        out.add(new KotlinLibrary.Sources(sourceSet(COMMON), common(m, target)));
        for (String own : own(target))
            out.add(new KotlinLibrary.Sources(sourceSet(own), m.manifest.layout.ownSources(m.dir, own, "Main")));
        return out;
    }

    private static List<String> own(String target) {
        String family = KotlinTarget.family(target);
        return family == null ? List.of(target) : List.of(family, target);
    }

    private static List<Path> common(Project.Module m, String target) {
        List<Path> out = new ArrayList<>(m.manifest.sourceDirs(m.dir, target));
        for (String own : own(target)) out.removeAll(m.manifest.layout.ownSources(m.dir, own, "Main"));
        return out;
    }

    List<Fragment> fragments(Project.Module m) {
        List<Fragment> made = known.get(m.name());
        if (made != null) return made;
        List<String> all = List.copyOf(m.manifest.targets.keySet());
        List<Path> roots = common(m, all.getFirst());
        List<Path> compiled = new ArrayList<>(roots);
        Path generated = b.generateSources(m);
        if (generated != null) compiled.add(generated);
        compiled.addAll(Scripts.generate(b, m, "sources"));
        List<Fragment> out = new ArrayList<>();
        out.add(fragment(m, COMMON, List.of(), all, roots, compiled));
        for (String family : List.of("native", "wasm")) {
            List<String> its = all.stream()
                    .filter(t -> family.equals(KotlinTarget.family(t)))
                    .toList();
            List<Path> folders = m.manifest.layout.ownSources(m.dir, family, "Main");
            if (its.size() < 2 || KotlinCompiler.sources(folders, resources(m, its.getFirst())).isEmpty()) continue;
            out.add(fragment(m, family, List.copyOf(out.subList(0, 1)), its, folders, folders));
        }
        known.put(m.name(), out);
        return out;
    }

    private static List<Path> resources(Project.Module m, String target) {
        return m.manifest.resourceDirs(m.dir, target);
    }

    private Fragment fragment(
            Project.Module m,
            String name,
            List<Fragment> refines,
            List<String> its,
            List<Path> folders,
            List<Path> roots
    ) {
        List<Manifest.Dependency> dependencies = shared(m, its);
        for (Fragment f : refines)
            dependencies.removeIf(d -> f.dependencies().stream().anyMatch(o -> o.key().equals(d.key())));
        List<Path> sources = KotlinCompiler.sources(roots, resources(m, its.getFirst()));
        Path klib = sources.isEmpty() ? null : compile(m, name, refines, its, sources);
        return new Fragment(
                sourceSet(name),
                refines.stream().map(Fragment::name).toList(),
                its,
                klib,
                folders,
                dependencies
        );
    }

    private static List<Manifest.Dependency> shared(Project.Module m, List<String> its) {
        List<Manifest.Dependency> out = null;
        for (String target : its) {
            List<Manifest.Dependency> has = KotlinTargets.consumed(m, target);
            if (out == null) out = new ArrayList<>(has);
            else out.removeIf(d -> has.stream().noneMatch(o -> o.key().equals(d.key())));
        }
        return out;
    }

    private Path compile(Project.Module m, String name, List<Fragment> refines, List<String> its, List<Path> sources) {
        Manifest.Kotlin declared = m.manifest.kotlin;
        String version = declared.version(), set = sourceSet(name);
        boolean konan = its.stream().allMatch(KotlinTarget::isNative);
        Path out = KotlinTargets.cache(m, "metadata").resolve(set), stamp = out.resolveSibling(set + ".key");
        Hash h = new Hash()
                .add("kotlin-metadata-v1")
                .add(set)
                .add(String.join(",", its))
                .add(declared.toString());
        h.add(b.jdk(m.manifest).id());
        List<Path> libs = new ArrayList<>(), parents = new ArrayList<>();
        for (Fragment f : refines) {
            if (f.klib() == null) continue;
            parents.add(f.klib());
            h.add(keys.get(f.klib()));
        }
        libs.addAll(parents);
        for (Path lib : libraries(m, its, konan)) {
            libs.add(lib);
            h.add(lib.toString()).add(keys.getOrDefault(lib, ""));
        }
        if (konan) {
            for (Path binding : targets.library(m, its.getFirst()).bindings().values()) {
                libs.add(binding);
                h.add(binding.toString()).add(Hash.sha256(binding));
            }
        }
        for (Path p : sources) h.add(p.toString()).add(Hash.sha256(p));
        String key = h.hex();
        keys.put(out, key);
        if (Files.isDirectory(out) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(key)) return out;

        Fs.deleteTree(stamp);
        Fs.deleteTree(out);
        Fs.mkdirs(out.getParent());
        String module = (m.manifest.group == null ? m.name() : m.manifest.group + ":" + m.name()) + "_" + set;
        List<String> args = new ArrayList<>(List.of(Fragments.MULTIPLATFORM));
        if (!parents.isEmpty()) args.add("-Xrefines-paths=" + String.join(",", strings(parents)));
        for (String plugin : declared.pluginCoordinates()) args.add("-Xplugin=" + KotlinCompiler.plugin(b, plugin));
        List<String> command;
        Map<String, String> environment = Map.of();
        if (konan) {
            KotlinBackend.Native compiler = new KotlinBackend.Native(b, its.getFirst());
            command = compiler.command(version);
            environment = compiler.environment();
            args.addAll(List.of("-produce", "library", "-Xmetadata-klib", "-nopack"));
            args.addAll(List.of("-module-name", module, "-o", out.toString()));
            for (Path lib : libs) args.addAll(List.of("-library", lib.toString()));
        } else {
            List<Path> jars = targets.compiler(version);
            command = List.of("-cp", Compiler.join(jars), KotlinBackend.has(jars, MAIN) ? MAIN : OLD_MAIN);
            if (Version.of(version).compareTo(TARGET_PLATFORMS) >= 0)
                args.add("-Xtarget-platform=" + String.join(",", platforms(its)));
            args.addAll(List.of("-module-name", module, "-d", out.toString()));
            if (!libs.isEmpty()) args.addAll(List.of("-classpath", Compiler.join(libs)));
        }
        targets.run(
                m,
                "the code shared by " + String.join(", ", its),
                "compilation",
                declared,
                b.jdk(m.manifest),
                command,
                environment,
                out,
                args,
                sources
        );
        Fs.write(stamp, key);
        Log.step("Compiled", m.name() + " " + m.version() + Log.dim(" (" + set + ", for other projects' shared code)"));
        return out;
    }

    private static List<String> strings(List<Path> paths) {
        return paths.stream().map(Path::toString).toList();
    }

    private static Set<String> platforms(List<String> its) {
        Set<String> out = new LinkedHashSet<>();
        for (String target : its) {
            out.add(switch (target) {
                case KotlinTarget.JVM -> "JVM";
                case KotlinTarget.JS -> "JS";
                case KotlinTarget.WASM_JS -> "WasmJs";
                case KotlinTarget.WASM_WASI -> "WasmWasi";
                default -> "Native";
            });
        }
        return out;
    }

    private List<Path> libraries(Project.Module m, List<String> its, boolean konan) {
        Map<String, Graph.Pkg> common = null;
        for (String target : its) {
            boolean jvm = target.equals(KotlinTarget.JVM);
            Graph graph = jvm ? b.graph.forModule(m.name()) : b.graph.targets.get(target);
            List<Graph.Edge> roots =
                    jvm ? ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME) : ResolveInputs.targetEdges(m, target);
            Map<String, Graph.Pkg> has = new LinkedHashMap<>();
            for (String id : graph.closure(roots, Graph.Walk.RUNTIME)) has.put(id, graph.get(id));
            if (common == null) common = has;
            else common.keySet().retainAll(has.keySet());
        }
        List<Path> out = new ArrayList<>();
        for (Graph.Pkg p : common.values()) {
            if (p.kind == Graph.Kind.LOCAL) {
                for (Fragment f : fragments(b.project.module(p.id.substring("workspace:".length()))))
                    if (f.klib() != null && f.targets().containsAll(its)) out.add(f.klib());
            } else if (p.kind == Graph.Kind.MAVEN && !(konan && p.id.equals(STDLIB))) {
                KotlinShared lib = KotlinShared.read(b.repo, p.id, p.version, its);
                if (lib != null) out.addAll(unpacked(m, p, lib, its));
            }
        }
        return out;
    }

    private static List<Path> unpacked(Project.Module m, Graph.Pkg p, KotlinShared lib, List<String> its) {
        DepKey key = DepKey.parse(p.id);
        Path dir = KotlinTargets.cache(m, "metadata").resolve("libraries").resolve(
                key.group() + "_" + key.artifact() + "-" + p.version + "-" + Hash.sha256(lib.jar()).substring(0, 12)
        );
        if (!Files.isDirectory(dir)) {
            Path tmp = dir.resolveSibling(dir.getFileName() + ".tmp");
            Fs.deleteTree(tmp);
            Jars.extract(lib.jar(), tmp);
            try {
                Files.move(tmp, dir);
            } catch (IOException e) {
                throw JpmException.io("Could not write " + dir, e);
            }
        }
        return lib.visible(its).stream().map(dir::resolve).filter(Files::isDirectory).toList();
    }
}
