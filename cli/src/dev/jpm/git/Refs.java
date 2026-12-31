package dev.jpm.git;

import dev.jpm.api.log.Log;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The branches and tags of a Git repository with the commits they name, as {@code git ls-remote --symref} lists them.
 *
 * @param tags     tag name to commit, not to the tag object of an annotated tag
 * @param branches branch name to commit
 * @param head     the default branch, or null
 * @param at       when the server was asked
 * @param asked    whether this run of jpm asked the server, instead of finding them in the cache
 */
record Refs(Map<String, String> tags, Map<String, String> branches, String head, Instant at, boolean asked) {
    private static final String BRANCH = "refs/heads/", TAG = "refs/tags/", PEELED = "^{}";

    static Refs of(String listed, Instant at, boolean asked) {
        Map<String, String> tags = new LinkedHashMap<>(), branches = new LinkedHashMap<>();
        String head = null;
        for (String line : listed.split("\\R")) {
            int tab = line.indexOf('\t');
            if (tab < 0) continue;
            String what = line.substring(0, tab), name = line.substring(tab + 1);
            if (what.startsWith("ref: ")) {
                if (name.equals("HEAD") && what.startsWith(BRANCH, 5)) head = what.substring(5 + BRANCH.length());
            } else if (name.startsWith(BRANCH)) {
                if (!name.endsWith(PEELED)) branches.put(name.substring(BRANCH.length()), what);
            } else if (name.startsWith(TAG)) {
                String tag = name.substring(TAG.length());
                tags.put(tag.endsWith(PEELED) ? tag.substring(0, tag.length() - PEELED.length()) : tag, what);
            }
        }
        return new Refs(tags, branches, head, at, asked);
    }

    /**
     * What {@link GitRepo} kept in {@code file} (when, from where, the list), or null when it is of another URL.
     */
    static Refs read(Path file, String url) {
        if (!Files.isRegularFile(file)) return null;
        try {
            String[] parts = Fs.read(file).split("\n", 3);
            return parts.length == 3 && parts[1].equals(url) ? of(parts[2], Instant.parse(parts[0]), false) : null;
        } catch (JpmException | DateTimeParseException e) {
            Log.debug("ignoring " + file + ": " + e.getMessage());
            return null;
        }
    }

    boolean leadTo(String commit) {
        return tags.containsValue(commit) || branches.containsValue(commit);
    }

    List<String> startingWith(String prefix) {
        return Stream.concat(tags.values().stream(), branches.values().stream())
                .filter(c -> c.startsWith(prefix))
                .distinct()
                .toList();
    }
}
