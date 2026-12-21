package dev.jpm.build;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Which configuration the build cache was last used with: a hash of each {@code project.jsonc} of the project and of
 * the settings files of extensions that ask for it, kept in the build cache itself, so that {@code jpm clean} takes it
 * along. A JSON file counts by its values: comments, whitespace and {@code "$schema"} do not change its hash.
 */
public final class ConfigRecord {
    private static final String MISSING = "missing";

    private ConfigRecord() {
    }

    /**
     * Records the configuration a build has just used, and returns the files that are not as the build before it had
     * them, relative to the project: none when no build is recorded, and none for a file that build did not record.
     *
     * @param settings names of extensions' settings files, looked for in the project's folder and in each module's
     */
    public static List<String> update(Project p, Collection<String> settings) {
        Set<Path> dirs = new LinkedHashSet<>();
        dirs.add(p.dir);
        for (Project.Module m : p.modules) dirs.add(m.dir);
        Map<String, String> now = new TreeMap<>();
        now.put(Manifest.FILE, hash(p.root.root));
        for (Project.Module m : p.modules) now.put(relative(p, m.manifest.file), hash(m.manifest.root));
        for (Path dir : dirs)
            for (String name : settings) now.put(relative(p, dir.resolve(name)), hash(dir.resolve(name)));

        Path record = p.dir.resolve(".cache").resolve("build").resolve(".config.json");
        Map<?, ?> before = read(record);
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, String> e : now.entrySet()) {
            Object old = before.get(e.getKey());
            if (old != null && !old.equals(e.getValue())) changed.add(e.getKey());
        }
        if (!now.equals(before)) Fs.write(record, Jsonc.write(now));
        return changed;
    }

    private static String relative(Project p, Path file) {
        return Fs.slash(p.dir.relativize(file));
    }

    private static String hash(Jsonc.Node node) {
        if (!(node.value instanceof Map<?, ?> values)) return Hash.sha256(Jsonc.write(node.value));
        Map<Object, Object> own = new LinkedHashMap<>(values);
        own.remove("$schema");
        return Hash.sha256(Jsonc.write(own));
    }

    private static String hash(Path file) {
        if (!Files.isRegularFile(file)) return MISSING;
        String name = file.getFileName().toString();
        if (name.endsWith(".json") || name.endsWith(".jsonc")) {
            try {
                return hash(Jsonc.parseNode(Fs.read(file)));
            } catch (Jsonc.ParseException ignored) {
                return Hash.sha256(file);
            }
        }
        return Hash.sha256(file);
    }

    private static Map<?, ?> read(Path record) {
        if (!Files.isRegularFile(record)) return Map.of();
        try {
            return Jsonc.parse(Fs.read(record)) instanceof Map<?, ?> m ? m : Map.of();
        } catch (Jsonc.ParseException e) {
            return Map.of();
        }
    }
}
