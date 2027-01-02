package dev.jpm.resolve.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.api.log.Log;
import dev.jpm.git.GitRepo;
import dev.jpm.resolve.GitModule;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ReleaseAge;
import dev.jpm.resolve.Resolver;
import dev.jpm.resolve.Resolver.Request;
import dev.jpm.resolve.Resolver.Selected;
import dev.jpm.util.JpmException;
import dev.jpm.version.Tags;
import dev.jpm.version.Version;
import dev.jpm.version.VersionSpec;
import dev.jpm.version.VersionSpecs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

public final class GitVersions {
    private static final Pattern HEX = Pattern.compile("[0-9a-f]{7,40}");

    private final Graph previous;
    private final Predicate<String> locked;
    private final Map<String, Map<String, String>> tagMemo = new ConcurrentHashMap<>();

    private final ReleaseAge age;

    public GitVersions(Graph previous, Predicate<String> locked, ReleaseAge age) {
        this.previous = previous;
        this.locked = locked;
        this.age = age;
    }

    String branchCommit(String id, GitRepo git, String branch, Request r) {
        Graph.Pkg prev = previous == null ? null : previous.get(id);
        return locked.test(id) && prev != null && prev.commit != null && r.direct() && from(prev, branch)
                ? prev.commit
                : git.branchHead(branch);
    }

    public Selected choose(String id, List<Request> reqs) {
        if (locked.test(id) && accepted(previous.get(id), reqs)) {
            Graph.Pkg p = previous.get(id);
            boolean asked = reqs.stream().anyMatch(r -> r.direct() && ref(r.spec()) != null);
            return new Selected(p.version, p.commit, p.tag, asked ? p.ref : null);
        }
        DepKey key = DepKey.parse(id);
        GitRepo git = GitRepo.of(key);
        List<Selected> pins = new ArrayList<>();
        List<Request> pinReqs = new ArrayList<>();
        List<VersionSpec> ranges = new ArrayList<>();
        boolean onlySiblingPins = reqs.stream().allMatch(r -> r.spec().trim().startsWith("@"));
        for (Request r : reqs) {
            String s = r.spec().trim();
            if (s.startsWith("@") && !onlySiblingPins) continue;
            if (s.startsWith("@")) {
                pins.add(commitSelection(key, s.substring(1)));
                pinReqs.add(r);
            } else if (s.startsWith("#")) {
                pins.add(commitSelection(key, branchCommit(id, git, s.substring(1), r)));
                pinReqs.add(r);
            } else if (HEX.matcher(s).matches() && !VersionSpecs.looksLikeSpec(s)) {
                String full = git.resolveCommit(s);
                if (full == null) throw new JpmException(id + ": commit " + s + " not found");
                pins.add(commitSelection(key, full));
                pinReqs.add(r);
            } else if (VersionSpecs.looksLikeSpec(s)) {
                try {
                    ranges.add(VersionSpecs.parse(s, true));
                } catch (IllegalArgumentException e) {
                    throw new JpmException(id + " (required by " + r.from() + "): " + e.getMessage());
                }
            } else {
                Map<String, String> tags = tags(key);
                String commit = tags.get(s);
                if (commit == null && !git.hasBranch(s) && fetchedAgain(key)) return choose(id, reqs);
                if (commit != null) {
                    pins.add(tagSelection(key, s, commit));
                } else if (git.hasBranch(s)) {
                    pins.add(commitSelection(key, branchCommit(id, git, s, r)));
                } else {
                    throw new JpmException(id + ": no tag or branch \"" + s + "\" in " + key.repoKey()
                            + " (a version range, tag, branch or commit; #name is always a branch)");
                }
                pinReqs.add(r);
            }
        }
        if (!pins.isEmpty()) {
            Selected chosen = null;
            for (int i = 0; i < pins.size(); i++) {
                if (pinReqs.get(i).direct()) {
                    chosen = pins.get(i);
                    if (!pinReqs.get(i).spec().trim().equals(chosen.tag()))
                        chosen = chosen.withRef(ref(pinReqs.get(i).spec()));
                    break;
                }
            }
            if (chosen == null) {
                for (Selected s : pins) {
                    if (chosen == null || Version.of(s.version()).compareTo(Version.of(chosen.version())) > 0)
                        chosen = s;
                }
            }
            for (Selected s : pins) {
                if (!s.commit().equals(chosen.commit())) {
                    Log.warn(id + " is pinned to several commits; using " + chosen.commit().substring(0, 7)
                            + " (" + chosen.version() + ")");
                    break;
                }
            }
            for (VersionSpec r : ranges) {
                if (!r.matches(Version.of(stripBuild(chosen.version())))) {
                    throw Resolver.conflict(id, reqs);
                }
            }
            return chosen;
        }
        Map<String, String> tags = tags(key);
        Map<Version, String> byVersion = byVersion(key, tags);
        Version best = newest(byVersion, ranges, v -> true);
        Version oldEnough = newest(byVersion, ranges, v -> age.allowsTag(key, byVersion.get(v), v.toString()));
        if (best != null && age.active() && !best.equals(oldEnough)) {
            if (oldEnough != null) {
                Log.debug("minimumReleaseAge: " + id + " " + best + " is too young, taking " + oldEnough);
                best = oldEnough;
            } else if (!ranges.stream().allMatch(VersionSpec::isExact)) {
                age.warnTooYoung(id, best);
            }
        }
        if (best == null && fetchedAgain(key)) return choose(id, reqs);
        if (best == null) {
            StringBuilder sb =
                    new StringBuilder("No tag of " + key.repoKey() + " matches every requirement for " + id + ":");
            for (Request r : reqs) sb.append("\n  ").append(r.spec()).append("  required by ").append(r.from());
            List<String> avail = byVersion.keySet().stream()
                    .sorted()
                    .map(Version::toString)
                    .toList();
            sb.append("\nAvailable versions: ")
                    .append(avail.isEmpty() ? "(no version tags)" : String.join(", ", avail));
            throw new JpmException(sb.toString());
        }
        String tag = byVersion.get(best);
        return tagSelection(key, tag, tags.get(tag));
    }

    private static Map<Version, String> byVersion(DepKey key, Map<String, String> tags) {
        Map<Version, String> out = new LinkedHashMap<>();
        for (String tag : tags.keySet()) {
            String v = Tags.version(key.module(), tag, tags.keySet());
            if (v != null) out.putIfAbsent(Version.of(v), tag);
        }
        return out;
    }

    private static Version newest(
            Map<Version, String> byVersion,
            List<VersionSpec> ranges,
            Predicate<Version> allowed
    ) {
        Version best = null;
        for (Version v : byVersion.keySet()) {
            if (best != null && v.compareTo(best) <= 0) continue;
            if (ranges.stream().allMatch(r -> r.matches(v) && (!v.isPreRelease() || r.text().contains("-")))
                    && allowed.test(v))
                best = v;
        }
        return best;
    }

    public void loadAhead(String id, List<Request> reqs) {
        DepKey key = DepKey.parse(id);
        GitRepo git = GitRepo.of(key);
        Map<String, String> tags = tags(key);
        List<VersionSpec> ranges = new ArrayList<>();
        for (Request r : reqs) {
            String s = r.spec().trim();
            if (s.startsWith("@")) continue;
            if (VersionSpecs.looksLikeSpec(s)) {
                ranges.add(VersionSpecs.parse(s, true));
                continue;
            }
            String commit = tags.get(s);
            if (s.startsWith("#")) commit = git.branchHead(s.substring(1));
            else if (commit == null && HEX.matcher(s).matches()) commit = git.resolveCommit(s);
            else if (commit == null && git.hasBranch(s)) commit = git.branchHead(s);
            if (commit != null) git.ensureCommit(commit);
            return;
        }
        Map<Version, String> byVersion = byVersion(key, tags);
        Version best = newest(byVersion, ranges, v -> age.allowsTag(key, byVersion.get(v), v.toString()));
        if (best != null) git.ensureCommit(tags.get(byVersion.get(best)));
    }

    private static boolean accepted(Graph.Pkg p, List<Request> reqs) {
        if (p.commit == null) return false;
        boolean onlySiblingPins = reqs.stream().allMatch(r -> r.spec().trim().startsWith("@"));
        for (Request r : reqs) {
            String s = r.spec().trim();
            boolean ok;
            if (s.startsWith("@")) ok = !onlySiblingPins || s.substring(1).equals(p.commit);
            else if (s.startsWith("#")) ok = r.direct() && from(p, s.substring(1));
            else if (HEX.matcher(s).matches() && !VersionSpecs.looksLikeSpec(s)) ok = p.commit.startsWith(s);
            else if (VersionSpecs.looksLikeSpec(s)) ok = p.tag != null && matches(s, p.version);
            else ok = s.equals(p.tag) || r.direct() && s.equals(p.ref);
            if (!ok) return false;
        }
        return true;
    }

    private static boolean from(Graph.Pkg p, String branch) {
        return p.ref == null ? p.tag == null : p.ref.equals(branch);
    }

    private static String ref(String spec) {
        String s = spec.trim();
        if (s.startsWith("#")) return s.substring(1);
        return s.startsWith("@") || VersionSpecs.looksLikeSpec(s) ? null : s;
    }

    private static boolean matches(String spec, String version) {
        try {
            return VersionSpecs.parse(spec, true).matches(Version.of(version));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String stripBuild(String v) {
        int p = v.indexOf('+');
        return p < 0 ? v : v.substring(0, p);
    }

    Map<String, String> tags(DepKey key) {
        return tagMemo.computeIfAbsent(key.repoKey().toString(), k -> GitRepo.of(key).tags());
    }

    private boolean fetchedAgain(DepKey key) {
        if (!GitRepo.of(key).fetchAgain()) return false;
        tagMemo.remove(key.repoKey().toString());
        return true;
    }

    Selected tagSelection(DepKey key, String tag, String commit) {
        GitModule mod = GitModule.locate(key, commit);
        String declared = mod.version();
        String fromTag = Tags.version(key.module(), tag, tags(key).keySet());
        if (fromTag != null && !Version.of(fromTag).equals(Version.of(declared))) {
            throw new JpmException(
                    key + ": tag " + tag + " points to a commit whose " + Manifest.FILE + " says version " + declared
            )
                    .withHint("tags must match the manifest's version: tell its author, or depend on the commit "
                            + commit.substring(0, 7));
        }
        return new Selected(fromTag != null ? fromTag : declared, commit, tag);
    }

    Selected commitSelection(DepKey key, String commit) {
        Map<String, String> tags = tags(key);
        GitModule mod = GitModule.locate(key, commit);
        for (Map.Entry<String, String> t : tags.entrySet()) {
            String fromTag = t.getValue().equals(commit) ? Tags.version(key.module(), t.getKey(), tags.keySet()) : null;
            if (fromTag != null && Version.of(fromTag).equals(Version.of(mod.version())))
                return new Selected(fromTag, commit, t.getKey());
        }
        return new Selected(mod.version() + "+" + commit.substring(0, 7), commit, null);
    }
}
