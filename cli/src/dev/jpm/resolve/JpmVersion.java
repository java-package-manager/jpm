package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.api.json.Jsonc;
import dev.jpm.git.GitRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.util.JpmReleases;
import dev.jpm.util.Releases;
import dev.jpm.version.Tags;
import dev.jpm.version.Version;
import dev.jpm.version.VersionSpec;
import dev.jpm.version.VersionSpecs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The jpm version a project runs with (ADR 0020): {@code "jpm"} in its manifest, which can be a range, and the
 * version {@code project.lock} pins for that range.
 */
public final class JpmVersion {
    /**
     * What {@code jpm update} calls the project's jpm.
     */
    public static final String ID = "jpm";

    private JpmVersion() {
    }

    /**
     * The version an exact {@code "jpm"} names, or null when it is a range.
     */
    public static String exact(String spec) {
        VersionSpec s = VersionSpecs.parse(spec);
        return s.isExact() ? s.exactVersion().toString() : null;
    }

    /**
     * The version {@code project.lock} pins, or null when there is none. It reads only that field, since the lockfile
     * may be of a newer jpm.
     */
    public static String locked(Path lockFile) {
        if (!Files.isRegularFile(lockFile)) return null;
        try {
            return Jsonc.parse(Fs.read(lockFile)) instanceof Map<?, ?> m && m.get(ID) instanceof String v ? v : null;
        } catch (Jsonc.ParseException e) {
            try {
                return Lockfile.read(lockFile).jpm;
            } catch (JpmException unreadable) {
                return null;
            }
        }
    }

    /**
     * Whether {@code spec} takes {@code version}.
     */
    public static boolean allows(String spec, String version) {
        return version != null && VersionSpecs.parse(spec).matches(Version.of(version));
    }

    /**
     * The version a project with {@code spec} runs with, asking no server: an exact one, or the one that is locked
     * for the range; null when none is.
     */
    public static String known(String spec, String locked) {
        String exact = exact(spec);
        return exact != null ? exact : allows(spec, locked) ? locked : null;
    }

    /**
     * Every released version that understands a range in {@code "jpm"}, or that can be pinned at all when
     * {@code exact}. They are the tags of jpm's repository; a mirror has the one release it serves.
     */
    public static List<Version> released(boolean exact) {
        List<Version> out = new ArrayList<>();
        if (JpmReleases.mirror() != null) {
            if (Fs.offline()) throw new JpmException("Offline: cannot find jpm's releases").withHint(Fs.offlineHint());
            String served = Releases.readIfFound(JpmReleases.base(null) + "/VERSION");
            if (served != null) out.add(Version.of(served.strip()));
        } else {
            Set<String> tags = GitRepo.of(key()).tags().keySet();
            for (String t : tags) {
                String v = Tags.version(null, t, tags);
                if (v != null) out.add(Version.of(v));
            }
        }
        Version first = Version.of(exact ? Manifest.FIRST_PINNABLE : Manifest.FIRST_WITH_RANGES);
        out.removeIf(v -> v.compareTo(first) < 0);
        return out;
    }

    /**
     * The newest released version {@code spec} takes, by the project's minimum release age.
     */
    public static String newest(String spec, ReleaseAge age) {
        List<Version> all = released(false);
        VersionSpec range = VersionSpecs.parse(spec);
        return pick(all, range, age).map(Version::toString).orElseThrow(
                () -> new JpmException("No released jpm is in \"" + ID + "\": \"" + spec + "\"").withHint(
                        "a range takes jpm " + Manifest.FIRST_WITH_RANGES
                                + " or later, the first that reads one; name an earlier version exactly"
                )
        );
    }

    /**
     * {@code spec} moved to the newest release, as {@code jpm update --latest} moves a dependency: the syntax stays,
     * and so does a requirement that reaches that release or names a later one.
     */
    public static String moved(String spec, ReleaseAge age) {
        VersionSpec current = VersionSpecs.parse(spec);
        List<Version> all = released(current.isExact());
        Version newest = latest(all, age);
        if (newest == null || current.matches(newest)) return spec;
        if (current.isExact() && current.exactVersion().compareTo(newest) > 0) return spec;
        String moved = VersionSpecs.move(spec, newest, all, false);
        return moved != null ? moved : newest.toString();
    }

    /**
     * The newest release that is no prerelease, by the project's minimum release age; null when there is none.
     */
    public static Version latest(List<Version> all, ReleaseAge age) {
        return pick(all, VersionSpecs.parse("latest"), age).orElse(null);
    }

    private static Optional<Version> pick(List<Version> all, VersionSpec spec, ReleaseAge age) {
        Optional<Version> best = spec.best(all);
        if (!age.active() || JpmReleases.mirror() != null) return best;
        List<Version> old = all.stream()
                .filter(v -> age.allowsTag(key(), v.toString(), v.toString()))
                .toList();
        Optional<Version> aged = spec.best(old);
        if (aged.isEmpty()) best.ifPresent(v -> age.warnTooYoung(ID, v));
        return aged.isPresent() ? aged : best;
    }

    private static DepKey key() {
        return DepKey.parse("github:" + JpmReleases.repo());
    }
}
