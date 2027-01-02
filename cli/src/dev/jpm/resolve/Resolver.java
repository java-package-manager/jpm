package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.maven.GradleMetadata;
import dev.jpm.maven.KotlinVariant;
import dev.jpm.maven.MavenRepo;
import dev.jpm.maven.Pom;
import dev.jpm.maven.Profiles;
import dev.jpm.resolve.impl.GitVersions;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;
import dev.jpm.version.VersionSpec;
import dev.jpm.version.VersionSpecs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Resolves the dependencies of a project into a {@link Graph}.
 *
 * <p>Git and Maven packages live in one graph and conflicts are settled the same way for both: every
 * hard constraint (a version declared in a manifest, or a range anywhere) must hold, and among the
 * versions that satisfy them the highest one wins. Plain versions in POMs are soft requirements.
 * Locked versions are kept when they still satisfy the constraints, so re-resolving after a manifest
 * edit does not move unrelated packages.
 */
public final class Resolver {
    /**
     * One request for a package: its spec, whether it is a requirement (not a preference), whether the project asks for it directly, and who asks.
     */
    public record Request(String spec, boolean hard, boolean direct, String from) {
    }

    /**
     * The version chosen for a package, with its commit and tag for Git packages.
     */
    public record Selected(String version, String commit, String tag, String ref) {
        /**
         * A choice that no branch or commit of the project asked for.
         */
        public Selected(String version, String commit, String tag) {
            this(version, commit, tag, null);
        }

        /**
         * This choice, made for the branch or commit {@code ref}.
         */
        public Selected withRef(String ref) {
            return new Selected(version, commit, tag, ref);
        }
    }

    private record EdgeReq(
            String target,
            Graph.Kind kind,
            String spec,
            boolean runtimeOnly,
            Set<String> exclusions,
            boolean compileOnly
    ) {
        EdgeReq(String target, Graph.Kind kind, String spec, boolean runtimeOnly, Set<String> exclusions) {
            this(target, kind, spec, runtimeOnly, exclusions, false);
        }
    }

    private record Expanded(List<EdgeReq> edges, boolean hasJar, Boolean isPublic, String type) {
        Expanded(List<EdgeReq> edges, boolean hasJar, Boolean isPublic) {
            this(edges, hasJar, isPublic, "jar");
        }
    }

    /**
     * A top-level requirement: a dependency declared by {@code from}.
     */
    public record Root(String from, DepKey key, String spec, Set<String> exclusions) {
        public Root(String from, DepKey key, String spec) {
            this(from, key, spec, Set.of());
        }
    }

    /**
     * No version satisfies every request for {@link #id}; {@link #splittable} names the workspace modules whose own
     * dev dependencies ask for it, with those dependencies, which the modules could resolve on their own.
     */
    public static final class Conflict extends JpmException {
        public final String id;
        private final List<Request> reqs;
        private Map<String, Set<String>> splittable = Map.of();

        Conflict(String id, List<Request> reqs, String message) {
            super(message);
            this.id = id;
            this.reqs = List.copyOf(reqs);
        }

        /**
         * The dev dependencies (not {@code "api"}) that lead to {@link #id}, as package ids by module name.
         */
        public Map<String, Set<String>> splittable() {
            return splittable;
        }

        /**
         * The failure to report when no module can take its own versions: with a hint when modules disagree.
         */
        public JpmException explained() {
            Set<String> modules = new TreeSet<>();
            for (Request r : reqs)
                if (r.from.startsWith("workspace:")) modules.add(r.from);
            if (modules.size() < 2) return this;
            return withHint(
                    "modules of a workspace share one version of each package; only a dev dependency that is not"
                            + " \"api\" can have a version of its own in a module"
            );
        }
    }

    private final Project project;
    private final List<Root> roots;
    private final Map<String, Set<String>> devRoots = new HashMap<>();
    private final boolean addLocal;
    private final MavenRepo repo;
    private final Pom.Loader poms;
    private final Graph previous;
    private final Set<String> unlocked;
    private final boolean unlockAll;
    private final Map<String, Graph.Kind> kinds = new HashMap<>();
    private final Map<String, Expanded> expandMemo = new HashMap<>();
    private final Map<String, Future<?>> ahead = new HashMap<>();
    private ExecutorService pool;
    private final GitVersions gitVersions;
    private final ReleaseAge age;
    private final String target;
    private ExtensionDeps provided = ExtensionDeps.global();

    /**
     * A resolver for a project. Packages of {@code previous} keep their versions unless they are in {@code unlocked} or {@code unlockAll} is true.
     */
    public Resolver(Project project, MavenRepo repo, Graph previous, Set<String> unlocked, boolean unlockAll) {
        this(project, repo, previous, unlocked, unlockAll, Map.of());
    }

    /**
     * A resolver for a project whose modules resolve the dev dependencies {@code ownDev} names for them (package ids
     * by module name) on their own ({@link #ownDev}), so these are left out here.
     */
    public Resolver(
            Project project,
            MavenRepo repo,
            Graph previous,
            Set<String> unlocked,
            boolean unlockAll,
            Map<String, Set<String>> ownDev
    ) {
        this(project, repo, previous, unlocked, unlockAll, true, null);
        for (Project.Module m : project.sharedModules()) {
            for (Manifest.Dependency d : ResolveInputs.effectiveDeps(m)) {
                if (d.key().isWorkspace()) continue;
                if (splittable(d) && ownDev.getOrDefault(m.name(), Set.of()).contains(ResolveInputs.idOf(d.key())))
                    continue;
                ResolveInputs.validateSpec(m.manifest, d);
                roots.add(new Root(m.id(), d.key(), d.spec(), d.exclusions()));
                if (project.root.isWorkspaceRoot() && splittable(d)) {
                    devRoots.computeIfAbsent(m.id(), k -> new HashSet<>()).add(ResolveInputs.idOf(d.key()));
                }
            }
        }
        for (Map.Entry<String, Manifest> e : ResolveInputs.patchManifests(project).entrySet()) {
            for (Manifest.PatchOptions o : e.getValue().patchOptions.values()) {
                for (Manifest.Dependency d : o.dependencies()) {
                    ResolveInputs.validateSpec(e.getValue(), d);
                    roots.add(new Root(e.getKey(), d.key(), d.spec(), d.exclusions()));
                }
            }
        }
    }

    /**
     * The resolver for the dev dependencies {@code ids} that a workspace module resolves on its own, because another
     * module asks for a version of the same package that they rule out. {@code previous} is best the project's graph
     * with the module's earlier own versions laid over it, so the module keeps the shared versions wherever it can.
     */
    public static Resolver ownDev(
            Project project,
            Project.Module m,
            Set<String> ids,
            MavenRepo repo,
            Graph previous,
            Set<String> unlocked,
            boolean unlockAll
    ) {
        Resolver r = new Resolver(project, repo, previous, unlocked, unlockAll, false, null);
        for (Manifest.Dependency d : ResolveInputs.effectiveDeps(m)) {
            if (!splittable(d) || !ids.contains(ResolveInputs.idOf(d.key()))) continue;
            ResolveInputs.validateSpec(m.manifest, d);
            r.roots.add(new Root(m.id(), d.key(), d.spec(), d.exclusions()));
        }
        return r;
    }

    /**
     * The resolver for a Kotlin target other than the JVM: what the modules built for it use there, in one graph, each
     * library in its variant for the target.
     */
    public static Resolver forTarget(
            Project project,
            String target,
            MavenRepo repo,
            Graph previous,
            Set<String> unlocked,
            boolean unlockAll
    ) {
        Resolver r = new Resolver(project, repo, previous, unlocked, unlockAll, true, target);
        for (Project.Module m : project.sharedModules()) {
            List<Manifest.Dependency> deps = new ArrayList<>(ResolveInputs.targetDeps(m, target));
            deps.addAll(ResolveInputs.targetTestDeps(m, target));
            for (Manifest.Dependency d : deps) {
                if (d.key().isWorkspace()) continue;
                ResolveInputs.validateSpec(m.manifest, d);
                r.roots.add(new Root(m.id(), d.key(), d.spec(), d.exclusions()));
            }
        }
        return r;
    }

    private Resolver(
            Project project,
            MavenRepo repo,
            Graph previous,
            Set<String> unlocked,
            boolean unlockAll,
            boolean addLocal,
            String target
    ) {
        this.project = project;
        this.roots = new ArrayList<>();
        this.addLocal = addLocal;
        this.repo = repo;
        this.target = target;
        this.poms = new Pom.Loader(repo, Profiles.Context.forJava(project.root.java));
        this.previous = previous;
        this.age = ReleaseAge.of(project.root, repo);
        this.gitVersions = new GitVersions(previous, this::locked, age);
        this.unlocked = unlocked;
        this.unlockAll = unlockAll;
    }

    /**
     * Whether a module may resolve this dependency on its own: a Maven or Git dev dependency that is not {@code "api"},
     * so it is only on that module's compile classpath and never on another's or at run time.
     */
    public static boolean splittable(Manifest.Dependency d) {
        return d.scope() == Manifest.Scope.DEV && !d.api() && (d.key().isMaven() || d.key().isGit());
    }

    /**
     * Resolves explicit roots without a project (tools, a dependency's own build dependencies).
     */
    public Resolver(List<Root> roots, MavenRepo repo, Graph previous) {
        this.project = null;
        this.roots = roots;
        this.addLocal = false;
        this.target = null;
        this.repo = repo;
        this.poms = new Pom.Loader(repo);
        this.previous = previous;
        this.age = ReleaseAge.none();
        this.gitVersions = new GitVersions(previous, this::locked, age);
        this.unlocked = Set.of();
        this.unlockAll = false;
    }

    /**
     * This resolver, with {@code ext:} dependencies from {@code provided} instead of only from global extensions.
     */
    public Resolver with(ExtensionDeps provided) {
        this.provided = provided;
        return this;
    }

    /**
     * Resolves the whole graph.
     */
    public Graph resolve() {
        try {
            return graph();
        } finally {
            for (Future<?> f : ahead.values()) f.cancel(false);
            ahead.clear();
            if (pool != null) pool.close();
            pool = null;
        }
    }

    private Graph graph() {
        Map<String, Selected> selected = new HashMap<>();
        Map<String, List<Request>> requests = null;
        Map<String, Set<String>> visitedFrom = null;
        try (Log.Progress progress = Log.progress("Resolving", "packages", 0)) {
            for (int iteration = 0; iteration < 40; iteration++)
                try {
                    requests = new TreeMap<>();
                    visitedFrom = new LinkedHashMap<>();
                    Map<String, Selected> provisional = new HashMap<>(selected);
                    Map<String, List<Set<String>>> seen = new HashMap<>();
                    Deque<Object[]> queue = new ArrayDeque<>();

                    for (Root r : roots) {
                        String id = ResolveInputs.idOf(r.key());
                        kinds.put(id, ResolveInputs.kindOf(r.key()));
                        requests.computeIfAbsent(id, k -> new ArrayList<>())
                                .add(new Request(r.spec(), true, true, r.from()));
                        queue.add(new Object[]{id, new LinkedHashSet<>(r.exclusions())});
                    }
                    int level = 0;
                    while (!queue.isEmpty()) {
                        if (level-- == 0) {
                            level = queue.size() - 1;
                            loadAhead(queue, provisional, requests);
                        }
                        Object[] item = queue.poll();
                        String id = (String) item[0];
                        @SuppressWarnings("unchecked") Set<String> ex = (Set<String>) item[1];
                        List<Set<String>> prior = seen.computeIfAbsent(id, k -> new ArrayList<>());
                        boolean covered = false;
                        for (Set<String> s : prior)
                            if (ex.containsAll(s)) {
                                covered = true;
                                break;
                            }
                        if (covered) continue;
                        prior.add(ex);
                        visitedFrom.computeIfAbsent(id, k -> new LinkedHashSet<>());
                        progress.update(visitedFrom.size(), 0);
                        progress.item(id);
                        await(id);
                        Selected sel = provisional.get(id);
                        if (sel == null) {
                            sel = choose(id, requests.get(id));
                            provisional.put(id, sel);
                        }
                        Expanded exp = expand(id, sel);
                        for (EdgeReq e : exp.edges) {
                            if (Graph.excluded(e.target, ex)) continue;
                            kinds.putIfAbsent(e.target, e.kind);
                            boolean hard = e.kind == Graph.Kind.GIT || !VersionSpecs.isBareVersion(e.spec);
                            requests.computeIfAbsent(e.target, k -> new ArrayList<>())
                                    .add(new Request(e.spec, hard, false, id));
                            visitedFrom.computeIfAbsent(e.target, k -> new LinkedHashSet<>()).add(id);
                            Set<String> next = new LinkedHashSet<>(ex);
                            next.addAll(e.exclusions);
                            queue.add(new Object[]{e.target, next});
                        }
                    }
                    Map<String, Selected> next = new HashMap<>();
                    for (Map.Entry<String, List<Request>> e : requests.entrySet()) {
                        Selected cur = provisional.get(e.getKey());
                        Selected s = choose(e.getKey(), e.getValue());
                        next.put(e.getKey(), s);
                        Log.debug("select " + e.getKey() + " -> " + s.version
                                + (Objects.equals(cur, s) ? "" : " (was " + (cur == null ? "-" : cur.version) + ")"));
                    }
                    if (next.equals(selected)) break;
                    selected = next;
                    if (iteration == 39) Log.warn("dependency resolution did not settle; using the last result");
                } catch (Conflict c) {
                    c.splittable = splittable(c.id, requests);
                    throw c;
                }
        }

        Graph g = new Graph();
        for (String id : requests.keySet()) {
            Selected s = selected.get(id);
            Graph.Pkg p = new Graph.Pkg(id, kinds.get(id));
            p.version = s.version;
            p.commit = s.commit;
            p.ref = s.ref;
            p.tag = s.tag;
            Expanded exp = expand(id, s);
            p.hasJar = exp.hasJar;
            p.type = exp.type;
            if (p.kind == Graph.Kind.MAVEN) pinPom(p);
            for (EdgeReq e : exp.edges) {
                if (!requests.containsKey(e.target)) continue;
                p.deps.put(e.target, new Graph.Edge(e.target, e.runtimeOnly, e.exclusions, e.compileOnly));
            }
            g.put(p);
        }
        checkVisibility(g, requests);
        if (addLocal && target == null) ResolveInputs.addLocal(g, project);
        else if (addLocal) ResolveInputs.addLocal(g, project, target);
        return g;
    }

    /**
     * The modules whose own dev dependencies (not {@code "api"}) lead to {@code id}, following the requests back.
     */
    private Map<String, Set<String>> splittable(String id, Map<String, List<Request>> requests) {
        Map<String, Set<String>> out = new TreeMap<>();
        if (requests == null) return out;
        Set<String> seen = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>(List.of(id));
        while (!queue.isEmpty()) {
            String x = queue.poll();
            if (!seen.add(x)) continue;
            for (Request r : requests.getOrDefault(x, List.of())) {
                if (!r.direct) queue.add(r.from);
                else if (devRoots.getOrDefault(r.from, Set.of()).contains(x)) {
                    out.computeIfAbsent(r.from.substring("workspace:".length()), k -> new TreeSet<>()).add(x);
                }
            }
        }
        return out;
    }

    private void pinPom(Graph.Pkg p) {
        String[] ga = p.id.split(":");
        Path pom = repo.local(ga[0], ga[1], p.version, null, "pom");
        if (!Files.isRegularFile(pom)) return;
        p.pomSha256 = Hash.sha256(pom);
        Graph.Pkg before = previous == null ? null : previous.get(p.id);
        if (before != null
                && p.version.equals(before.version)
                && before.pomSha256 != null
                && !before.pomSha256.equals(p.pomSha256)) {
            throw new JpmException("Checksum mismatch for the POM of " + p.id + " " + p.version
                    + ":\n  locked:   " + before.pomSha256 + "\n  download: " + p.pomSha256)
                    .withHint("the POM the lock was made from is not the one the repository serves now;"
                            + " if the cached file is corrupt, delete " + pom + " and try again");
        }
    }

    private void checkVisibility(Graph g, Map<String, List<Request>> requests) {
        for (Graph.Pkg p : g.pkgs.values()) {
            if (p.kind != Graph.Kind.GIT) continue;
            Expanded exp = expand(p.id, new Selected(p.version, p.commit, p.tag));
            if (Boolean.TRUE.equals(exp.isPublic)) continue;
            DepKey key = DepKey.parse(p.id);
            for (Request r : requests.get(p.id)) {
                boolean sameRepo = r.from.contains(":")
                        && !r.from.startsWith("workspace:")
                        && DepKey.parse(r.from).isGit()
                        && DepKey.parse(r.from).repoKey().equals(key.repoKey());
                if (!sameRepo) {
                    throw new JpmException(p.id
                            + " is an internal module and cannot be used from outside " + key.repoKey()
                            + " (required by " + r.from + ")")
                            .withHint("depend on one of its public modules");
                }
            }
        }
    }

    private boolean locked(String id) {
        return previous != null && !unlockAll && !unlocked.contains(id) && previous.get(id) != null;
    }

    private Selected choose(String id, List<Request> reqs) {
        if (reqs == null || reqs.isEmpty()) throw new IllegalStateException("no requests for " + id);
        return switch (kinds.get(id)) {
            case GIT -> gitVersions.choose(id, reqs);
            case GRADLE -> chooseGradle(id, reqs);
            case EXTENSION -> chooseExtension(id, reqs);
            default -> chooseMaven(id, reqs);
        };
    }

    /**
     * ext:<extension>/<name>: the extension says which version a spec is; locked versions are kept while the spec is unchanged.
     */
    private Selected chooseExtension(String id, List<Request> reqs) {
        String spec = null;
        for (Request r : reqs) {
            String s = r.spec == null ? "" : r.spec.strip();
            if (spec != null && !spec.equals(s)) throw conflict(id, reqs);
            spec = s;
        }
        if (locked(id)) return new Selected(previous.get(id).version, null, null);
        return new Selected(provided.resolve(DepKey.parse(id), spec).version(), null, null);
    }

    /**
     * gradle:api names one Gradle version; every request must name the same one.
     */
    private Selected chooseGradle(String id, List<Request> reqs) {
        String version = null;
        for (Request r : reqs) {
            String v = r.spec == null ? "" : r.spec.strip();
            if (!GradleDist.validVersion(v)) {
                throw new JpmException(id + " (required by " + r.from
                        + "): the version is an exact Gradle version such as 9.8.0, not \"" + v + "\"");
            }
            if (version != null && !version.equals(v)) throw conflict(id, reqs);
            version = v;
        }
        return new Selected(version, null, null);
    }

    private Selected chooseMaven(String id, List<Request> reqs) {
        List<VersionSpec> hard = new ArrayList<>();
        List<Version> soft = new ArrayList<>();
        for (Request r : reqs) {
            if (r.spec == null || r.spec.isBlank()) continue;
            if (r.hard) {
                try {
                    hard.add(VersionSpecs.parse(r.spec));
                } catch (IllegalArgumentException e) {
                    throw new JpmException(id + " (required by " + r.from + "): " + e.getMessage());
                }
            } else {
                soft.add(Version.of(r.spec));
            }
        }
        if (hard.isEmpty() && soft.isEmpty()) {
            throw new JpmException(id + " is required by " + reqs.getFirst().from + " without a version");
        }
        Version pref = locked(id) ? Version.of(previous.get(id).version) : null;
        boolean declared = reqs.stream().anyMatch(r -> r.direct && r.spec != null && !r.spec.isBlank());
        Version maxSoft = null;
        for (Version v : declared ? List.<Version>of() : soft) {
            if (satisfies(v, hard) && (maxSoft == null || v.compareTo(maxSoft) > 0)) maxSoft = v;
        }
        if (pref != null
                && satisfies(pref, hard)
                && (maxSoft == null || pref.compareTo(maxSoft) >= 0)
                && (!hard.isEmpty() || soft.contains(pref))) {
            return new Selected(pref.toString(), null, null);
        }
        if (maxSoft != null) return new Selected(maxSoft.toString(), null, null);
        boolean allExact = hard.stream().allMatch(s -> s.exactVersion() != null);
        if (allExact) {
            Version v = hard.getFirst().exactVersion();
            if (satisfies(v, hard)) return new Selected(v.toString(), null, null);
        } else {
            String[] ga = id.split(":");
            List<Version> all = repo.versions(ga[0], ga[1]);
            VersionSpec spec = hard.size() == 1 ? hard.getFirst() : new AllOf(hard);
            Optional<Version> best = age.pick(id, all, spec::best);
            if (best.isEmpty()) {
                List<Version> everywhere = repo.versionsEverywhere(ga[0], ga[1]);
                if (everywhere.size() > all.size()) best = age.pick(id, everywhere, spec::best);
            }
            if (best.isPresent()) return new Selected(best.get().toString(), null, null);
        }
        throw conflict(id, reqs);
    }

    private static boolean satisfies(Version v, List<VersionSpec> specs) {
        for (VersionSpec s : specs)
            if (!s.matches(v)) return false;
        return true;
    }

    /**
     * The error for requirements that no version satisfies, naming who asked for what.
     */
    public static Conflict conflict(String id, List<Request> reqs) {
        StringBuilder sb = new StringBuilder("No version of " + id + " satisfies every requirement:");
        for (Request r : reqs) sb.append("\n  ").append(r.spec).append("  required by ").append(r.from);
        return new Conflict(id, reqs, sb.toString());
    }

    private record AllOf(List<VersionSpec> specs) implements VersionSpec {
        @Override
        public boolean matches(Version v) {
            return satisfies(v, specs);
        }

        @Override
        public String text() {
            return String.join(" ", specs.stream().map(VersionSpec::text).toList());
        }

        @Override
        public boolean isExact() {
            return false;
        }

        @Override
        public Optional<Version> best(Collection<Version> candidates) {
            Version best = null;
            for (Version v : candidates) {
                if (best != null && v.compareTo(best) <= 0) continue;
                if (specs.stream().allMatch(s -> s.best(List.of(v)).isPresent())) best = v;
            }
            return Optional.ofNullable(best);
        }
    }

    /**
     * Fetches the Git repositories and loads the POMs of the packages the resolver looks at next in several threads, in the versions it would choose with
     * the requests known so far. It only fills caches: what fails here fails again, and is reported, when the resolver
     * gets to the package.
     */
    private void loadAhead(
            Collection<Object[]> queue,
            Map<String, Selected> provisional,
            Map<String, List<Request>> requests
    ) {
        Set<String> ids = new LinkedHashSet<>();
        for (Object[] item : queue) {
            String id = (String) item[0];
            Graph.Kind kind = kinds.get(id);
            if (kind == Graph.Kind.MAVEN || kind == Graph.Kind.GIT && !locked(id)) ids.add(id);
        }
        if (ids.size() < 2) return;
        for (String id : ids) {
            Selected sel = provisional.get(id);
            List<Request> reqs = List.copyOf(requests.get(id));
            if (kinds.get(id) == Graph.Kind.GIT) {
                if (sel != null || ahead.containsKey(id)) continue;
                if (reqs.stream().allMatch(r -> r.spec().trim().startsWith("@"))) continue;
                ahead.put(id, loader().submit(() -> gitVersions.loadAhead(id, reqs)));
                continue;
            }
            if (sel == null && age.active() && reqs.stream().anyMatch(r -> !VersionSpecs.isBareVersion(r.spec)))
                continue;
            if (sel != null && expandMemo.containsKey(memoKey(id, sel)) || ahead.containsKey(id)) continue;
            ahead.put(
                    id,
                    loader().submit(() -> {
                        String version = sel == null ? chooseMaven(id, reqs).version : sel.version;
                        String[] ga = id.split(":");
                        Pom pom = poms.load(ga[0], ga[1], version);
                        if (pom.gradleMetadata && pom.relocation == null)
                            repo.fetch(ga[0], ga[1], version, null, "module");
                        return null;
                    })
            );
        }
    }

    /**
     * Waits for what {@link #loadAhead} started for a package, so that it is not loaded twice.
     */
    private void await(String id) {
        Future<?> loading = ahead.remove(id);
        if (loading == null) return;
        try {
            loading.get();
        } catch (ExecutionException e) {
            Log.debug("loading " + id + " ahead failed: " + e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
    }

    private ExecutorService loader() {
        if (pool == null) pool = Executors.newFixedThreadPool(LOADERS, Resolver::daemon);
        return pool;
    }

    private static final int LOADERS = 16;

    private static Thread daemon(Runnable r) {
        Thread t = new Thread(r, "jpm-poms");
        t.setDaemon(true);
        return t;
    }

    private static String memoKey(String id, Selected sel) {
        return id + "@" + sel.version + "@" + sel.commit;
    }

    private Expanded expand(String id, Selected sel) {
        String memoKey = memoKey(id, sel);
        Expanded e = expandMemo.get(memoKey);
        if (e != null) return e;
        e = switch (kinds.get(id)) {
            case GIT -> expandGit(id, sel);
            case GRADLE -> new Expanded(List.of(), true, null);
            case EXTENSION -> {
                List<EdgeReq> edges = new ArrayList<>();
                for (Map.Entry<String, String> d : provided.resolve(DepKey.parse(id), sel.version)
                        .dependencies()
                        .entrySet()) {
                    edges.add(new EdgeReq(d.getKey(), Graph.Kind.MAVEN, d.getValue(), false, Set.of()));
                }
                yield new Expanded(edges, true, null);
            }
            default -> expandMaven(id, sel.version);
        };
        expandMemo.put(memoKey, e);
        return e;
    }

    private Expanded expandMaven(String id, String version) {
        String[] ga = id.split(":");
        Pom pom = poms.load(ga[0], ga[1], version);
        List<EdgeReq> edges = new ArrayList<>();
        if (pom.relocation != null) {
            String[] r = pom.relocation.split(":");
            if (!(r[0] + ":" + r[1]).equals(id)) {
                edges.add(new EdgeReq(r[0] + ":" + r[1], Graph.Kind.MAVEN, r[2], false, Set.of()));
                return new Expanded(edges, false, null);
            }
        }
        if (target != null) return expandTarget(id, version, pom);
        GradleMetadata meta = null;
        if (pom.gradleMetadata) {
            Path module = repo.fetch(ga[0], ga[1], version, null, "module");
            if (module != null) {
                String at = ga.length == 2 ? GradleMetadata.jvmVariantAt(module) : null;
                if (at != null) {
                    String[] t = at.split(":");
                    if (!(t[0] + ":" + t[1]).equals(id)) {
                        edges.add(new EdgeReq(t[0] + ":" + t[1], Graph.Kind.MAVEN, t[2], false, Set.of()));
                        return new Expanded(edges, false, null);
                    }
                }
                meta = GradleMetadata.read(module);
            }
        }
        for (Pom.Dep d : pom.dependencies) {
            String scope = d.scope() == null ? "compile" : d.scope();
            boolean providedApi = scope.equals("provided") && meta != null && meta.compileOnly(d.key());
            if (!scope.equals("compile") && !scope.equals("runtime") && !providedApi) continue;
            if (d.optional()) continue;
            if (d.type() != null && !d.type().equals("jar") && !d.type().equals("bundle")) continue;
            if (d.group() == null || d.artifact() == null || d.group().contains("${") || d.artifact().contains("${"))
                continue;
            if (d.version() == null || d.version().contains("${")) {
                Log.warn(id + ":" + version + " depends on " + d.key() + " without a usable version; skipping it");
                continue;
            }
            String target = d.key() + (d.classifier() != null && !d.classifier().isEmpty() ? ":" + d.classifier() : "");
            boolean runtimeOnly = scope.equals("runtime"), compileOnly = false;
            if (meta != null) {
                if (meta.compileOnly(d.key())) compileOnly = true;
                else if (meta.runtimeOnly(d.key())) runtimeOnly = true;
            }
            edges.add(new EdgeReq(
                    target,
                    Graph.Kind.MAVEN,
                    d.version(),
                    runtimeOnly && !compileOnly,
                    d.exclusions(),
                    compileOnly
            ));
        }
        return new Expanded(edges, !"pom".equals(pom.packaging), null);
    }

    private Expanded expandTarget(String id, String version, Pom pom) {
        String[] ga = id.split(":");
        if (ga.length == 3) return new Expanded(List.of(), true, null, "klib");
        Path module = pom.gradleMetadata ? repo.fetch(ga[0], ga[1], version, null, "module") : null;
        KotlinVariant variant = module == null ? null : KotlinVariant.read(module, id, target);
        if (variant == null && KotlinVariant.onlyShared(id)) return new Expanded(List.of(), false, null, "klib");
        if (variant == null) {
            throw new JpmException(id + " " + version + " is not published for the Kotlin target " + target).withHint(
                    "a library that only the JVM code uses belongs in kotlin.targets.jvm.runtime; one that a library "
                            + "brings along"
                            + " can be left out with \"exclude\""
            );
        }
        List<EdgeReq> edges = new ArrayList<>();
        for (KotlinVariant.Dep d : variant.dependencies()) {
            Pom.Dep managed = pom.management.get(d.key());
            String v = d.version() != null ? d.version() : managed == null ? null : managed.version();
            if (v == null || v.contains("${")) {
                Log.warn(id + ":" + version + " depends on " + d.key() + " without a usable version; skipping it");
                continue;
            }
            edges.add(new EdgeReq(d.key(), Graph.Kind.MAVEN, v, false, d.exclusions()));
        }
        for (String classifier : variant.classifiers())
            edges.add(new EdgeReq(id + ":" + classifier, Graph.Kind.MAVEN, version, false, Set.of()));
        return new Expanded(edges, variant.klib(), null, "klib");
    }

    private Expanded expandGit(String id, Selected sel) {
        DepKey key = DepKey.parse(id);
        GitModule mod = GitModule.locate(key, sel.commit);
        if (!mod.manifest().jvm()) {
            throw new JpmException(id + " " + sel.version
                    + " is not built for the JVM, only for " + String.join(" and ", mod.manifest().targets.keySet()));
        }
        repo.addRepositories(mod.root().repositories);
        repo.addRepositories(mod.manifest().repositories);
        List<EdgeReq> edges = new ArrayList<>();
        for (Manifest.Dependency d : mod.manifest().deps(Manifest.Scope.RUNTIME)) {
            if (d.key().isWorkspace()) {
                String sib = d.key().artifact();
                if (!mod.siblings().containsKey(sib)) {
                    throw new JpmException(
                            id + ": depends on workspace:" + sib + ", which is not a module of " + key.repoKey()
                    );
                }
                GitModule sm = GitModule.locate(key.withModule(sib), sel.commit);
                boolean runtimeOnly = !sm.isPublic();
                String target = ResolveInputs.idOf(key.withModule(sib));
                edges.add(new EdgeReq(target, Graph.Kind.GIT, "@" + sel.commit, runtimeOnly, Set.of()));
            } else {
                edges.add(new EdgeReq(
                        ResolveInputs.idOf(d.key()),
                        ResolveInputs.kindOf(d.key()),
                        d.spec(),
                        d.runtimeOnly(),
                        d.exclusions()
                ));
            }
        }
        for (Manifest.Dependency d : mod.manifest().deps(Manifest.Scope.DEV)) {
            if (!d.api() || d.key().isWorkspace()) continue;
            edges.add(new EdgeReq(
                    ResolveInputs.idOf(d.key()),
                    ResolveInputs.kindOf(d.key()),
                    d.spec(),
                    false,
                    d.exclusions(),
                    true
            ));
        }
        return new Expanded(edges, true, mod.isPublic());
    }
}
