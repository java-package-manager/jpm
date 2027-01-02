package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.git.GitRepo;
import dev.jpm.maven.MavenRepo;
import dev.jpm.signing.Signatures;
import dev.jpm.util.Checksums;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.util.Parallel;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Brings {@code project.lock} and the package cache up to date.
 */
public final class Install {
    private Install() {
    }

    /**
     * How to install: frozen (fail when the lockfile is out of date), update everything, update some packages, quiet.
     */
    public record Options(
            boolean frozen,
            boolean updateAll,
            Set<String> update,
            boolean quiet,
            boolean updateExtensions
    ) {
        /**
         * Options that leave the extensions' own packages as locked unless {@code updateAll}.
         */
        public Options(boolean frozen, boolean updateAll, Set<String> update, boolean quiet) {
            this(frozen, updateAll, update, quiet, false);
        }

        /**
         * Use the lockfile when it is up to date, and say nothing when nothing changes.
         */
        public static Options normal() {
            return new Options(false, false, Set.of(), true);
        }
    }

    /**
     * One package that {@link #update} added, moved or removed: {@code before} is null when it was added, {@code after}
     * when it was removed. {@code where} names the graph outside the project's own: a key of
     * {@link Graph#sections()}, else null.
     */
    public record Change(String id, String before, String after, String where) {
    }

    /**
     * Brings {@code project.lock} up to date (resolving when it is not) and downloads every package; returns the graph.
     */
    public static Graph run(Project project, MavenRepo repo, Options o) {
        return install(project, repo, o, null);
    }

    /**
     * Like {@link #run}, but says nothing about the packages that changed: returns them, for the caller to report
     * once at the end.
     */
    public static List<Change> update(Project project, MavenRepo repo, Options o) {
        List<Change> changes = new ArrayList<>();
        install(project, repo, o, changes);
        return changes;
    }

    /**
     * What a project's extensions provide: those it declares, as locked in {@code graph}, downloaded and checked before
     * they run, and the global ones for the rest.
     */
    public static ExtensionDeps provided(Project project, Graph graph, MavenRepo repo) {
        return provided(project, (d, own) -> graph.extensions.get(d.name()), repo, false);
    }

    /**
     * Like {@link #provided(Project, Graph, MavenRepo)}, for a project that is not installed yet: an extension is
     * resolved when it is asked for, in its locked version where the manifest still allows that.
     */
    public static ExtensionDeps provided(Project project, MavenRepo repo) {
        Lockfile lock = Lockfile.read(project.lockFile());
        if (lock != null && !project.root.declaredExtensions.isEmpty()) useLock(lock.graph, repo);
        Graph prev = lock == null ? null : lock.graph;
        return provided(project, (d, own) -> extension(project, d, own, prev, Options.normal()), repo, false);
    }

    /**
     * An extension is fetched, and resolved by {@code graphs}, with a {@link MavenRepo} of its own, so that the
     * repositories its manifest names are not searched for the project's packages.
     */
    private static ExtensionDeps provided(
            Project project,
            BiFunction<Manifest.ExtensionDecl, MavenRepo, Graph> graphs,
            MavenRepo repo,
            boolean remembered
    ) {
        Map<String, MavenRepo> repos = new HashMap<>();
        Function<Manifest.ExtensionDecl, MavenRepo> own = d -> repos.computeIfAbsent(
                d.name(),
                n -> repo.apart(project.root.repositories)
        );
        return ExtensionDeps.of(project, d -> graphs.apply(d, own.apply(d)), (d, g) -> {
            fetchCommits(List.of(g));
            fetch(g, own.apply(d), ExtensionDeps.global(), remembered);
            Signatures.check(project.root.trustedKeys, g, own.apply(d));
        });
    }

    private static Graph extension(Project project, Manifest.ExtensionDecl d, MavenRepo repo, Graph prev, Options o) {
        Graph before = prev == null ? null : prev.extensions.get(d.name());
        return new Resolver(
                Extensions.project(project, d),
                repo,
                before,
                o.update(),
                o.updateAll() || o.updateExtensions()
        )
                .resolve();
    }

    /**
     * Has the {@code ext:} dependencies that the modules declare made several at a time, in the versions the resolver
     * asks for.
     */
    private static void provideAhead(Project project, Graph prev, Options o, ExtensionDeps provided) {
        for (Project.Module m : project.modules) {
            Graph before =
                    prev == null ? null : project.isolatedModules().contains(m) ? prev.isolated.get(m.name()) : prev;
            for (Manifest.Dependency d : ResolveInputs.effectiveDeps(m)) {
                if (!d.key().isExtension()) continue;
                String id = ResolveInputs.idOf(d.key());
                Graph.Pkg locked = before == null || o.updateAll() || o.update().contains(id) ? null : before.get(id);
                provided.start(d.key(), locked == null ? d.spec() : locked.version);
            }
        }
    }

    private static Graph install(Project project, MavenRepo repo, Options o, List<Change> changes) {
        Path lockPath = project.lockFile();
        Lockfile lock = Lockfile.read(lockPath);
        String inputs = ResolveInputs.inputs(project);
        Set<String> update = new TreeSet<>(o.update());
        boolean updateJpm = update.remove(JpmVersion.ID);
        String jpmBefore = lock == null ? null : lock.jpm;
        String jpm = jpm(project, repo, jpmBefore, o, updateJpm || o.updateAll());
        boolean fresh = lock != null
                && inputs.equals(lock.inputs)
                && !o.updateAll()
                && update.isEmpty()
                && !o.updateExtensions();
        if (lock != null) useLock(lock.graph, repo);
        boolean remembered = fresh && o.quiet() && !o.frozen();
        Graph graph;
        ExtensionDeps provided;
        if (fresh) {
            graph = lock.graph;
            ResolveInputs.addLocal(graph, project);
            for (Project.Module m : project.isolatedModules()) {
                Graph iso = graph.isolated.get(m.name());
                if (iso == null) {
                    throw new JpmException(Manifest.LOCK + " has no section for the isolated module " + m.name())
                            .withHint("delete it and run `jpm install`");
                }
                ResolveInputs.addLocal(iso, project.isolatedView(m));
            }
            Set<String> targets = ResolveInputs.targets(project);
            graph.targets.keySet().retainAll(targets);
            for (String t : targets) {
                Graph own = graph.targets.get(t);
                if (own == null)
                    throw new JpmException(
                            Manifest.LOCK + " has no section for the target " + t + ". Run `jpm install`."
                    );
                ResolveInputs.addLocal(own, project, t);
            }
            graph.isolated.keySet().retainAll(project.isolatedModules().stream().map(Project.Module::name).toList());
            graph.ownDev.keySet().retainAll(project.sharedModules().stream().map(Project.Module::name).toList());
            for (Manifest.ExtensionDecl d : project.root.declaredExtensions) {
                Graph ext = graph.extensions.get(d.name());
                if (ext == null)
                    throw new JpmException(Manifest.LOCK + " has no section for the extension " + d.name())
                            .withHint("delete it and run `jpm install`");
                ResolveInputs.addLocal(ext, Extensions.project(project, d));
            }
            provided = provided(project, (d, own) -> lock.graph.extensions.get(d.name()), repo, remembered);
        } else {
            if (o.frozen() && lock != null && lock.conflicted) {
                throw new JpmException(Manifest.LOCK + " has merge conflicts and --frozen was given")
                        .withHint("run `jpm install`, which resolves them, and commit " + Manifest.LOCK);
            }
            if (o.frozen()) {
                throw new JpmException(
                        lock == null
                                ? Manifest.LOCK + " is missing and --frozen was given"
                                : Manifest.LOCK + " is out of date with " + Manifest.FILE + " and --frozen was given"
                )
                        .withHint("run `jpm install` and commit " + Manifest.LOCK);
            }
            if (lock != null && lock.conflicted)
                Log.step("Merging", Manifest.LOCK + ": it has merge conflicts, so both sides are resolved again");
            else if (!o.quiet() || lock == null || !inputs.equals(lock.inputs)) announce(lock, o);
            Graph prev = lock == null ? null : lock.graph;
            Graph early = new Graph();
            provided = provided(
                    project,
                    (d, own) -> early.extensions.computeIfAbsent(d.name(), n -> extension(project, d, own, prev, o)),
                    repo,
                    false
            );
            graph = resolve(project, repo, prev, o, provided);
            for (Manifest.ExtensionDecl d : project.root.declaredExtensions) {
                graph.extensions.put(
                        d.name(),
                        early.extensions.containsKey(d.name())
                                ? extension(project, d, repo, early, Options.normal())
                                : extension(project, d, repo, prev, o)
                );
            }
        }
        Map<String, Graph> sections = graph.sections();
        Map<String, Graph> locked = lock == null ? Map.of() : lock.graph.sections();
        fetchCommits(graph.withSections());
        fetchAll(graph, repo, provided, remembered);
        Checksums.open().save();
        origins(graph, lock == null ? null : lock.graph, repo);
        sections.forEach((name, g) -> origins(g, locked.get(name), repo));
        if (!fresh) {
            Predicate<String> again = id -> o.updateAll() || o.update().contains(id);
            BuildTools.lock(graph, lock == null ? null : lock.graph, repo, provided, again);
            sections.forEach((name, g) -> {
                if (!graph.extensions.containsValue(g)) BuildTools.lock(g, locked.get(name), repo, provided, again);
            });
            Checksums.open().save();
        }
        for (Graph g : graph.withSections()) Signatures.check(project.root.trustedKeys, g, repo);
        Lockfile out = new Lockfile(inputs, graph, jpm);
        if (!fresh || !Objects.equals(jpm, jpmBefore)) {
            out.write(lockPath);
            if (jpm != null && !jpm.equals(jpmBefore)) {
                if (changes != null) changes.add(new Change(JpmVersion.ID, jpmBefore, jpm, null));
                else Log.step("Locked", "jpm " + jpm + Log.dim(" (\"jpm\": \"" + project.root.jpmVersion + "\")"));
            }
            if (!fresh && changes != null) {
                changes.addAll(diff(lock == null ? null : lock.graph, graph, null));
                sections.forEach((name, g) -> changes.addAll(diff(locked.get(name), g, name)));
            } else if (!fresh) {
                report(lock == null ? null : lock.graph, graph);
                sections.forEach((name, g) -> {
                    Log.info(Log.dim("  " + name + ":"));
                    report(locked.get(name), g);
                });
            }
        }
        return graph;
    }

    private static Graph resolve(Project project, MavenRepo repo, Graph prev, Options o, ExtensionDeps provided) {
        try {
            provideAhead(project, prev, o, provided);
            Graph graph = resolveShared(project, repo, prev, o, provided);
            for (Project.Module m : project.isolatedModules()) {
                Graph before = prev == null ? null : prev.isolated.get(m.name());
                graph.isolated.put(
                        m.name(),
                        new Resolver(project.isolatedView(m), repo, before, o.update(), o.updateAll())
                                .with(provided)
                                .resolve()
                );
            }
            for (String t : ResolveInputs.targets(project)) {
                Graph before = prev == null ? null : prev.targets.get(t);
                graph.targets.put(
                        t,
                        Resolver.forTarget(project, t, repo, before, o.update(), o.updateAll())
                                .with(provided)
                                .resolve()
                );
            }
            return graph;
        } catch (RuntimeException e) {
            provided.stop();
            throw e;
        }
    }

    private static void fetchAll(Graph graph, MavenRepo repo, ExtensionDeps provided, boolean remembered) {
        try {
            for (Graph g : graph.withSections()) {
                if (graph.extensions.containsValue(g)) continue;
                for (Graph.Pkg p : g.pkgs.values())
                    if (p.kind == Graph.Kind.EXTENSION) provided.start(DepKey.parse(p.id), p.version);
            }
            for (Graph g : graph.withSections())
                fetch(g, repo, graph.extensions.containsValue(g) ? ExtensionDeps.global() : provided, remembered);
        } catch (RuntimeException e) {
            provided.stop();
            throw e;
        }
    }

    private static String jpm(Project project, MavenRepo repo, String locked, Options o, boolean update) {
        String spec = project.root.jpmVersion;
        if (spec == null || JpmVersion.exact(spec) != null) return null;
        if (!update && JpmVersion.allows(spec, locked)) return locked;
        if (o.frozen()) {
            throw new JpmException(Manifest.LOCK + " pins no version for \"jpm\": \"" + spec + "\" in " + Manifest.FILE
                    + " and --frozen was given")
                    .withHint("run `jpm install` and commit " + Manifest.LOCK);
        }
        return JpmVersion.newest(spec, ReleaseAge.of(project.root, repo));
    }

    private static void announce(Lockfile lock, Options o) {
        if (o.updateExtensions()) Log.step("Updating", "extensions");
        else if (!o.update().isEmpty()) Log.step("Updating", String.join(", ", o.update()));
        else Log.step("Resolving", lock == null || o.updateAll() ? "dependencies" : "changed dependencies");
    }

    /**
     * The graph of the modules that are not isolated. When no version of a package satisfies every module, the modules
     * whose dev dependencies (not {@code "api"}) ask for it resolve those on their own, in {@link Graph#ownDev}, and the
     * rest is resolved again without them; a conflict no such module is part of fails.
     */
    private static Graph resolveShared(Project project, MavenRepo repo, Graph prev, Options o, ExtensionDeps provided) {
        Map<String, Set<String>> own = new TreeMap<>();
        Map<String, Resolver.Conflict> conflicts = new TreeMap<>();
        Graph graph;
        while (true) {
            try {
                graph = new Resolver(project, repo, prev, o.update(), o.updateAll(), own)
                        .with(provided)
                        .resolve();
                break;
            } catch (Resolver.Conflict c) {
                boolean more = false;
                for (Map.Entry<String, Set<String>> e : c.splittable().entrySet()) {
                    more |= own.computeIfAbsent(e.getKey(), k -> new TreeSet<>()).addAll(e.getValue());
                }
                if (!more) throw c.explained();
                conflicts.putIfAbsent(c.id, c);
                Log.debug("the modules " + c.splittable().keySet() + " resolve " + c.id
                        + " on their own: the versions they ask for conflict");
            }
        }
        Set<String> shipped = new TreeSet<>();
        for (Project.Module m : project.sharedModules()) {
            shipped.addAll(graph.closure(ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME), Graph.Walk.RUNTIME));
        }
        for (Resolver.Conflict c : conflicts.values()) {
            if (shipped.contains(c.id)) {
                throw c.withHint(c.id
                        + " is a runtime dependency in this workspace, so every module compiles against the"
                        + " version that runs; a module can have a version of its own only of a package that no module "
                        + "ships");
            }
        }
        for (Map.Entry<String, Set<String>> e : own.entrySet()) {
            Graph before = new Graph();
            before.pkgs.putAll(graph.pkgs);
            Graph earlier = prev == null ? null : prev.ownDev.get(e.getKey());
            if (earlier != null) before.pkgs.putAll(earlier.pkgs);
            graph.ownDev.put(
                    e.getKey(),
                    Resolver.ownDev(
                            project,
                            project.module(e.getKey()),
                            e.getValue(),
                            repo,
                            before,
                            o.update(),
                            o.updateAll()
                    )
                            .with(provided)
                            .resolve()
            );
        }
        return graph;
    }

    /**
     * The jars of {@code roots}, resolved in a graph of their own (so they never change a project's versions) and
     * downloaded: each root's runtime closure, in resolution order. For tools that run apart from a project's
     * classpath: script dependencies and the {@code dependencies/resolve} request of the protocol.
     */
    public static List<Path> classpath(List<Resolver.Root> roots, MavenRepo repo) {
        if (roots.isEmpty()) return List.of();
        Graph g = new Resolver(roots, repo, null).resolve();
        fetch(g, repo);
        List<Graph.Edge> edges = roots.stream()
                .map(r -> new Graph.Edge(ResolveInputs.idOf(r.key()), false, Set.of()))
                .toList();
        List<Path> out = new ArrayList<>();
        for (String id : g.closure(edges, Graph.Walk.RUNTIME)) {
            Graph.Pkg p = g.get(id);
            if (p != null && p.kind == Graph.Kind.MAVEN && p.hasJar) {
                out.add(repo.require(p.group(), p.name(), p.version, p.classifier(), p.type));
            }
        }
        return out;
    }

    /**
     * Tells {@code repo} where the packages of the project's lockfile come from, before anything is resolved.
     */
    public static void useLock(Project project, MavenRepo repo) {
        Lockfile lock = Lockfile.read(project.lockFile());
        if (lock != null) useLock(lock.graph, repo);
    }

    private static void useLock(Graph lock, MavenRepo repo) {
        List<Graph> all = new ArrayList<>(lock.withSections());
        int own = all.size();
        for (int i = 0; i < all.size(); i++) all.addAll(all.get(i).tools.values());
        for (int i = 0; i < all.size(); i++) {
            for (Graph.Pkg p : all.get(i).pkgs.values()) {
                if (p.kind != Graph.Kind.MAVEN) continue;
                if (i < own && p.repository != null) repo.prefer(p.group(), p.name(), p.repository);
                repo.prefer(p.group(), p.name(), p.version, p.repository);
                if (p.hasJar) repo.pin(p.group(), p.name(), p.version, p.classifier(), p.type, p.sha256);
                repo.pin(p.group(), p.name(), p.version, null, "pom", p.pomSha256);
            }
        }
    }

    /**
     * Records where each Maven package's files come from, for {@code project.lock}: the first of the project's
     * repositories that serves its jar (or its POM), else what the lock said for the same version.
     */
    static void origins(Graph graph, Graph locked, MavenRepo repo) {
        String first = repo.repositories().getFirst();
        for (Graph.Pkg p : graph.pkgs.values()) {
            if (p.kind != Graph.Kind.MAVEN) continue;
            if (!p.hasJar) repo.fetch(p.group(), p.name(), p.version, null, "pom");
            String from = repo.servedBy(p.group(), p.name(), p.version, p.classifier(), p.hasJar ? p.type : "pom");
            if (from == null && p.hasJar) from = repo.servedBy(p.group(), p.name(), p.version, null, "pom");
            Graph.Pkg before = locked == null ? null : locked.pkgs.get(p.id);
            if (from == null && before != null && before.version.equals(p.version)) {
                p.repository = before.repository;
                p.originKnown = before.repository != null || before.originKnown;
                continue;
            }
            p.originKnown = from != null;
            p.repository = from == null || from.equals(first) ? null : from;
        }
    }

    /**
     * Fetches the commits of the Git packages that are not cached yet, several at a time.
     */
    private static void fetchCommits(List<Graph> graphs) {
        Map<GitRepo, String> commits = new LinkedHashMap<>();
        for (Graph graph : graphs)
            for (Graph.Pkg p : graph.pkgs.values()) {
                if (p.kind != Graph.Kind.GIT || p.commit == null) continue;
                GitRepo git = GitRepo.of(DepKey.parse(p.id));
                if (!git.seemsCached(p.commit)) commits.putIfAbsent(git, p.commit);
            }
        if (commits.size() < 2) return;
        Parallel.ask("Fetching", "repositories", commits.entrySet(), e -> e.getKey().key().toString(), e -> {
            e.getKey().ensureCommit(e.getValue());
            return true;
        });
    }

    /**
     * Adds the repositories that the Git packages of a graph declare: their own dependencies may only be there.
     */
    static void addRepositories(Graph graph, MavenRepo repo) {
        for (Graph.Pkg p : graph.pkgs.values()) {
            if (p.kind != Graph.Kind.GIT || p.commit == null) continue;
            GitModule mod = GitModule.locate(DepKey.parse(p.id), p.commit);
            repo.addRepositories(mod.root().repositories);
            repo.addRepositories(mod.manifest().repositories);
        }
    }

    /**
     * Downloads Maven jars in parallel, recording or verifying their checksums; {@code ext:} dependencies come from
     * global extensions.
     */
    public static void fetch(Graph graph, MavenRepo repo) {
        fetch(graph, repo, ExtensionDeps.global());
    }

    /**
     * Like {@link #fetch(Graph, MavenRepo)}, with {@code ext:} dependencies from {@code provided}.
     */
    public static void fetch(Graph graph, MavenRepo repo, ExtensionDeps provided) {
        fetch(graph, repo, provided, false);
    }

    private static void fetch(Graph graph, MavenRepo repo, ExtensionDeps provided, boolean remembered) {
        Checksums checksums = Checksums.open();
        List<Graph.Pkg> todo = new ArrayList<>();
        addRepositories(graph, repo);
        for (Graph.Pkg p : graph.pkgs.values()) {
            if (p.kind == Graph.Kind.MAVEN && p.hasJar) todo.add(p);
            if (p.kind == Graph.Kind.GRADLE) {
                GradleDist.Installed g = GradleDist.require(p.version, p.sha256);
                p.sha256 = g.sha256();
                p.artifact = g.home();
            }
            if (p.kind == Graph.Kind.EXTENSION) {
                ExtensionDeps.Result r = provided.resolve(DepKey.parse(p.id), p.version);
                String sha = r.sha256(remembered ? checksums::of : Hash::cached);
                if (p.sha256 != null && !p.sha256.equals(sha)) {
                    throw new JpmException("Checksum mismatch for " + p.id + " " + p.version
                            + " (from the extension " + DepKey.parse(p.id).group() + "):\n  locked:   " + p.sha256
                            + "\n  provided: " + sha)
                            .withHint("if another version of the extension made it when it was locked, `jpm update "
                                    + p.id + "` locks what this one makes");
                }
                p.sha256 = sha;
                p.provided = r;
            }
        }
        if (todo.isEmpty()) return;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(8, todo.size()));
        try (Log.Progress progress = Log.progress("Downloading", "packages", todo.size())) {
            List<Future<?>> fs = new ArrayList<>();
            for (Graph.Pkg p : todo) {
                fs.add(pool.submit(() -> {
                    Path jar = repo.local(p.group(), p.name(), p.version, p.classifier(), p.type);
                    boolean had = jar.toFile().exists();
                    jar = repo.require(p.group(), p.name(), p.version, p.classifier(), p.type);
                    if (!had) Log.debug("downloaded " + p);
                    String sha = remembered ? checksums.of(jar) : Hash.cached(jar);
                    if (p.sha256 != null && !p.sha256.equals(sha)) {
                        throw new JpmException("Checksum mismatch for " + p.id + " " + p.version
                                + ":\n  locked:   " + p.sha256 + "\n  download: " + sha)
                                .withHint("delete " + jar
                                        + " and try again; if it stays, the repository serves another file than the "
                                        + "one that was locked");
                    }
                    p.sha256 = sha;
                    p.artifact = jar;
                    progress.advance(p.id + " " + p.version);
                    return null;
                }));
            }
            for (Future<?> f : fs) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof RuntimeException re) throw re;
                    throw new JpmException("Download failed: " + e.getCause(), e.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new JpmException("Interrupted");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<Change> diff(Graph before, Graph after, String where) {
        List<Change> out = new ArrayList<>();
        for (Graph.Pkg p : after.pkgs.values()) {
            if (p.kind == Graph.Kind.LOCAL) continue;
            Graph.Pkg b = before == null ? null : before.get(p.id);
            if (b == null) {
                out.add(new Change(p.id, null, p.version, where));
            } else if (!b.version.equals(p.version)) {
                out.add(new Change(p.id, b.version, p.version, where));
            } else if (p.commit != null && !p.commit.equals(b.commit)) {
                out.add(new Change(p.id, withCommit(b), withCommit(p), where));
            }
        }
        if (before != null) {
            for (Graph.Pkg b : before.pkgs.values()) {
                if (b.kind != Graph.Kind.LOCAL && after.get(b.id) == null)
                    out.add(new Change(b.id, b.version, null, where));
            }
        }
        return out;
    }

    private static String withCommit(Graph.Pkg p) {
        return p.commit == null
                ? p.version
                : p.version + " (" + p.commit.substring(0, Math.min(7, p.commit.length())) + ")";
    }

    private static void report(Graph before, Graph after) {
        int added = 0, changed = 0, removed = 0;
        for (Change c : diff(before, after, null)) {
            if (c.before() == null) {
                added++;
                Log.info("  " + Log.bold("+") + " " + c.id() + " " + c.after());
            } else if (c.after() == null) {
                removed++;
                Log.info("  " + Log.bold("-") + " " + c.id() + " " + c.before());
            } else {
                changed++;
                Log.info("  " + Log.bold("~") + " " + c.id() + " " + c.before() + " -> " + c.after());
            }
        }
        long total = after.pkgs.values().stream()
                .filter(p -> p.kind != Graph.Kind.LOCAL)
                .count();
        Log.step(
                "Locked",
                total + " package" + (total == 1 ? "" : "s")
                        + (added + changed + removed > 0
                                ? " (" + added + " added, " + changed + " changed, " + removed + " removed)"
                                : "")
        );
    }
}
