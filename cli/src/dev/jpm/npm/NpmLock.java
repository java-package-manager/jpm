package dev.jpm.npm;

import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.util.Fs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The npm packages of a Kotlin target of a module, from the lockfile that npm wrote for it (ADR 0032).
 *
 * @param module   the module
 * @param target   the Kotlin target, such as {@code js}
 * @param direct   the ids of the packages the module's libraries ask for
 * @param packages every package by id, those asked for first
 */
public record NpmLock(Project.Module module, String target, Set<String> direct, Map<String, Pkg> packages) {
    private static final String FOLDER = "node_modules/";

    /**
     * One locked package.
     *
     * @param name         its name, such as {@code @js-joda/core}
     * @param version      its version
     * @param sha512       the SHA-512 of its archive as lowercase hex, or null when the lockfile has none
     * @param license      its license as its author wrote it, or null
     * @param dependencies the ids of the packages it uses
     * @param path         the packages that lead to it from the module, itself included, by name
     */
    public record Pkg(
            String name,
            String version,
            String sha512,
            String license,
            Set<String> dependencies,
            List<String> path
    ) {
        /**
         * Its name and version, such as {@code ws@8.18.0}.
         */
        public String id() {
            return name + "@" + version;
        }
    }

    /**
     * The name of the lockfile for a target, which is beside the module's manifest.
     */
    public static String file(String target) {
        return "project." + target + ".npm-lock.json";
    }

    /**
     * The npm lockfiles of a project's modules, in the order of the modules and their targets.
     */
    public static List<NpmLock> of(Project project) {
        List<NpmLock> out = new ArrayList<>();
        for (Project.Module m : project.modules) {
            for (String target : List.of("js", "wasmJs")) {
                Path file = m.dir.resolve(file(target));
                if (m.manifest.builds(target) && Files.isRegularFile(file)) out.add(read(m, target, file));
            }
        }
        return out;
    }

    private static NpmLock read(Project.Module m, String target, Path file) {
        Set<String> direct = new LinkedHashSet<>();
        Map<String, Pkg> packages = new LinkedHashMap<>();
        Map<?, ?> all;
        try {
            all = Jsonc.parse(Fs.read(file)) instanceof Map<?, ?> root && root.get("packages") instanceof Map<?, ?> p
                    ? p
                    : Map.of();
        } catch (Jsonc.ParseException e) {
            Log.warn(file + " is not JSON, so its npm packages are left out: " + e.getMessage());
            all = Map.of();
        }
        Map<String, List<String>> paths = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        for (String at : uses(all, "")) {
            direct.add(id(all, at));
            paths.put(at, List.of(name(all, at)));
            queue.add(at);
        }
        while (!queue.isEmpty()) {
            String at = queue.poll();
            Map<?, ?> entry = (Map<?, ?>) all.get(at);
            Set<String> dependencies = new LinkedHashSet<>();
            for (String used : uses(all, at)) {
                dependencies.add(id(all, used));
                if (paths.containsKey(used)) continue;
                List<String> path = new ArrayList<>(paths.get(at));
                path.add(name(all, used));
                paths.put(used, List.copyOf(path));
                queue.add(used);
            }
            Pkg p = new Pkg(
                    name(all, at),
                    String.valueOf(entry.get("version")),
                    sha512(entry.get("integrity")),
                    entry.get("license") instanceof String s ? s : null,
                    dependencies,
                    paths.get(at)
            );
            packages.putIfAbsent(p.id(), p);
        }
        return new NpmLock(m, target, direct, packages);
    }

    private static List<String> uses(Map<?, ?> all, String at) {
        List<String> out = new ArrayList<>();
        if (!(all.get(at) instanceof Map<?, ?> entry)) return out;
        for (String kind : List.of("dependencies", "optionalDependencies", "peerDependencies")) {
            if (!(entry.get(kind) instanceof Map<?, ?> names)) continue;
            for (Object name : names.keySet()) {
                String found = find(all, at, String.valueOf(name));
                if (found != null && !out.contains(found)) out.add(found);
            }
        }
        return out;
    }

    /**
     * Where Node.js finds a package from the one at {@code from}: in its own folder of packages, else in one further up.
     */
    private static String find(Map<?, ?> all, String from, String name) {
        for (String at = from; ; at = at.substring(0, Math.max(0, at.lastIndexOf(FOLDER) - 1))) {
            String candidate = (at.isEmpty() ? "" : at + "/") + FOLDER + name;
            if (all.get(candidate) instanceof Map<?, ?> entry && entry.get("version") != null) return candidate;
            if (at.isEmpty()) return null;
        }
    }

    private static String name(Map<?, ?> all, String at) {
        return all.get(at) instanceof Map<?, ?> entry && entry.get("name") instanceof String alias
                ? alias
                : at.substring(at.lastIndexOf(FOLDER) + FOLDER.length());
    }

    private static String id(Map<?, ?> all, String at) {
        return name(all, at) + "@" + ((Map<?, ?>) all.get(at)).get("version");
    }

    private static String sha512(Object integrity) {
        if (!(integrity instanceof String s)) return null;
        for (String one : s.split("\\s+")) {
            if (!one.startsWith("sha512-")) continue;
            try {
                return HexFormat.of().formatHex(Base64.getDecoder().decode(one.substring(7)));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return null;
    }
}
