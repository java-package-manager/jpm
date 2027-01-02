package dev.jpm.cli.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.build.NativeExtensions;
import dev.jpm.git.GitRepo;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.ExtensionDeps;
import dev.jpm.resolve.Extensions;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.resolve.KnownExtensions;
import dev.jpm.resolve.Lockfile;
import dev.jpm.resolve.ReleaseAge;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.util.Parallel;
import dev.jpm.version.Tags;
import dev.jpm.version.Version;
import dev.jpm.version.VersionSpecs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class GlobalExtensions {
    static final String ONCE = "x";

    private GlobalExtensions() {
    }

    static int add(Path cwd, List<String> args) {
        for (String a : args) {
            DepArgs.DepArg d = DepArgs.parse(a);
            if (d.key().isWorkspace()) throw new JpmException("Workspace modules cannot be installed globally");
            String spec = d.spec() != null ? d.spec() : DepArgs.latestSpec(new MavenRepo(List.of()), d.key());
            InstalledExtension e = install(cwd, d.key(), spec);
            Log.step("Installed", e.id() + " (" + d.key() + " " + describe(e.pkg()) + ")" + commands(e));
        }
        return 0;
    }

    static String commands(InstalledExtension e) {
        List<String> names = new ArrayList<>();
        for (Manifest.ExtensionCommand c : e.descriptor().commands()) {
            names.add("`jpm x " + c.name() + "`");
            for (String a : c.aliases()) names.add("`jpm x " + a + "`");
        }
        return names.isEmpty() ? "" : "; run it with " + String.join(", ", new LinkedHashSet<>(names));
    }

    static String describe(Graph.Pkg pkg) {
        if (pkg == null) return "?";
        return pkg.version
                + (pkg.commit != null && !pkg.version.startsWith(pkg.commit.substring(0, 7))
                        ? " (" + pkg.commit.substring(0, 7) + ")"
                        : "");
    }

    private static Project write(Path dir, DepKey key, String spec) {
        Fs.mkdirs(dir);
        Fs.write(
                dir.resolve(Manifest.FILE),
                "{\n  \"name\": \"jpm-global-extension\",\n  \"version\": \"0.0.0\",\n"
                        + "  \"runtime\": { " + Jsonc.quote(key.toString()) + ": " + Jsonc.quote(spec) + " }\n}\n"
        );
        return Project.load(dir);
    }

    static InstalledExtension install(Path cwd, DepKey key, String spec) {
        MavenRepo repo = new MavenRepo(List.of());
        repo.useRecentMetadata();
        return install(cwd, key, spec, repo);
    }

    private static InstalledExtension install(Path cwd, DepKey key, String spec, MavenRepo repo) {
        Path staging = InstalledExtension.globalRoot().resolve(".staging").resolve(key.mavenArtifact());
        Fs.deleteTree(staging);
        String id, lock;
        try {
            Project sp = write(staging, key, spec);
            for (Path existing : InstalledExtension.globalDirs()) {
                Path lockFile = existing.resolve(Manifest.LOCK);
                if (Files.isRegularFile(lockFile)
                        && Manifest.load(existing).dependencies.stream().anyMatch(d -> d.key().equals(key)))
                    Fs.write(sp.lockFile(), Fs.read(lockFile));
            }
            Graph sg = Install.run(sp, repo, new Install.Options(false, true, Set.of(), true));
            InstalledExtension staged = InstalledExtension.load(sp, sg, key, spec, "global", 0);
            refuseProjectScope(staged);
            id = staged.id();
            lock = Fs.read(sp.lockFile());
        } finally {
            Fs.deleteTree(staging);
        }
        Path dir = InstalledExtension.globalRoot().resolve(id);
        Path stamp = dir.resolve("added");
        String added = Files.isRegularFile(stamp) ? Fs.read(stamp).strip() : String.valueOf(System.currentTimeMillis());
        String before = Files.isRegularFile(dir.resolve(Manifest.FILE)) ? Fs.read(dir.resolve(Manifest.FILE)) : null;
        String lockBefore =
                Files.isRegularFile(dir.resolve(Manifest.LOCK)) ? Fs.read(dir.resolve(Manifest.LOCK)) : null;
        Project p = write(dir, key, spec);
        Fs.write(p.lockFile(), lock);
        try {
            Graph g = Install.run(p, repo, Install.Options.normal());
            InstalledExtension e = InstalledExtension.load(p, g, key, spec, "global", Long.parseLong(added));
            List<InstalledExtension> globals = new ArrayList<>();
            for (InstalledExtension x : InstalledExtension.global(true))
                if (!x.id().equals(id)) globals.add(x);
            globals.add(e);
            new ExtensionSet(cwd, null, globals, ExtensionSet.GLOBAL).check();
            build(e);
            Fs.write(stamp, added + "\n");
            ExtensionSet.warnAboutSettings(e);
            e.buildNative(NativeExtensions.standard());
            return e;
        } catch (RuntimeException ex) {
            if (before == null) {
                Fs.deleteTree(dir);
            } else {
                Fs.write(dir.resolve(Manifest.FILE), before);
                if (lockBefore != null) Fs.write(dir.resolve(Manifest.LOCK), lockBefore);
            }
            throw ex;
        }
    }

    static InstalledExtension once(DepKey key, String wanted) {
        MavenRepo repo = new MavenRepo(List.of());
        Path dir = Fs.home()
                .resolve(ONCE)
                .resolve(key.mavenArtifact() + "-" + Hash.sha256(key + " " + wanted).substring(0, 12));
        boolean had = Files.isRegularFile(dir.resolve(Manifest.LOCK));
        boolean keep =
                had && (Fs.offline() || wanted != null && wanted.matches("[0-9a-f]{7,40}|[0-9]+(\\.[0-9]+){2,}\\S*"));
        String spec = wanted;
        if (keep) spec = Manifest.load(dir).dependencies.getFirst().spec();
        else if (wanted == null) spec = DepArgs.latestSpec(repo, key);
        if (!keep) repo.useRecentMetadata();
        Project p = Project.load(Extensions.write(dir, key.toString(), spec, List.of()));
        if (!keep) Install.update(p, repo, new Install.Options(false, true, Set.of(), true));
        InstalledExtension e = InstalledExtension.load(
                p,
                Install.run(p, repo, Install.Options.normal()),
                key,
                spec,
                "not installed",
                0
        );
        refuseProjectScope(e);
        Log.debug("running " + e.id() + " " + describe(e.pkg()));
        e.downloadNative(NativeExtensions.standard());
        return e;
    }

    private static void refuseProjectScope(InstalledExtension e) {
        if (e.descriptor().scope() != Manifest.ExtensionScope.PROJECT) return;
        String name = KnownExtensions.ALL.stream()
                .filter(k -> k.dependency().equals(e.key().toString()))
                .map(KnownExtensions.Known::name)
                .findFirst()
                .orElse(e.key().toString());
        boolean installed = Files.isDirectory(InstalledExtension.globalRoot().resolve(e.id()));
        throw new JpmException(e.id()
                + " only works in a project that declares it (its scope is \"project\"), not globally or with `jpm x`")
                .withHint("add it to the project with `jpm add " + name
                        + "`" + (installed ? "; `jpm remove -g " + e.id() + "` removes the global one" : ""));
    }

    private static void build(InstalledExtension e) {
        List<List<String>> runs = new ArrayList<>();
        for (Manifest.ExtensionCommand c : e.descriptor().commands()) runs.add(c.run());
        runs.addAll(e.descriptor().after().values());
        if (!e.descriptor().resolve().isEmpty()) runs.add(e.descriptor().resolve());
        for (List<String> r : runs) {
            if (r.getFirst().startsWith("java:")) {
                e.launch(r, List.of());
                return;
            }
        }
    }

    private static String label(Path dir) {
        return InstalledExtension.globalRoot().relativize(dir).toString().replace('\\', '/');
    }

    static int update(Path cwd, List<String> names, boolean latest) {
        List<Path> dirs = selected(names);
        if (dirs.isEmpty()) return 0;
        MavenRepo repo = refreshing(List.of());
        available(repo, dirs, false);
        for (Path dir : dirs) {
            String name = label(dir);
            Manifest m = Manifest.load(dir);
            if (m.dependencies.size() != 1) {
                Log.warn("skipping " + dir + ": it is not a global extension made by `jpm add -g`");
                continue;
            }
            Manifest.Dependency d = m.dependencies.getFirst();
            Lockfile lock = Lockfile.read(dir.resolve(Manifest.LOCK));
            Graph.Pkg before = lock == null ? null : lock.graph.get(d.key().toString());
            String spec = d.spec();
            boolean pinned = d.key().isGit() && spec.matches("[0-9a-f]{7,40}");
            String newest =
                    pinned ? spec : DepArgs.latestSpec(repo, d.key(), ReleaseAge.none(), ExtensionDeps.global(), spec);
            if (latest && !pinned) spec = newest;
            Graph.Pkg after = install(cwd, d.key(), spec, repo).pkg();
            boolean changed = before == null
                    || !Objects.equals(before.version, after.version)
                    || !Objects.equals(before.commit, after.commit);
            if (changed) {
                Log.step(
                        "Updated",
                        name + " " + (before == null ? "" : describe(before) + " -> ") + describe(after)
                                + (spec.equals(d.spec()) ? "" : Log.dim(" (" + d.spec() + " -> " + spec + ")"))
                );
            } else {
                Log.step(
                        "Up to date",
                        name + " " + describe(after)
                                + (spec.equals(d.spec())
                                        ? ""
                                        : Log.dim(" (now follows " + spec + " instead of " + d.spec() + ")"))
                );
            }
            if (!latest && !pinned && !newest.equals(spec)) {
                Log.info(
                        spec.startsWith("#")
                                ? "  " + name + " has releases now (" + newest
                                        + "). Run `jpm update -g --latest " + name
                                        + "` to follow them instead of the " + spec.substring(1) + " branch."
                                : "  newer outside " + spec + ": " + newest + ". Run `jpm update -g --latest " + name
                                        + "` to move to it."
                );
            }
        }
        return 0;
    }

    static int check(List<String> names) {
        List<Path> dirs = selected(names);
        if (dirs.isEmpty()) return 0;
        MavenRepo repo = refreshing(List.of());
        Map<Path, Available> found = available(repo, dirs, true);
        int outdated = 0, newer = 0;
        for (Path dir : dirs) {
            String name = label(dir);
            Manifest m = Manifest.load(dir);
            if (m.dependencies.size() != 1) {
                Log.warn("skipping " + dir + ": it is not a global extension made by `jpm add -g`");
                continue;
            }
            Manifest.Dependency d = m.dependencies.getFirst();
            Lockfile lock = Lockfile.read(dir.resolve(Manifest.LOCK));
            Graph.Pkg before = lock == null ? null : lock.graph.get(d.key().toString());
            Available a = found.get(dir);
            String current = before == null ? "?" : describe(before);
            if (a.update() == null && a.outside() == null) continue;
            newer++;
            if (a.update() != null) outdated++;
            Log.step("Outdated", name + " " + current + (a.update() == null ? "" : " -> " + a.update()));
            if (a.outside() != null) {
                Log.info("  newer outside " + d.spec() + ": " + a.outside() + ". Run `jpm update -g --latest " + name
                        + "` to move to it.");
            }
        }
        if (newer == 0)
            Log.info(
                    names.isEmpty()
                            ? "All global extensions are up to date."
                            : String.join(", ", names) + (names.size() == 1 ? " is" : " are") + " up to date."
            );
        if (outdated > 0)
            Log.info("Run `jpm update -g` to install " + (outdated == 1 ? "the update." : "the updates."));
        return 0;
    }

    record Available(String update, String outside) {
    }

    static MavenRepo refreshing(List<String> repositories) {
        MavenRepo repo = new MavenRepo(repositories);
        repo.setRefreshMetadata(true);
        GitRepo.refresh();
        return repo;
    }

    private static Map<Path, Available> available(MavenRepo repo, List<Path> dirs, boolean required) {
        Map<Path, Manifest.Dependency> single = new LinkedHashMap<>();
        for (Path dir : dirs) {
            Manifest m = Manifest.load(dir);
            if (m.dependencies.size() == 1) single.put(dir, m.dependencies.getFirst());
        }
        return Parallel.ask("Checking", "extensions", single.keySet(), dir -> single.get(dir).key().toString(), dir -> {
            Manifest.Dependency d = single.get(dir);
            Lockfile lock = Lockfile.read(dir.resolve(Manifest.LOCK));
            try {
                return available(repo, d.key(), d.spec(), lock == null ? null : lock.graph.get(d.key().toString()));
            } catch (JpmException e) {
                if (required) throw e;
                Log.debug(e.getMessage());
                return null;
            }
        });
    }

    static Available available(MavenRepo repo, DepKey key, String spec, Graph.Pkg before) {
        return available(repo, key, spec, before, ExtensionDeps.global());
    }

    static Available available(MavenRepo repo, DepKey key, String spec, Graph.Pkg before, ExtensionDeps provided) {
        if (key.isGit() && spec.matches("[0-9a-f]{7,40}")) return new Available(null, null);
        if (key.isGit() && spec.startsWith("#")) {
            String head = GitRepo.of(key).branchHead(spec.substring(1));
            boolean behind = before == null || before.commit == null || !head.equals(before.commit);
            return new Available(behind ? head.substring(0, 7) : null, null);
        }
        List<Version> releases = new ArrayList<>();
        if (key.isGit()) {
            Set<String> tags = GitRepo.of(key).tags().keySet();
            for (String t : tags) {
                String v = Tags.version(key.module(), t, tags);
                if (v != null) releases.add(Version.of(v));
            }
        } else if (key.isMaven()) {
            releases.addAll(repo.versions(key.group(), key.artifact()));
        } else {
            String newest = DepArgs.latestSpec(repo, key, ReleaseAge.none(), provided).replaceFirst("^\\^", "");
            if (!newest.startsWith("#") && !newest.equals("*")) releases.add(Version.of(newest));
        }
        releases.removeIf(v -> v.isPreRelease() || v.isSnapshot());
        Version have = before == null || before.version == null ? null : Version.of(before.version);
        Version best = VersionSpecs.parse(spec, key.isGit()).best(releases).orElse(null);
        Version newest = releases.stream().max(Comparator.naturalOrder()).orElse(null);
        String update = best != null && (have == null || best.compareTo(have) > 0) ? best.toString() : null;
        Version reach = update != null ? best : have;
        String outside = newest != null && (reach == null || newest.compareTo(reach) > 0) ? newest.toString() : null;
        return new Available(update, outside);
    }

    private static List<Path> selected(List<String> names) {
        List<Path> dirs = InstalledExtension.globalDirs();
        List<Path> wanted = new ArrayList<>();
        for (String n : names) {
            Path dir = find(dirs, n);
            if (dir == null)
                throw new JpmException(
                        "No global extension named " + n + ". Install it with `jpm add -g <dependency>`."
                );
            if (!wanted.contains(dir)) wanted.add(dir);
        }
        if (dirs.isEmpty()) Log.info("No global extensions are installed. Install one with `jpm add -g <dependency>`.");
        return names.isEmpty() ? dirs : wanted;
    }

    private static Path find(List<Path> dirs, String n) {
        String key = n.contains(":") ? DepArgs.parse(KnownExtensions.expand(n)).key().toString() : null;
        for (Path dir : dirs) {
            String id = label(dir);
            if (n.equals(id) || n.equals(dir.getFileName().toString()) || n.equals("jpm-" + dir.getFileName()))
                return dir;
            try {
                Manifest m = Manifest.load(dir);
                if (m.dependencies.size() == 1) {
                    DepKey k = m.dependencies.getFirst().key();
                    if (k.toString().equals(key)
                            || k.toString().equals(KnownExtensions.expand(n))
                            || k.mavenArtifact().equals(n))
                        return dir;
                }
            } catch (JpmException e) {
                Log.debug("skipping " + dir + ": " + e.getMessage());
            }
        }
        return null;
    }

    static int remove(List<String> args) {
        List<Path> dirs = InstalledExtension.globalDirs();
        for (String a : args) {
            Path dir = find(dirs, a);
            if (dir == null) throw new JpmException("No global extension named " + a);
            Fs.deleteTree(dir);
            Log.step("Removed", label(dir));
        }
        return 0;
    }
}
