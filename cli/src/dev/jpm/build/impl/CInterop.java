package dev.jpm.build.impl;

import dev.jpm.Manifest.KotlinTarget;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Compiler;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class CInterop {
    private static final Pattern INCLUDE = Pattern.compile("(?:^|[\\s=\"'])-[IL]\\s*([^\\s\"']+)");
    private static final Pattern LIBRARY_PATHS = Pattern.compile("(?m)^\\s*libraryPaths(?:\\.\\w+)?\\s*=(.*)$");
    private static final Pattern THROWN = Pattern.compile("^(?:Exception in thread \"[^\"]*\" |Caused by: )[\\w.$]+: ");
    private static final String EXTENSION = ".def";

    private final Builder b;

    CInterop(Builder b) {
        this.b = b;
    }

    static Map<String, Path> definitions(Project.Module m, String target) {
        Map<String, Path> out = new TreeMap<>();
        if (!KotlinTarget.isNative(target)) return out;
        List<Path> roots = new ArrayList<>(m.manifest.sourceDirs(m.dir, target));
        if (m.manifest.layout.name().equals("maven"))
            roots.add(m.dir.resolve("src").resolve("nativeInterop").resolve("cinterop"));
        List<Path> resources = m.manifest.resourceDirs(m.dir, target);
        for (Path root : roots) {
            for (Path def : Fs.files(root, EXTENSION)) {
                if (resources.stream().anyMatch(def::startsWith)) continue;
                String file = def.getFileName().toString();
                Path other = out.putIfAbsent(file.substring(0, file.length() - EXTENSION.length()), def);
                if (other != null && !other.equals(def))
                    throw new JpmException(m.name() + " has two bindings to C named " + file + " for " + target
                            + ": " + m.dir.relativize(other) + " and " + m.dir.relativize(def))
                            .withHint("rename one of them");
            }
        }
        return out;
    }

    static Path folder(Project.Module m, String target) {
        return KotlinTargets.cache(m, target).resolve("cinterop");
    }

    Map<String, Path> klibs(Project.Module m, String target) {
        Map<String, Path> definitions = definitions(m, target), out = new TreeMap<>();
        Path dir = folder(m, target);
        Set<Path> wanted = new LinkedHashSet<>();
        definitions.forEach((name, def) -> {
            Path klib = dir.resolve(m.manifest.artifactName + "-cinterop-" + name + ".klib");
            bind(m, target, name, def, klib);
            wanted.add(klib);
            out.put(name, klib);
        });
        for (Path old : Fs.files(dir, ".klib")) {
            if (wanted.contains(old)) continue;
            Fs.deleteTree(old);
            Fs.deleteTree(stamp(m, target, old));
        }
        return out;
    }

    private static Path stamp(Project.Module m, String target, Path klib) {
        return KotlinTargets.cache(m, target).resolve("cinterop-keys").resolve(klib.getFileName() + ".key");
    }

    private void bind(Project.Module m, String target, String name, Path def, Path klib) {
        String version = m.manifest.kotlin.version();
        Jdk jdk = b.jdk(m.manifest);
        Hash h = new Hash().add("cinterop-v1").add(target).add(version).add(jdk.id()).add(klib.toString());
        for (Path p : inputs(m, def)) h.add(p.toString()).add(Hash.sha256(p));
        String key = h.hex();
        Path stamp = stamp(m, target, klib);
        if (Files.isRegularFile(klib) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(key)) return;
        Fs.deleteTree(stamp);
        Fs.deleteTree(klib);
        Fs.mkdirs(klib.getParent());
        Path home = KotlinNative.install(b.repo, version);
        List<String> command = new ArrayList<>(List.of(jdk.java()));
        if (jdk.major() >= 24)
            command.addAll(List.of("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow"));
        command.addAll(KotlinNative.properties());
        command.addAll(List.of(
                "-Djava.awt.headless=true",
                "-Dkonan.home=" + home,
                "-Dfile.encoding=UTF-8",
                "-Djava.library.path=" + home.resolve("konan").resolve("nativelib"),
                "-cp",
                Compiler.join(KotlinNative.classpath(home)),
                "org.jetbrains.kotlin.cli.utilities.MainKt",
                "cinterop",
                "-def",
                def.toString(),
                "-target",
                KotlinTarget.konan(target),
                "-o",
                klib.toString(),
                "-Xmodule-name",
                (m.manifest.group == null ? m.name() : m.manifest.group + ":" + m.name()) + "-cinterop-" + name,
                "-compiler-option",
                "-I" + def.getParent(),
                "-libraryPath",
                def.getParent().toString()
        ));
        Exec.Result res;
        try (Log.Progress ignored = Log.working("Binding", name + " for " + target)) {
            res = Exec.capture(m.dir, command, KotlinNative.environment());
        }
        Fs.deleteTree(klib.resolveSibling(klib.getFileName() + "-build"));
        Log.tool(messages(KotlinTargets.messages(res)));
        if (!res.ok() || !Files.isRegularFile(klib)) {
            Fs.deleteTree(klib);
            throw new JpmException(
                    m.name() + ": the bindings of " + m.dir.relativize(def) + " for " + target + " failed"
            );
        }
        Fs.write(stamp, key);
        Log.step("Bound", m.name() + " to " + name + " for " + target + Log.dim(" (Kotlin " + version + ")"));
    }

    static String messages(String output) {
        return String.join(
                "\n",
                output.lines()
                        .filter(l -> !l.startsWith("\tat ") && !l.startsWith("\t... "))
                        .map(l -> THROWN.matcher(l).replaceFirst(""))
                        .toList()
        )
                .strip();
    }

    private static Set<Path> inputs(Project.Module m, Path def) {
        String text = Fs.read(def);
        Set<Path> folders = new LinkedHashSet<>(List.of(def.getParent())), out = new LinkedHashSet<>(List.of(def));
        for (Matcher i = INCLUDE.matcher(text); i.find(); ) folders.add(m.dir.resolve(i.group(1)).normalize());
        for (Matcher p = LIBRARY_PATHS.matcher(text); p.find(); )
            for (String path : p.group(1).strip().split("\\s+")) folders.add(m.dir.resolve(path).normalize());
        for (Path folder : folders) {
            if (!folder.startsWith(m.project.dir) || folder.equals(m.dir)) continue;
            for (Path f : Fs.files(folder, null))
                if (f.toString().matches(".*\\.(h|hh|hpp|hxx|inc|a|lib)")) out.add(f);
        }
        return out;
    }
}
