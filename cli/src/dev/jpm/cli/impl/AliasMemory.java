package dev.jpm.cli.impl;

import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.util.Fs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class AliasMemory {
    private AliasMemory() {
    }

    static Path file(Path cwd, Project p) {
        return p != null
                ? p.dir.resolve(".cache").resolve("aliases.json")
                : Fs.home().resolve("cache").resolve("aliases.json");
    }

    static boolean warn(Path cwd, Project p, String program, ExtensionSet.Alias alias) {
        Path f = file(cwd, p);
        Map<String, Object> all = read(f);
        String key = program.equals(ExtensionSet.PROJECT) ? alias.name() : program + alias.name();
        List<String> now = alias.actions().stream().map(ExtensionSet.Action::id).toList();
        if (now.equals(all.get(key))) return false;
        all.put(key, now);
        try {
            Fs.mkdirs(f.getParent());
            Fs.write(f, Jsonc.write(all) + "\n");
        } catch (RuntimeException e) {
            Log.debug("could not remember the actions of " + alias.name() + ": " + e.getMessage());
        }
        for (ExtensionSet.Excluded x : alias.excluded()) {
            String id = x.action().id();
            if (x.unintended()) {
                Log.warn(id + " is left out of `" + program + alias.name() + "`: " + x.reason()
                        + ". This is probably unintended:"
                        + " report it to the author of " + id + ", who can declare \"breaks\": [\"" + x.other() + "\"]."
                        + " `" + program + x.action().command().name() + "` still runs it.");
            } else {
                Log.warn(id + " is left out of `" + program + alias.name() + "`: " + x.reason() + ". `" + program
                        + x.action().command().name() + "` still runs it.");
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> read(Path f) {
        Map<String, Object> out = new TreeMap<>();
        if (!Files.isRegularFile(f)) return out;
        try {
            if (Jsonc.parse(Fs.read(f)) instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (e.getValue() instanceof List<?> l)
                        out.put(String.valueOf(e.getKey()), new ArrayList<>((List<Object>) l));
                }
            }
        } catch (RuntimeException e) {
            Log.debug("ignoring " + f + ": " + e.getMessage());
        }
        return out;
    }
}
