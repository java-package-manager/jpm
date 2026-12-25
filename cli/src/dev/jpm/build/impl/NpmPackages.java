package dev.jpm.build.impl;

import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.npm.NpmLock;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class NpmPackages {
    private NpmPackages() {
    }

    static Map<String, String> needed(Collection<Path> klibs, List<Path> programs) {
        StringBuilder text = null;
        Map<String, String> out = new TreeMap<>();
        for (Path klib : klibs) {
            for (Map.Entry<String, String> e : dependencies(klib).entrySet()) {
                if (text == null) {
                    text = new StringBuilder();
                    for (Path p : programs) text.append(Fs.read(p)).append('\n');
                }
                if (text.indexOf("'" + e.getKey() + "'") >= 0 || text.indexOf("\"" + e.getKey() + "\"") >= 0)
                    out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    static Path install(
            Project.Module m,
            String target,
            Map<String, String> needed,
            Path dir,
            boolean tests,
            boolean frozen
    ) {
        if (needed.isEmpty()) {
            Fs.deleteTree(dir);
            return null;
        }
        Path npm = Exec.which(System.getProperty("os.name").toLowerCase().contains("win") ? "npm.cmd" : "npm");
        if (npm == null) {
            List<String> packages = needed.entrySet().stream()
                    .map(e -> e.getKey() + "@" + e.getValue())
                    .toList();
            Log.warn(m.name() + " uses npm packages for " + target
                    + ", but there is no npm on PATH to install them: " + String.join(", ", packages));
            return null;
        }
        Path modules = dir.resolve("node_modules"),
                lock = m.dir.resolve(NpmLock.file(target)),
                own = dir.resolve("package-lock.json");
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("name", m.manifest.artifactName);
        root.put("version", m.version());
        root.put("private", true);
        root.put("type", "module");
        root.put("dependencies", needed);
        String text = Jsonc.write(root) + "\n", locked = Files.isRegularFile(lock) ? Fs.read(lock) : null;
        Path stamp = dir.resolve("npm.key");
        String key = new Hash().add(text).add(String.valueOf(locked)).hex();
        if (Files.isDirectory(modules) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(key)) return modules;
        if (frozen && !tests && locked == null)
            throw new JpmException(m.name() + ": " + NpmLock.file(target) + " is missing and --frozen was given")
                    .withHint("run `jpm build` and commit it");

        Fs.deleteTree(dir);
        Fs.write(dir.resolve("package.json"), text);
        if (locked != null) Fs.write(own, locked);
        boolean exact = frozen && !tests;
        List<String> command = new ArrayList<>(List.of(npm.toString(), exact ? "ci" : "install"));
        command.addAll(List.of("--ignore-scripts", "--no-bin-links", "--no-audit", "--no-fund", "--loglevel=error"));
        if (Fs.offline()) command.add("--offline");
        Exec.Result r;
        try (Log.Progress ignored = Log.working("Installing", "npm packages for " + m.name())) {
            r = Exec.capture(dir, command);
        }
        if (!r.ok())
            throw new JpmException(m.name() + ": npm could not install the packages for " + target
                    + ":\n" + (r.out() + r.err()).strip())
                    .withHint(
                            exact
                                    ? "if " + NpmLock.file(target) + " is out of date, run `jpm build` and commit it"
                                    : null
                    );
        Fs.mkdirs(modules);
        if (!tests && !exact) {
            String now = Fs.read(own);
            if (!now.equals(locked)) Fs.write(lock, now);
            key = new Hash().add(text).add(now).hex();
        }
        Fs.write(stamp, key);
        Log.step("Installed", needed.size() + " npm package" + (needed.size() == 1 ? "" : "s") + " for " + m.name());
        return modules;
    }

    private static Map<String, String> dependencies(Path klib) {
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
            throw JpmException.archive("Could not read", klib, e);
        }
        return out;
    }
}
