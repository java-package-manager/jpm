package dev.jpm.cli.impl;

import dev.jpm.DepKey;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.git.GitRepo;
import dev.jpm.json.JsoncEdit;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.ExtensionDeps;
import dev.jpm.resolve.GradleDist;
import dev.jpm.resolve.ReleaseAge;
import dev.jpm.util.JpmException;
import dev.jpm.version.Tags;
import dev.jpm.version.Version;
import dev.jpm.version.VersionSpecs;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

final class DepArgs {
    private DepArgs() {
    }

    record DepArg(DepKey key, String spec) {
    }

    static DepArg parse(String s) {
        String keyPart = s, spec = null;
        boolean git = DepKey.isGitAddress(s) || DepKey.looksLikeGit(s);
        int hash = s.indexOf('#');
        int scheme = s.indexOf("://");
        int at = s.indexOf('@', git ? s.indexOf('/', scheme < 0 ? 0 : scheme + 3) : 0);
        if (hash > 0 && (at < 0 || hash < at)) {
            keyPart = s.substring(0, hash);
            spec = s.substring(hash);
        } else if (at > 0) {
            keyPart = s.substring(0, at);
            spec = s.substring(at + 1);
        } else if (!git && !s.startsWith("workspace:")) {
            String[] parts = s.split(":");
            if ((parts.length == 3 && !parts[2].isEmpty() && Character.isDigit(parts[2].charAt(0)))
                    || parts.length == 4) {
                int last = s.lastIndexOf(':');
                keyPart = s.substring(0, last);
                spec = s.substring(last + 1);
            }
        }
        return new DepArg(DepKey.parse(keyPart), spec == null || spec.isBlank() ? null : spec);
    }

    static String latestSpec(MavenRepo repo, DepKey key) {
        return latestSpec(repo, key, ReleaseAge.none(), ExtensionDeps.global());
    }

    static String latestSpec(MavenRepo repo, DepKey key, ReleaseAge age, ExtensionDeps provided) {
        if (key.isGradle()) return GradleDist.latest();
        if (key.isExtension()) return provided.resolve(key, "latest").version();
        if (key.isMaven()) {
            List<Version> all = repo.versions(key.group(), key.artifact());
            Optional<Version> best = age.pick(
                    key.toString(),
                    all,
                    vs -> vs.stream().filter(v -> !v.isPreRelease() && !v.isSnapshot()).max(Comparator.naturalOrder())
            );
            return best.orElse(all.getLast()).toString();
        }
        if (key.isGit()) {
            GitRepo git = GitRepo.of(key);
            Map<String, String> tags = git.tags();
            Version best = null, newest = null;
            for (String t : tags.keySet()) {
                String v = Tags.version(key.module(), t, tags.keySet());
                if (v == null) continue;
                Version vv = Version.of(v);
                if (vv.isPreRelease()) continue;
                if (newest == null || vv.compareTo(newest) > 0) newest = vv;
                if ((best == null || vv.compareTo(best) > 0) && age.allowsTag(key, t, v)) best = vv;
            }
            if (best == null) best = newest;
            if (best != null) return "^" + best;
            return "#" + git.defaultBranch();
        }
        return "*";
    }

    static String latestSpec(MavenRepo repo, DepKey key, ReleaseAge age, ExtensionDeps provided, String current) {
        String latest = latestSpec(repo, key, age, provided);
        if (latest.equals(current) || latest.startsWith("#") || latest.equals("*")) return latest;
        if (key.isExtension()) {
            try {
                if (provided.resolve(key, current).version().equals(latest)) return current;
            } catch (JpmException e) {
                Log.debug(e.getMessage());
            }
        }
        if (!VersionSpecs.looksLikeSpec(current) && (key.isGit() || !VersionSpecs.isBareVersion(current)))
            return latest;
        return moved(versions(repo, key), key, current, latest);
    }

    private static List<Version> versions(MavenRepo repo, DepKey key) {
        List<Version> all = new ArrayList<>();
        if (key.isMaven()) {
            all.addAll(repo.versions(key.group(), key.artifact()));
        } else if (key.isGit()) {
            Set<String> tags = GitRepo.of(key).tags().keySet();
            for (String t : tags) {
                String v = Tags.version(key.module(), t, tags);
                if (v != null) all.add(Version.of(v));
            }
        }
        return all;
    }

    private static String moved(List<Version> all, DepKey key, String current, String latest) {
        Version newest = Version.of(key.isGit() ? latest.substring(1) : latest);
        all.removeIf(v -> v.compareTo(newest) > 0);
        if (all.isEmpty()) all.add(newest);
        try {
            if (VersionSpecs.parse(current, key.isGit()).best(all).filter(newest::equals).isPresent()) return current;
            String moved = VersionSpecs.move(current, newest, all, key.isGit());
            return moved == null ? latest : moved;
        } catch (IllegalArgumentException e) {
            return latest;
        }
    }

    static String setSpec(String src, List<String> section, String key, String spec) {
        Jsonc.Node value = Jsonc.parseNode(src);
        for (String s : section) value = value == null ? null : value.get(s);
        if (value != null) value = value.get(key);
        if (value == null || !value.isObject()) return JsoncEdit.set(src, section, key, Jsonc.quote(spec));
        List<String> path = new ArrayList<>(section);
        path.add(key);
        return JsoncEdit.set(src, path, "version", Jsonc.quote(spec));
    }
}
