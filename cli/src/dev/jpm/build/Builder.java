package dev.jpm.build;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.impl.BundleLauncher;
import dev.jpm.build.impl.Fragments;
import dev.jpm.build.impl.GitAhead;
import dev.jpm.build.impl.JavaVersions;
import dev.jpm.build.impl.Javacs;
import dev.jpm.build.impl.JvmLanguages;
import dev.jpm.build.impl.KotlinCompiler;
import dev.jpm.build.impl.KotlinTargets;
import dev.jpm.build.impl.Minifier;
import dev.jpm.build.impl.Relocator;
import dev.jpm.build.impl.Resources;
import dev.jpm.build.impl.ToolsAhead;
import dev.jpm.maven.MavenRepo;
import dev.jpm.maven.Profiles;
import dev.jpm.resolve.BuildTools;
import dev.jpm.resolve.ExtensionDeps;
import dev.jpm.resolve.GitModule;
import dev.jpm.resolve.GradleDist;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.Lockfile;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.resolve.Resolver;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.BuildLock;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Turns a resolved graph into classpaths and build outputs: the project's own modules, Git dependencies
 * (built from source) and patched Maven jars.
 */
public final class Builder {
    public enum Cp {
        COMPILE, PROCESSOR, RUNTIME, TEST_COMPILE, TEST_RUNTIME
    }

    public final Project project;
    public final Graph graph;
    public final MavenRepo repo;
    private final Map<String, String> env;
    private final Map<String, List<Path>> artifacts = new HashMap<>();
    private final Set<String> building = new LinkedHashSet<>();
    private final Map<String, Boolean> processors = new HashMap<>();
    private final Map<String, Boolean> compiledModules = new HashMap<>();
    private final Env.Mode mode;
    private final Map<String, Builder> isolatedBuilders = new HashMap<>();
    /**
     * The most javacs that run at a time: each is a JVM of its own.
     */
    private static final int COMPILERS = 8;
    /**
     * What is seen of class directories, while modules that share dependencies are compiled together. Null at other times.
     */
    private Map<Path, Compiler.Visible> visible;
    /**
     * {@link #stamp} of the jars on the classpaths, for as long as {@link #visible}: they do not change meanwhile.
     */
    private Map<Path, String> stamps;
    /**
     * The dev dependencies of Git dependencies that are being resolved, for as long as {@link #visible}.
     */
    private ToolsAhead toolsAhead;
    /**
     * The Git dependencies that are being built, for as long as {@link #visible}.
     */
    private GitAhead gitAhead;
    /**
     * Runs javac for a builder that builds one Git dependency ahead, null for others.
     */
    private Function<List<String>, Exec.Result> javac;
    /**
     * Takes what such a builder says, null for others, which say it at once.
     */
    private Consumer<Runnable> said;
    private final Builder parent;
    /**
     * Where the {@code ext:} dependencies of Git dependencies' builds come from.
     */
    private final ExtensionDeps provided;
    private KotlinTargets kotlinTargets;

    /**
     * A builder for a resolved project, with the environment of {@code mode} for defines and hooks.
     */
    public Builder(Project project, Graph graph, MavenRepo repo, Env.Mode mode) {
        this(project, graph, repo, mode, null, Install.provided(project, graph, repo));
    }

    private Builder(
            Builder other,
            ToolsAhead tools,
            Function<List<String>, Exec.Result> javac,
            Consumer<Runnable> said
    ) {
        this.parent = null;
        this.provided = other.provided;
        this.project = other.project;
        this.graph = other.graph;
        this.repo = other.repo;
        this.mode = other.mode;
        this.env = other.env;
        this.toolsAhead = tools;
        this.javac = javac;
        this.said = said;
    }

    private Builder(
            Project project,
            Graph graph,
            MavenRepo repo,
            Env.Mode mode,
            Builder parent,
            ExtensionDeps provided
    ) {
        this.parent = parent;
        this.provided = provided;
        this.project = project;
        this.graph = graph;
        this.repo = repo;
        this.mode = mode;
        this.env = Env.load(project.dir, mode);
    }

    /**
     * The builder for a module: this one, or one over the module's own graph, so its classpaths come from its own
     * resolution: for an isolated module ({@code "isolated": true}), and for a module whose dev dependencies have
     * versions of their own ({@link Graph#ownDev}).
     */
    public Builder forModule(Project.Module m) {
        if (parent != null) return parent.forModule(m);
        if (m.manifest.isolated) {
            Graph iso = graph.isolated.get(m.name());
            if (iso == null) return this;
            return isolatedBuilders.computeIfAbsent(
                    m.name(),
                    n -> new Builder(project.isolatedView(m), iso, repo, mode, this, provided)
            );
        }
        if (!graph.ownDev.containsKey(m.name())) return this;
        return isolatedBuilders.computeIfAbsent(
                m.name(),
                n -> new Builder(project, graph.forModule(n), repo, mode, this, provided)
        );
    }

    /**
     * The environment variables for this build: the project's env files for the mode, where the process environment wins.
     */
    public Map<String, String> env() {
        return env;
    }

    /**
     * The JDK a manifest asks for, installed first if it is missing.
     */
    public Jdk jdk(Manifest m) {
        try {
            return Toolchain.require(JavaSpec.parse(m.java));
        } catch (JpmException e) {
            throw e.in(m.file, m.lineOf("java", null));
        }
    }

    /**
     * The GraalVM for native builds of a module: the manifest's JDK if it is GraalVM, otherwise any
     * installed GraalVM of the same major version, otherwise GraalVM Community, installed.
     */
    public Jdk graalvm(Manifest m) {
        JavaSpec spec;
        try {
            spec = JavaSpec.parse(m.java);
        } catch (JpmException e) {
            throw e.in(m.file, m.lineOf("java", null));
        }
        if (spec.version() == null) spec = new JavaSpec(spec.distribution(), Integer.toString(jdk(m).major()));
        return graalvm(spec, true);
    }

    /**
     * The GraalVM for native builds with a Java version: the spec's JDK if it is GraalVM, otherwise any installed
     * GraalVM of the same major version, otherwise GraalVM Community, installed when {@code install} is set and
     * jpm may install JDKs. Null when none is installed and {@code install} is not set.
     *
     * @throws JpmException when no GraalVM can be had, or the one found has no native-image
     */
    public static Jdk graalvm(JavaSpec spec, boolean install) {
        if (spec.version() == null) {
            Jdk any = install ? Toolchain.require(spec) : Toolchain.find(spec);
            if (any == null) return null;
            spec = new JavaSpec(spec.distribution(), Integer.toString(any.major()));
        }
        Jdk g = null;
        if (spec.graal()) {
            g = Toolchain.find(spec);
        } else {
            int major = spec.major();
            for (Jdk j : Jdk.discover())
                if (j.major() == major && j.hasNativeImage()) {
                    g = j;
                    break;
                }
        }
        if (g == null) {
            if (!install) return null;
            g = Toolchain.require(spec.asGraal());
        }
        if (!g.hasNativeImage()) {
            throw new JpmException(g.id() + " (" + g.home() + ") has no native-image")
                    .withHint("`jpm jvm install graalvm-" + g.major() + "` installs a JDK that has it");
        }
        return g;
    }

    /**
     * The native-image command that builds {@code main} from {@code classpath} into {@code out} ({@code .exe} is
     * appended on Windows), with extra native-image options. Configuration under {@code META-INF/native-image} in
     * the jars is read by native-image itself. {@code --no-fallback} only before GraalVM for JDK 24, which has no
     * fallback images and warns that the option is deprecated.
     */
    public static List<String> nativeImageCommand(
            Jdk graal,
            List<String> options,
            List<Path> classpath,
            Path out,
            String main
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add(graal.bin("native-image").toString());
        if (graal.major() < 24) cmd.add("--no-fallback");
        cmd.addAll(options);
        cmd.add("-cp");
        cmd.add(Compiler.join(Compiler.distinct(classpath)));
        cmd.add("-o");
        cmd.add(out.toString());
        cmd.add(main);
        return cmd;
    }

    /**
     * Builds a native executable of a module's main into {@code dist/}.
     */
    public void nativeImage(Project.Module m, String entry) {
        Map<String, String> mains = m.manifest.mains;
        if (mains.isEmpty()) throw m.manifest.noMain("so there is nothing to build natively");
        String main = entry != null
                ? mains.getOrDefault(entry, entry)
                : mains.getOrDefault("main", mains.values().iterator().next());
        Path jar = jar(m);
        Jdk graal = graalvm(m.manifest);
        List<Path> cp = new ArrayList<>();
        cp.add(jar);
        cp.addAll(classpath(m, Cp.RUNTIME));
        String exe = m.manifest.artifactName + (entry != null && mains.size() > 1 ? "-" + entry : "");
        Path out = m.dir.resolve("dist").resolve(exe);
        List<String> cmd = nativeImageCommand(graal, m.manifest.nativeArgs, cp, out, main);
        Log.step("Native", m.name() + " with " + graal.id() + Log.dim(" (this takes a while)"));
        int code = Exec.inherit(m.dir, cmd, Map.of());
        if (code != 0) {
            throw new JpmException("native-image failed for " + m.name() + " (exit " + code + ")", code).withHint(
                    code == 137
                            ? "it was killed, which is what Linux does when memory runs out: free some, or pass a lower"
                                    + " limit in \"nativeArgs\", such as \"-J-Xmx6g\""
                            : null
            );
        }
        Log.step("Built", m.dir.relativize(Jdk.windowsExe(out)).toString());
    }

    /**
     * One of a module's classpaths: the jars and class folders of its packages, in classpath order.
     */
    public List<Path> classpath(Project.Module m, Cp kind) {
        List<Path> out = new ArrayList<>();
        for (String id : classpathIds(m, kind)) out.addAll(paths(id, m));
        return Compiler.distinct(out);
    }

    /**
     * The packages on one of a module's classpaths, in classpath order, without fetching or building any.
     */
    public List<String> classpathIds(Project.Module m, Cp kind) {
        List<Graph.Edge> runtime = ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME);
        List<Graph.Edge> dev = ResolveInputs.rootEdges(m, Manifest.Scope.DEV);
        List<Graph.Edge> test = ResolveInputs.rootEdges(m, Manifest.Scope.TEST);
        List<String> ids = new ArrayList<>();
        switch (kind) {
            case COMPILE -> {
                ids.addAll(graph.closure(runtime, Graph.Walk.COMPILE));
                ids.addAll(graph.closure(dev, Graph.Walk.ALL));
            }
            case PROCESSOR -> ids.addAll(graph.closure(dev, Graph.Walk.ALL));
            case RUNTIME -> ids.addAll(graph.closure(runtime, Graph.Walk.RUNTIME));
            case TEST_COMPILE -> {
                ids.addAll(graph.closure(runtime, Graph.Walk.COMPILE));
                ids.addAll(graph.closure(dev, Graph.Walk.ALL));
                ids.addAll(graph.closure(test, Graph.Walk.COMPILE));
            }
            case TEST_RUNTIME -> {
                ids.addAll(graph.closure(runtime, Graph.Walk.RUNTIME));
                ids.addAll(graph.closure(test, Graph.Walk.RUNTIME));
            }
        }
        return new ArrayList<>(new LinkedHashSet<>(ids));
    }

    /**
     * Whether a manifest of the project patches this package.
     */
    public boolean isPatched(String id) {
        return patchOwner(id) != null;
    }

    /**
     * Runtime dependency classpath without compiling the project's own modules (for scripts).
     */
    public List<Path> classpathNoBuild(Project.Module m) {
        List<Path> out = new ArrayList<>();
        for (String id : graph.closure(ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME), Graph.Walk.RUNTIME)) {
            Graph.Pkg p = graph.get(id);
            if (p != null && p.kind == Graph.Kind.LOCAL) {
                Project.Module mod = project.module(id.substring("workspace:".length()));
                out.add(classesDir(mod));
            } else {
                out.addAll(paths(id, m));
            }
        }
        return Compiler.distinct(out);
    }

    /**
     * Jars or directories for one package.
     */
    public List<Path> paths(String id, Project.Module consumer) {
        List<Path> cached = artifacts.get(id);
        if (cached != null) return cached;
        Graph.Pkg p = graph.get(id);
        if (p == null)
            throw new JpmException("Internal error: " + id + " is not in the dependency graph")
                    .withHint("run `jpm install`");
        List<Path> out = switch (p.kind) {
            case LOCAL -> {
                Project.Module mod = project.module(id.substring("workspace:".length()));
                compileMain(mod);
                List<Path> l = new ArrayList<>();
                l.add(classesDir(mod));
                yield l;
            }
            case MAVEN -> p.hasJar ? List.of(mavenJar(p, consumer)) : List.of();
            case GIT -> List.of(buildGit(p));
            case EXTENSION -> (p.provided != null ? p.provided : provided.resolve(DepKey.parse(p.id), p.version))
                    .jars();
            case GRADLE -> GradleDist.jars(
                    p.artifact != null ? p.artifact : GradleDist.require(p.version, p.sha256).home()
            );
        };
        artifacts.put(id, out);
        return out;
    }

    /**
     * Where a module's compiled classes go.
     */
    public static Path classesDir(Project.Module m) {
        return m.cacheDir().resolve("classes");
    }

    /**
     * Where the native-image tracing agent writes a module's configuration, which native builds read: its resources' META-INF/native-image/<group>/<name>.
     */
    public static Path nativeConfigDir(Project.Module m) {
        String group = m.manifest.group != null ? m.manifest.group : m.name();
        return m.assetsDir().resolve("META-INF").resolve("native-image").resolve(group).resolve(m.name());
    }

    /**
     * Where a module's compiled tests go.
     */
    public static Path testClassesDir(Project.Module m) {
        return m.cacheDir().resolve("test-classes");
    }

    /**
     * Where the classes of a module's Kotlin, Groovy and Scala sources go before they join those of its Java sources: one
     * folder for each of these languages it has sources in.
     */
    public static List<Path> otherClassesDirs(Project.Module m, boolean tests) {
        List<Path> roots = tests ? m.testDirs() : m.srcDirs();
        List<Path> excludes = tests ? m.testResourcesDirs() : m.assetsDirs(), out = new ArrayList<>();
        if (!m.manifest.jvm()) return out;
        if (!KotlinCompiler.sources(roots, excludes).isEmpty()) out.add(languageDir(m, "kotlin", tests));
        for (JvmLanguages.Language lang : JvmLanguages.Language.values())
            if (hasSources(roots, excludes, lang)) out.add(languageDir(m, lang.key, tests));
        return out;
    }

    private static Path languageDir(Project.Module m, String language, boolean tests) {
        return m.cacheDir().resolve((tests ? "test-" : "") + language + "-classes");
    }

    private static boolean hasSources(List<Path> roots, List<Path> excludes, JvmLanguages.Language lang) {
        return roots.stream()
                .flatMap(d -> Fs.files(d, lang.ext).stream())
                .anyMatch(f -> excludes.stream().noneMatch(f::startsWith));
    }

    /**
     * The module's jar in {@code dist/}: {@code <artifactName>-<version>.jar}, where the artifact name is the
     * module's name unless the manifest sets {@code "artifactName"}.
     */
    public Path jarPath(Project.Module m) {
        return m.dir.resolve("dist").resolve(m.manifest.artifactName + "-" + m.version() + ".jar");
    }

    /**
     * The module's bundle in {@code dist/}: {@code <artifactName>-<version>-bundle.jar}.
     */
    public Path bundlePath(Project.Module m) {
        return m.dir.resolve("dist").resolve(m.manifest.artifactName + "-" + m.version() + "-bundle.jar");
    }

    /**
     * The lock a jpm holds while it writes the project's build output ({@link BuildLock}): {@code .cache/build} and the
     * jars in {@code dist/}. One for the whole project, since a module's build also builds the modules it depends on.
     */
    public static Path lockFile(Project p) {
        return p.dir.resolve(".cache").resolve("locks").resolve("build.lock");
    }

    private <T> T locked(Supplier<T> work) {
        return BuildLock.hold(lockFile(project), project.root.name, work);
    }

    /**
     * Builds what a module is besides its JVM classes, for each other target of {@code "kotlin"}: a program or a
     * library in {@code dist/<artifactName>-<target>/}, compiled again only when something changed.
     *
     * @param frozen fail instead of changing which npm packages are locked
     */
    public void buildTargets(Project.Module m, boolean frozen) {
        for (Manifest.KotlinTarget t : m.manifest.otherTargets())
            locked(() -> {
                kotlinTargets().link(m, t.name(), filterValues(m), frozen);
                return null;
            });
    }

    /**
     * Compiles a module's sources for its targets other than the JVM, without building the programs.
     */
    public void compileTargets(Project.Module m) {
        for (Manifest.KotlinTarget t : m.manifest.otherTargets())
            locked(() -> {
                kotlinTargets().compile(m, t.name());
                return null;
            });
    }

    /**
     * Builds the tests of a module for a target other than the JVM.
     *
     * @return the program that runs them, or null when it has none
     */
    public Path targetTests(Project.Module m, String target) {
        return locked(() -> kotlinTargets().tests(m, target));
    }

    /**
     * Compiles what a Kotlin Multiplatform module is published as: a library for each target, and the declarations of
     * the code they share.
     *
     * @throws JpmException when this machine cannot build one of its targets
     */
    public KotlinLibrary kotlinLibrary(Project.Module m) {
        return locked(() -> kotlinTargets().publishable(m));
    }

    private KotlinTargets kotlinTargets() {
        if (parent != null) return parent.kotlinTargets();
        if (kotlinTargets == null) kotlinTargets = new KotlinTargets(this);
        return kotlinTargets;
    }

    private static void requireJvm(Project.Module m) {
        if (m.manifest.jvm()) return;
        throw new JpmException(
                m.name() + " is not built for the JVM, only for " + String.join(" and ", m.manifest.targets.keySet())
        )
                .withHint("add \"jvm\": {} to kotlin.targets in " + m.manifest.file + " to build it for the JVM too");
    }

    /**
     * Compiles a module's main sources (and its workspace dependencies first).
     */
    public boolean compileMain(Project.Module m) {
        Builder owner = forModule(m);
        if (owner != this) return owner.compileMain(m);
        requireJvm(m);
        Boolean done = compiledModules.get(m.name());
        if (done != null) return done;
        return locked(() -> compileMainNow(m));
    }

    /**
     * Compiles the main sources of {@code modules} and of the modules they need, as {@link #compileMain} does, with javac
     * running for several at a time: for those that need none of the others first. Everything else a module needs is still done
     * one module after another, as a builder is not for several threads.
     */
    public void compileMain(Collection<Project.Module> modules) {
        locked(() -> {
            visible = new ConcurrentHashMap<>();
            stamps = new HashMap<>();
            List<List<Project.Module>> layers = layers(modules);
            try (Javacs javacs = new Javacs(); ToolsAhead ahead = new ToolsAhead(); GitAhead builds = new GitAhead()) {
                toolsAhead = ahead;
                gitAhead = builds;
                for (List<Project.Module> layer : layers) layer.forEach(this::loadTools);
                for (List<Project.Module> layer : layers) layer.forEach(m -> buildGitAhead(m, javacs));
                for (List<Project.Module> layer : layers) compileLayer(layer, javacs);
            } finally {
                visible = null;
                stamps = null;
                toolsAhead = null;
                gitAhead = null;
            }
            return null;
        });
    }

    /**
     * Has the dev dependencies of the Git dependencies of a module resolved and downloaded while others are compiled, for
     * those built for the first time. Those with a Git dependency among them wait for their turn, as it can add
     * repositories, whose order must not depend on which is resolved first.
     */
    private void loadTools(Project.Module m) {
        Builder owner = forModule(m);
        if (owner.compiledModules.containsKey(m.name())) return;
        List<Graph.Edge> edges = new ArrayList<>(ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME));
        edges.addAll(ResolveInputs.rootEdges(m, Manifest.Scope.DEV));
        for (String id : owner.graph.closure(edges, Graph.Walk.COMPILE)) {
            Graph.Pkg p = owner.graph.get(id);
            if (p == null || p.kind != Graph.Kind.GIT || p.commit == null) continue;
            List<Manifest.Dependency> devDeps =
                    GitModule.locate(DepKey.parse(p.id), p.commit).manifest().deps(Manifest.Scope.DEV);
            if (devDeps.isEmpty() || devDeps.stream().anyMatch(d -> d.key().isGit())) continue;
            List<Resolver.Root> roots = BuildTools.roots(p);
            String key = devKey(p, roots);
            Graph locked = BuildTools.locked(owner.graph, p, roots);
            if (locked != null) {
                if (!cached(locked)) toolsAhead.start(key, () -> Install.fetch(locked, repo, provided));
                continue;
            }
            if (Files.exists(keptTools(p, key))) continue;
            toolsAhead.start(key, () -> owner.resolveTools(p, roots, key));
        }
    }

    /**
     * Has the Git dependencies a module is compiled with built while others are compiled.
     */
    private void buildGitAhead(Project.Module m, Javacs javacs) {
        Builder owner = forModule(m);
        if (owner.compiledModules.containsKey(m.name())) return;
        for (String id : owner.classpathIds(m, Cp.COMPILE)) owner.buildAhead(id, gitAhead, toolsAhead, javacs);
    }

    /**
     * Has a Git dependency built by a builder and thread of its own, after those it needs, or returns null for one that
     * is built in its turn: one with a patch, with Kotlin or with a JDK of its own, or one that needs such a one.
     */
    private GitAhead.Build buildAhead(String id, GitAhead ahead, ToolsAhead tools, Javacs javacs) {
        Graph.Pkg p = graph.get(id);
        if (p == null || p.kind != Graph.Kind.GIT || p.commit == null || artifacts.containsKey(id)) return null;
        if (ahead.started(id)) return ahead.of(this, id);
        Manifest manifest = GitModule.locate(DepKey.parse(id), p.commit).manifest();
        if (patchOwner(id) != null || manifest.kotlin != null || manifest.isExtension) return null;
        List<GitAhead.Build> needs = new ArrayList<>();
        for (String need : graph.closure(new ArrayList<>(p.deps.values()), Graph.Walk.COMPILE)) {
            Graph.Pkg n = graph.get(need);
            if (n == null || n.kind != Graph.Kind.GIT || need.equals(id)) continue;
            GitAhead.Build b = buildAhead(need, ahead, tools, javacs);
            if (b == null) return null;
            needs.add(b);
        }
        jdk(project.modules.getFirst().manifest);
        return ahead.start(this, id, needs, say -> {
            Builder own = new Builder(this, tools, javacs::run, say);
            for (GitAhead.Build b : needs) own.artifacts.put(b.id(), List.of(b.jar()));
            return own.buildGit(p);
        });
    }

    private List<List<Project.Module>> layers(Collection<Project.Module> modules) {
        Set<String> wanted = new HashSet<>();
        for (Project.Module m : modules) {
            wanted.add(m.name());
            wanted.addAll(needs(m));
        }
        Map<String, Integer> depth = new HashMap<>();
        List<List<Project.Module>> out = new ArrayList<>();
        for (Project.Module m : project.buildOrder()) {
            if (!wanted.contains(m.name()) || !m.manifest.jvm()) continue;
            int d = needs(m).stream().mapToInt(n -> depth.getOrDefault(n, -1) + 1).max().orElse(0);
            depth.put(m.name(), d);
            while (out.size() <= d) out.add(new ArrayList<>());
            out.get(d).add(m);
        }
        return out;
    }

    /**
     * The names of the project's modules that {@code m} is compiled with.
     */
    private Set<String> needs(Project.Module m) {
        Builder owner = forModule(m);
        Set<String> out = new LinkedHashSet<>();
        for (Cp kind : List.of(Cp.COMPILE, Cp.PROCESSOR))
            for (String id : owner.classpathIds(m, kind)) {
                Graph.Pkg p = owner.graph.get(id);
                if (p != null && p.kind == Graph.Kind.LOCAL) out.add(id.substring("workspace:".length()));
            }
        return out;
    }

    private void compileLayer(List<Project.Module> layer, Javacs javacs) {
        List<Prepared> prepared = new ArrayList<>();
        for (Project.Module m : layer) {
            Builder owner = forModule(m);
            if (!owner.compiledModules.containsKey(m.name())) prepared.add(owner.prepare(m));
        }
        if (prepared.isEmpty()) return;
        int threads = Math.min(prepared.size(), Math.min(COMPILERS, Runtime.getRuntime().availableProcessors()));
        List<Future<Boolean>> ran = new ArrayList<>();
        List<List<String>> printed = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (Prepared p : prepared) {
                List<String> output = new ArrayList<>();
                Compiler.Runner runner = new Compiler.Runner(javacs::run, output::add);
                printed.add(output);
                ran.add(pool.submit(() -> Compiler.compile(p.javac().with(runner))));
            }
        }
        JpmException failure = null;
        for (int i = 0; i < prepared.size(); i++) {
            Prepared p = prepared.get(i);
            printed.get(i).forEach(Log::tool);
            try {
                forModule(p.module()).finish(p, result(ran.get(i)));
            } catch (JpmException e) {
                if (failure == null) failure = e;
            }
        }
        if (failure != null) throw failure;
    }

    private static boolean result(Future<Boolean> compiled) {
        try {
            return compiled.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted while compiling");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            throw new IllegalStateException(e.getCause());
        }
    }

    private boolean compileMainNow(Project.Module m) {
        if (!building.add(m.id())) throw new JpmException("Cycle between workspace modules at " + m.name());
        try {
            Prepared p = prepare(m);
            return finish(p, Compiler.compile(p.javac()));
        } finally {
            building.remove(m.id());
        }
    }

    /**
     * A module that is compiled but for its Java sources: what javac is run with, the folders of resources, those of classes
     * from other languages, and whether these were compiled again.
     */
    private record Prepared(
            Project.Module module,
            Compiler.Request javac,
            List<Path> resources,
            List<Path> outs,
            boolean ran
    ) {
    }

    private Prepared prepare(Project.Module m) {
        List<Path> cp = classpath(m, Cp.COMPILE);
        List<Path> proc = m.manifest.deps(Manifest.Scope.DEV).isEmpty() ? List.of() : classpath(m, Cp.PROCESSOR);
        Jdk jdk = jdk(m.manifest);
        int release = release(m.manifest, jdk);
        checkTargets(m, false, jdk, release);
        List<Path> roots = new ArrayList<>();
        roots.addAll(m.srcDirs());
        Path gen = generateSources(m);
        if (gen != null) roots.add(gen);
        roots.addAll(Scripts.generate(this, m, "sources"));
        List<Path> resourceDirs = new ArrayList<>(m.assetsDirs());
        resourceDirs.addAll(Scripts.generate(this, m, "resources"));
        Path processorFiles = m.cacheDir().resolve("processor-files");
        resourceDirs.add(processorFiles);
        Path kotlinOut = languageDir(m, "kotlin", false);
        boolean kotlinRan = KotlinCompiler.compile(
                this,
                new KotlinCompiler.Request(
                        m.name(),
                        m.name(),
                        Fragments.ofMain(m.manifest, m.dir, Manifest.KotlinTarget.JVM, roots),
                        jdk,
                        release,
                        roots,
                        m.assetsDirs(),
                        cp,
                        List.of(),
                        kotlinOut,
                        m.cacheDir().resolve("kotlin-classes.key"),
                        m.cacheDir().resolve("classes.state.json")
                )
        );
        List<Path> javaCp = cp;
        String key = inputsKey(cp, proc, m.manifest.javacArgs) + (proc.isEmpty() ? "" : " processor-files");
        if (Files.isDirectory(kotlinOut)) {
            javaCp = new ArrayList<>(cp);
            javaCp.addFirst(kotlinOut);
        }
        List<Path> otherOut = new ArrayList<>();
        for (JvmLanguages.Language lang : JvmLanguages.Language.values()) {
            Path out = languageDir(m, lang.key, false);
            kotlinRan |= JvmLanguages.compile(
                    this,
                    new JvmLanguages.Request(
                            lang,
                            m.name(),
                            version(m.manifest, lang),
                            jdk,
                            release,
                            roots,
                            m.assetsDirs(),
                            javaCp,
                            out,
                            m.cacheDir().resolve(lang.key + "-classes.key")
                    )
            );
            if (Files.isDirectory(out)) otherOut.add(out);
        }
        if (!otherOut.isEmpty()) {
            javaCp = new ArrayList<>(javaCp);
            javaCp.addAll(0, otherOut);
        }
        List<Path> outs = new ArrayList<>();
        if (Files.isDirectory(kotlinOut)) outs.add(kotlinOut);
        outs.addAll(otherOut);
        Resources.sync(outs, classesDir(m), m.cacheDir().resolve("kotlin-classes.list"));
        Compiler.Request javac =
                new Compiler.Request(
                        m.name(),
                        jdk,
                        release,
                        roots,
                        javaCp,
                        proc,
                        classesDir(m),
                        m.cacheDir().resolve("classes.state.json"),
                        m.manifest.javacArgs,
                        key,
                        m.assetsDirs(),
                        processorFiles,
                        outs
                )
                        .seeing(upstream(cp));
        return new Prepared(m, javac, resourceDirs, outs, kotlinRan);
    }

    private boolean finish(Prepared p, boolean javacRan) {
        Project.Module m = p.module();
        List<Path> outs = p.outs(), resourceDirs = p.resources();
        boolean ran = javacRan || p.ran();
        Resources.sync(outs, classesDir(m), m.cacheDir().resolve("kotlin-classes.list"));
        Resources.sync(
                resourceDirs,
                classesDir(m),
                m.cacheDir().resolve("resources.list"),
                m.manifest.filter,
                filterValues(m)
        );
        if (ran)
            Log.step(
                    "Compiled",
                    m.name() + " " + m.version()
                            + Log.dim(" (" + p.javac().jdk().id() + ", release " + p.javac().release() + ")")
            );
        compiledModules.put(m.name(), ran);
        return ran;
    }

    private static String version(Manifest man, JvmLanguages.Language lang) {
        return lang == JvmLanguages.Language.GROOVY ? man.groovy : man.scala;
    }

    private static boolean hasOtherLanguage(List<Path> dirs) {
        for (JvmLanguages.Language lang : JvmLanguages.Language.values()) {
            for (Path d : dirs)
                if (!Fs.files(d, lang.ext).isEmpty()) return true;
        }
        return false;
    }

    private static Path jarStamp(Project.Module m) {
        return m.cacheDir().resolve("jar.key");
    }

    /**
     * What the module's jar in {@code dist/} was made from, to see whether a build made it again, or null without a jar.
     */
    public String jarKey(Project.Module m) {
        return Files.exists(jarPath(m)) && Files.exists(jarStamp(m)) ? Fs.read(jarStamp(m)) : null;
    }

    /**
     * Compiles and packages a module into {@code dist/}.
     */
    public Path jar(Project.Module m) {
        Builder owner = forModule(m);
        if (owner != this) return owner.jar(m);
        return locked(() -> jarNow(m));
    }

    private Path jarNow(Project.Module m) {
        compileMain(m);
        Path jar = jarPath(m);
        Map<String, String> attrs = new LinkedHashMap<>();
        if (!m.manifest.mains.isEmpty()) {
            attrs.put("Main-Class", m.manifest.mains.getOrDefault("main", m.manifest.mains.values().iterator().next()));
        }
        attrs.put("Implementation-Title", m.name());
        attrs.put("Implementation-Version", m.version());
        List<Path> dirs = new ArrayList<>();
        dirs.add(classesDir(m));
        Path stamp = jarStamp(m);
        String key = "jar-v" + Jars.FORMAT + " " + treeKey(dirs) + attrs;
        if (Files.exists(jar) && Files.exists(stamp) && Fs.read(stamp).equals(key)) return jar;
        Fs.mkdirs(jar.getParent());
        Jars.write(jar, dirs, attrs);
        Fs.write(stamp, key);
        Log.step("Packaged", m.dir.relativize(jar).toString());
        return jar;
    }

    /**
     * What {@code "filter"}ed resources can use, later sources winning: the module's NAME and VERSION, the fields of
     * the workspace root's project.jsonc, then the module's (dotted for nested ones, e.g. {@code extensions.publish.repo};
     * {@code version} is the module's version), the {@code *.properties} files next to the root's project.jsonc, then
     * those next to the module's, and last the module's define values.
     */
    private Map<String, String> filterValues(Project.Module m) {
        if (m.manifest.filter.isEmpty()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        out.put("NAME", m.name());
        out.put("VERSION", m.version());
        boolean workspace = !m.dir.equals(m.project.dir);
        if (workspace) Resources.flatten(m.project.root.root, "", out);
        Resources.flatten(m.manifest.root, "", out);
        out.put("version", m.version());
        if (workspace) out.putAll(Resources.properties(m.project.dir));
        out.putAll(Resources.properties(m.dir));
        for (Defines.Value v : Defines.resolve(m.manifest, null, null, null, env))
            out.put(v.name(), String.valueOf(v.value()));
        return out;
    }

    /**
     * A module's define values, resolved from the manifest, the environment and .env files.
     */
    public List<Defines.Value> defineValues(Project.Module m) {
        return Defines.resolve(m.manifest, null, null, null, env);
    }

    /**
     * Writes the module's generated sources (the defines class) and returns their folder, or null if the
     * module has none.
     */
    public Path generateSources(Project.Module m) {
        List<Defines.Value> defs = defineValues(m);
        Path gen = m.cacheDir().resolve("generated");
        if (defs.isEmpty() && m.manifest.defineClass == null) {
            Fs.deleteTree(gen);
            return null;
        }
        String fqcn = Defines.className(m.manifest);
        boolean kotlinOnly = !m.manifest.targets.isEmpty()
                || m.manifest.kotlin != null && m.srcDirs().stream().noneMatch(d -> !Fs.files(d, ".java").isEmpty());
        Path java = gen.resolve(fqcn.replace('.', '/') + ".java"), kotlin = gen.resolve(fqcn.replace('.', '/') + ".kt");
        if (kotlinOnly) {
            deleteOthers(gen, kotlin);
            Fs.writeIfChanged(kotlin, Defines.kotlinSource(fqcn, defs, m.name(), m.version()));
        } else {
            deleteOthers(gen, java);
            Fs.writeIfChanged(java, Defines.source(fqcn, defs, m.name(), m.version()));
        }
        return gen;
    }

    private static void deleteOthers(Path dir, Path keep) {
        for (String suffix : List.of(".java", ".kt"))
            for (Path f : Fs.files(dir, suffix))
                if (!f.equals(keep)) Fs.deleteTree(f);
    }

    /**
     * Whether a module has test sources for the JVM.
     */
    public static boolean hasTests(Project.Module m) {
        List<Path> testDirs = m.testDirs(), excludes = m.testResourcesDirs();
        return testDirs.stream()
                .flatMap(d -> Fs.files(d, ".java").stream())
                .anyMatch(f -> excludes.stream().noneMatch(f::startsWith))
                || !KotlinCompiler.sources(testDirs, excludes).isEmpty()
                || hasOtherLanguage(testDirs);
    }

    /**
     * Compiles test sources. Returns false if the module has no tests.
     */
    public boolean compileTests(Project.Module m) {
        if (!hasTests(m)) return false;
        List<Path> testDirs = m.testDirs(), excludes = m.testResourcesDirs();
        return locked(() -> compileTestsNow(m, testDirs, excludes));
    }

    private boolean compileTestsNow(Project.Module m, List<Path> testDirs, List<Path> excludes) {
        compileMain(m);
        List<Path> cp = new ArrayList<>();
        cp.add(classesDir(m));
        cp.addAll(testFixtures(m));
        cp.addAll(classpath(m, Cp.TEST_COMPILE));
        cp = Compiler.distinct(cp);
        List<Path> proc = m.manifest.deps(Manifest.Scope.DEV).isEmpty() ? List.of() : classpath(m, Cp.PROCESSOR);
        Jdk jdk = jdk(m.manifest);
        int release = release(m.manifest, jdk);
        checkTargets(m, true, jdk, release);
        Path kotlinOut = languageDir(m, "kotlin", true);
        boolean kotlinRan = KotlinCompiler.compile(
                this,
                new KotlinCompiler.Request(
                        m.name() + " tests",
                        m.name() + "_test",
                        Fragments.ofTests(m.manifest, m.dir, Manifest.KotlinTarget.JVM, testDirs),
                        jdk,
                        release,
                        testDirs,
                        excludes,
                        cp,
                        List.of(classesDir(m)),
                        kotlinOut,
                        m.cacheDir().resolve("test-kotlin-classes.key"),
                        m.cacheDir().resolve("test-classes.state.json")
                )
        );
        List<Path> javaCp = cp;
        String key = inputsKey(cp, proc, m.manifest.javacArgs);
        if (Files.isDirectory(kotlinOut)) {
            javaCp = new ArrayList<>(cp);
            javaCp.addFirst(kotlinOut);
        }
        List<Path> otherOut = new ArrayList<>();
        for (JvmLanguages.Language lang : JvmLanguages.Language.values()) {
            Path out = languageDir(m, lang.key, true);
            kotlinRan |= JvmLanguages.compile(
                    this,
                    new JvmLanguages.Request(
                            lang,
                            m.name() + " tests",
                            version(m.manifest, lang),
                            jdk,
                            release,
                            testDirs,
                            excludes,
                            javaCp,
                            out,
                            m.cacheDir().resolve("test-" + lang.key + "-classes.key")
                    )
            );
            if (Files.isDirectory(out)) otherOut.add(out);
        }
        if (!otherOut.isEmpty()) {
            javaCp = new ArrayList<>(javaCp);
            javaCp.addAll(0, otherOut);
        }
        List<Path> outs = new ArrayList<>();
        if (Files.isDirectory(kotlinOut)) outs.add(kotlinOut);
        outs.addAll(otherOut);
        Resources.sync(outs, testClassesDir(m), m.cacheDir().resolve("test-kotlin-classes.list"));
        boolean ran = Compiler.compile(
                new Compiler.Request(
                        m.name() + " tests",
                        jdk,
                        release,
                        testDirs,
                        javaCp,
                        proc,
                        testClassesDir(m),
                        m.cacheDir().resolve("test-classes.state.json"),
                        m.manifest.javacArgs,
                        key,
                        excludes,
                        null,
                        outs
                )
                        .seeing(upstream(cp))
        );
        ran |= kotlinRan;
        Resources.sync(outs, testClassesDir(m), m.cacheDir().resolve("test-kotlin-classes.list"));
        Resources.sync(excludes, testClassesDir(m), m.cacheDir().resolve("test-resources.list"));
        if (ran) Log.step("Compiled", m.name() + " tests");
        return true;
    }

    /**
     * Compiled tests of the workspace modules this one's tests depend on with {@code "tests": true}: their base
     * classes and helpers, on this module's test classpaths (their tests are not run here).
     */
    public List<Path> testFixtures(Project.Module m) {
        List<Path> out = new ArrayList<>();
        for (Manifest.Dependency d : m.manifest.deps(Manifest.Scope.TEST)) {
            if (!d.tests()) continue;
            Project.Module other = project.module(d.key().artifact());
            if (other == null)
                throw JpmException.at(
                        m.manifest.file,
                        d.line(),
                        "no workspace module named \"" + d.key().artifact() + "\""
                );
            if (other == m) throw JpmException.at(m.manifest.file, d.line(), "a module cannot depend on its own tests");
            if (!building.add(other.id() + " tests"))
                throw JpmException.at(
                        m.manifest.file,
                        d.line(),
                        "the tests of " + m.name() + " and " + other.name() + " depend on each other in a circle"
                );
            try {
                if (compileTests(other)) {
                    out.add(testClassesDir(other));
                    out.addAll(testFixtures(other));
                }
            } finally {
                building.remove(other.id() + " tests");
            }
        }
        return out;
    }

    /**
     * The classpath the tests run with: test classes, the module's classes, test fixtures of other modules and the test runtime dependencies.
     */
    public List<Path> testRuntimeClasspath(Project.Module m) {
        List<Path> cp = new ArrayList<>();
        cp.add(testClassesDir(m));
        cp.add(classesDir(m));
        cp.addAll(testFixtures(m));
        Path metadata = pluginUnderTestMetadata(m);
        if (metadata != null) cp.add(metadata);
        cp.addAll(classpath(m, Cp.TEST_RUNTIME));
        return Compiler.distinct(cp);
    }

    /**
     * For a Gradle plugin (a module with {@code gradle:api}): a folder with {@code plugin-under-test-metadata.properties},
     * the plugin's classes and runtime classpath, which TestKit's {@code GradleRunner.withPluginClasspath()} reads, as
     * Gradle's {@code java-gradle-plugin} writes it. Null for other modules.
     */
    public Path pluginUnderTestMetadata(Project.Module m) {
        boolean plugin = m.manifest.dependencies.stream().anyMatch(d -> d.key().isGradle());
        Path dir = m.cacheDir().resolve("plugin-under-test-metadata");
        if (!plugin) {
            Fs.deleteTree(dir);
            return null;
        }
        List<Path> cp = new ArrayList<>();
        cp.add(classesDir(m));
        cp.addAll(classpath(m, Cp.RUNTIME));
        Fs.writeIfChanged(
                dir.resolve("plugin-under-test-metadata.properties"),
                "implementation-classpath=" + propertyValue(Compiler.join(Compiler.distinct(cp))) + "\n"
        );
        return dir;
    }

    /**
     * {@code value} as {@link Properties#load(InputStream)} reads it back, which decodes Latin-1.
     */
    private static String propertyValue(String value) {
        StringBuilder out = new StringBuilder();
        for (char c : value.toCharArray()) {
            if (c == '\\') out.append("\\\\");
            else if (c < ' ' || c > '~' || c == ' ' && out.isEmpty()) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.toString();
    }

    /**
     * The classpath the module runs with: its classes and its runtime dependencies.
     */
    public List<Path> runtimeClasspath(Project.Module m) {
        List<Path> cp = new ArrayList<>();
        cp.add(classesDir(m));
        cp.addAll(classpath(m, Cp.RUNTIME));
        return Compiler.distinct(cp);
    }

    /**
     * The manifest whose {@code "java"} picks the JDK a Git package is built with: an extension's own when
     * it sets one, since it runs as a program of its own; otherwise the consuming project's.
     */
    static Manifest buildJdkManifest(Manifest dependency, Manifest consumer) {
        return dependency.isExtension && dependency.java != null ? dependency : consumer;
    }

    private static int release(Manifest m, Jdk jdk) {
        Integer t = m.targetMajor();
        int release = t == null ? jdk.major() : t;
        if (release > jdk.major()) {
            throw m.error(
                    m.target != null ? "target" : "java",
                    null,
                    "target " + release + " needs JDK " + release + " or newer, but " + jdk.id() + " was selected"
            )
                    .withHint("set \"java\" to \"" + release + "\" or newer, or a lower \"target\"");
        }
        return release;
    }

    /**
     * Cache key part for a classpath: jars by size and time; of a class directory (a workspace module's classes) only what
     * is not a class, since the compiler follows its classes one by one ({@link #upstream}).
     */
    private String inputsKey(List<Path> cp, List<Path> proc, List<String> javacArgs) {
        cp.stream().filter(Files::isDirectory).toList().parallelStream().forEach(this::visible);
        Hash h = new Hash();
        for (Path p : cp) h.add("cp " + p + " " + (Files.isDirectory(p) ? visible(p).rest() : jarStamp(p)));
        List<Path> dirs = proc.stream().filter(Files::isDirectory).toList();
        boolean run = javacArgs.stream().anyMatch(a -> a.startsWith("-processor") || a.startsWith("--processor"))
                || dirs.stream().anyMatch(d -> Files.isDirectory(d.resolve("META-INF").resolve("services")));
        for (Path p : proc) h.add("proc " + p + " " + (Files.isDirectory(p) ? processorKey(p, run) : jarStamp(p)));
        return h.hex();
    }

    /**
     * Cache key part for a class directory on the processor path. When {@code run} is not set, javac loads no code from it:
     * a processor in a jar cannot use a workspace module, and no directory declares a service. It may still read other
     * files there.
     */
    private static String processorKey(Path dir, boolean run) {
        if (run) return treeKey(List.of(dir));
        return treeKey(List.of(dir), f -> !f.toString().endsWith(".class"));
    }

    private Compiler.Visible visible(Path classes) {
        Map<Path, Compiler.Visible> known = parent != null ? parent.visible : visible;
        return known == null ? Compiler.Visible.in(classes) : known.computeIfAbsent(classes, Compiler.Visible::in);
    }

    private Compiler.Visible upstream(List<Path> cp) {
        return Compiler.Visible.all(cp.stream().filter(Files::isDirectory).map(this::visible).toList());
    }

    private String jarStamp(Path jar) {
        Map<Path, String> known = parent != null ? parent.stamps : stamps;
        return known == null ? stamp(jar) : known.computeIfAbsent(jar, Builder::stamp);
    }

    private static String stamp(Path p) {
        try {
            return Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return "missing";
        }
    }

    /**
     * Content key of directory trees: relative names, sizes and modification times.
     */
    public static String treeKey(List<Path> dirs) {
        return treeKey(dirs, f -> true);
    }

    private static String treeKey(List<Path> dirs, Predicate<Path> counts) {
        Hash h = new Hash();
        for (Path d : dirs) {
            for (Path f : Fs.files(d, null)) {
                if (!counts.test(f)) continue;
                try {
                    h.add(Fs.slash(d.relativize(f)) + " " + Files.size(f)
                            + " " + Files.getLastModifiedTime(f).toMillis());
                } catch (IOException e) {
                    h.add(f.toString());
                }
            }
        }
        return h.hex();
    }

    /**
     * True for internal implementation modules, which a bundle loads in their own isolated class loader.
     */
    private boolean isolatedPkg(Graph.Pkg p) {
        if (p.kind == Graph.Kind.GIT) return !GitModule.locate(DepKey.parse(p.id), p.commit).isPublic();
        if (p.kind == Graph.Kind.LOCAL) {
            Project.Module mod = project.module(p.id.substring("workspace:".length()));
            return mod != null && !mod.isPublic();
        }
        return false;
    }

    /**
     * Jars of a package, packaging the project's own modules as jars.
     */
    private List<Path> bundleJars(String id, Project.Module consumer) {
        Graph.Pkg p = graph.get(id);
        if (p != null && p.kind == Graph.Kind.LOCAL)
            return List.of(jar(project.module(id.substring("workspace:".length()))));
        return paths(id, consumer);
    }

    /**
     * Builds {@code dist/<artifactName>-<version>-bundle.jar} as one flat jar: the module's classes and resources with
     * those of every runtime dependency merged in (dev dependencies, which the platform provides, stay out).
     * This is what plugins for platforms that load jars themselves (Paper, Velocity, ...) need, and what a
     * module without a main bundles to.
     */
    public Path flatBundle(Project.Module m) {
        return locked(() -> flatBundleNow(m));
    }

    private Path flatBundleNow(Project.Module m) {
        Path appJar = jar(m);
        List<Path> inputs = new ArrayList<>();
        inputs.add(appJar);
        Map<Path, String> packageOf = new HashMap<>();
        for (String id : graph.closure(ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME), Graph.Walk.RUNTIME)) {
            for (Path j : bundleJars(id, m)) {
                inputs.add(j);
                packageOf.putIfAbsent(j, id);
            }
        }
        inputs = Compiler.distinct(inputs);
        Map<String, String> attrs = new LinkedHashMap<>();
        if (!m.manifest.mains.isEmpty())
            attrs.put("Main-Class", m.manifest.mains.getOrDefault("main", m.manifest.mains.values().iterator().next()));
        attrs.put("Implementation-Title", m.name());
        attrs.put("Implementation-Version", m.version());
        Path out = bundlePath(m);
        Manifest.Minify minify = m.manifest.minify;
        if (minify != null && minify.includeIgnored())
            Log.warn(m.manifest.file.getFileName() + ": minify.include is ignored because minify.exclude is set");
        Hash h = new Hash()
                .add("flat-v1")
                .add(Jars.FORMAT)
                .add(attrs.toString())
                .add(new TreeMap<>(m.manifest.relocate).toString())
                .add("minify " + minify + (minify == null ? "" : " " + m.manifest.mains.values()));
        for (Path in : inputs)
            h.add(in.getFileName().toString()).add(Files.isDirectory(in) ? treeKey(List.of(in)) : Hash.sha256(in));
        String key = h.hex();
        Path stamp = m.cacheDir().resolve("bundle.key");
        if (Files.exists(out) && Files.exists(stamp) && Fs.read(stamp).equals(key)) {
            Log.step(
                    "Up to date",
                    m.dir.relativize(out) + Log.dim(" (" + (inputs.size() - 1) + " dependencies merged)")
            );
            return out;
        }
        Minifier minifier = null;
        if (minify != null) {
            List<Path> in = inputs;
            List<String> roots = new ArrayList<>(m.manifest.mains.values());
            minifier = new Minifier(
                    (index, cls) -> index > 0 && minifiable(minify, packageOf.get(in.get(index)), cls),
                    roots
            );
        }
        int entries = Jars.merge(out, inputs, attrs, new Relocator(m.manifest.relocate), minifier);
        Fs.write(stamp, key);
        String minified = minifier == null ? "" : ", " + minifier.removed() + " unused classes removed";
        Log.step(
                "Bundled",
                m.dir.relativize(out)
                        + Log.dim(" (flat: " + (inputs.size() - 1) + " dependencies merged" + minified + ", " + entries
                                + " files)")
        );
        return out;
    }

    /**
     * Whether minify may drop a class of the package {@code id}: {@code cls} is its internal name before relocation.
     * The project's own workspace modules are never minified, as their classes may be an API others use.
     */
    static boolean minifiable(Manifest.Minify minify, String id, String cls) {
        if (id != null && id.startsWith("workspace:")) return false;
        if (!minify.exclude().isEmpty()) return !matches(minify.exclude(), id, cls);
        if (!minify.include().isEmpty()) return matches(minify.include(), id, cls);
        return true;
    }

    private static boolean matches(List<String> rules, String id, String cls) {
        String dotted = cls.replace('/', '.');
        for (String rule : rules) {
            if (rule.indexOf(':') >= 0) {
                if (id != null && Graph.excluded(id, Set.of(rule))) return true;
            } else if (dotted.startsWith(rule + ".")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds {@code dist/<artifactName>-<version>-bundle.jar}: the app and its dependencies as nested jars, with each
     * internal implementation module (and the dependencies only it uses) in its own child-first class loader.
     * No shading; runs with {@code java -jar}.
     */
    public void bundle(Project.Module m) {
        Map<String, String> mains = m.manifest.mains;
        if (mains.isEmpty()) throw m.manifest.noMain("so it cannot be bundled");
        locked(() -> bundleNow(m, mains));
    }

    private Path bundleNow(Project.Module m, Map<String, String> mains) {
        String main = mains.getOrDefault("main", mains.values().iterator().next());
        Path appJar = jar(m);
        List<Graph.Edge> roots = ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME);
        Set<String> isolated = new TreeSet<>();
        for (String id : graph.closure(roots, Graph.Walk.RUNTIME)) {
            Graph.Pkg p = graph.get(id);
            if (p != null && isolatedPkg(p)) isolated.add(id);
        }
        List<String> shared = graph.closure(roots, Graph.Walk.RUNTIME, isolated);

        Path stage = m.cacheDir().resolve("bundle");
        Fs.deleteTree(stage);
        Path lib = stage.resolve("META-INF/jpm/lib");
        Hash id = new Hash().add(BundleLauncher.LAUNCHER).add(main);
        List<String> sharedNames = new ArrayList<>();
        int n = 0;
        List<Path> sharedJars = new ArrayList<>();
        sharedJars.add(appJar);
        for (String sid : shared) sharedJars.addAll(bundleJars(sid, m));
        for (Path j : Compiler.distinct(sharedJars)) {
            String name = "shared/" + String.format(Locale.ROOT, "%03d-", n++) + j.getFileName();
            copy(j, lib.resolve(name));
            sharedNames.add("lib/" + name);
            id.add(name).add(Hash.sha256(j));
        }
        Properties props = new Properties();
        props.setProperty("main", main);
        props.setProperty("shared", String.join(",", sharedNames));
        List<String> isoNames = new ArrayList<>();
        Set<String> sharedSet = new HashSet<>(shared);
        for (String iso : isolated) {
            String name = Patches.safeName(iso);
            isoNames.add(name);
            Set<String> otherIsolated = new TreeSet<>(isolated);
            otherIsolated.remove(iso);
            List<String> own = new ArrayList<>();
            for (String x : graph.closure(
                    List.of(new Graph.Edge(iso, false, Set.of())),
                    Graph.Walk.RUNTIME,
                    otherIsolated
            )) {
                if (!sharedSet.contains(x)) own.add(x);
            }
            Set<String> api = new TreeSet<>();
            for (Graph.Pkg p : graph.pkgs.values()) {
                if (p.deps.containsKey(iso) && !isolated.contains(p.id)) {
                    for (Path j : bundleJars(p.id, m)) api.addAll(packagesOf(j));
                }
            }
            List<String> jars = new ArrayList<>();
            int k = 0;
            for (String x : own) {
                for (Path j : bundleJars(x, m)) {
                    String jn = name + "/" + String.format(Locale.ROOT, "%03d-", k++) + j.getFileName();
                    copy(j, lib.resolve(jn));
                    jars.add("lib/" + jn);
                    id.add(jn).add(Hash.sha256(j));
                }
            }
            props.setProperty("isolated." + name + ".jars", String.join(",", jars));
            props.setProperty("isolated." + name + ".api", String.join(",", api));
            id.add(name).add(String.join(",", api));
        }
        props.setProperty("isolated", String.join(",", isoNames));
        props.setProperty("id", m.name() + "-" + m.version() + "-" + id.hex().substring(0, 16));
        StringBuilder text = new StringBuilder("# Generated by jpm: layout of this bundle\n");
        for (String k : new TreeSet<>(props.stringPropertyNames()))
            text.append(k).append('=').append(props.getProperty(k)).append('\n');
        Fs.write(stage.resolve("META-INF/jpm/bundle.properties"), text.toString());

        Jdk jdk = jdk(m.manifest);
        int release = Math.max(8, release(m.manifest, jdk));
        Path launcherSrc = m.cacheDir().resolve("bundle-launcher/src");
        Fs.writeIfChanged(
                launcherSrc.resolve(BundleLauncher.PACKAGE.replace('.', '/') + "/Launcher.java"),
                BundleLauncher.LAUNCHER
        );
        Path launcherClasses = m.cacheDir().resolve("bundle-launcher/classes");
        Compiler.compile(new Compiler.Request(
                "bundle launcher",
                jdk,
                release,
                List.of(launcherSrc),
                List.of(),
                List.of(),
                launcherClasses,
                m.cacheDir().resolve("bundle-launcher/state.json"),
                List.of("-nowarn"),
                "launcher"
        ));

        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("Main-Class", BundleLauncher.PACKAGE + ".Launcher");
        attrs.put("Implementation-Title", m.name());
        attrs.put("Implementation-Version", m.version());
        Path out = bundlePath(m);
        Jars.write(out, List.of(stage, launcherClasses), attrs);
        Log.step(
                "Bundled",
                m.dir.relativize(out)
                        + Log.dim(" (" + sharedNames.size() + " shared jars"
                                + (isolated.isEmpty() ? "" : ", isolated: " + String.join(", ", isolated)) + ")")
        );
        return out;
    }

    private static void copy(Path from, Path to) {
        try {
            Files.createDirectories(to.getParent());
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw JpmException.io("Could not copy " + from, e);
        }
    }

    /**
     * Java packages that have classes in a jar.
     */
    static Set<String> packagesOf(Path jar) {
        Set<String> out = new TreeSet<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            var en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (!n.endsWith(".class") || n.startsWith("META-INF/")) continue;
                int slash = n.lastIndexOf('/');
                out.add(slash < 0 ? "" : n.substring(0, slash).replace('/', '.'));
            }
        } catch (IOException e) {
            throw JpmException.archive("Could not read", jar, e);
        }
        return out;
    }

    private Path mavenJar(Graph.Pkg p, Project.Module consumer) {
        Path jar =
                p.artifact != null ? p.artifact : repo.require(p.group(), p.name(), p.version, p.classifier(), "jar");
        Manifest owner = patchOwner(p.id);
        if (owner == null) return jar;
        Path patch = owner.dir().resolve(owner.patches.get(p.id));
        if (!Files.exists(patch))
            throw owner.error(
                    "patches",
                    p.id,
                    "the patch file " + owner.patches.get(p.id) + " of " + p.id + " does not exist"
            );
        Manifest.PatchOptions options = owner.patchOptions.get(p.id);
        List<Path> patchDeps = new ArrayList<>();
        if (options != null && !options.dependencies().isEmpty()) {
            List<Graph.Edge> roots = new ArrayList<>();
            for (Manifest.Dependency d : options.dependencies())
                roots.add(new Graph.Edge(ResolveInputs.idOf(d.key()), false, d.exclusions()));
            for (String id : graph.closure(roots, Graph.Walk.ALL)) {
                if (graph.get(id) == null)
                    throw new JpmException("Patch dependency " + id + " of " + p.id + " is not resolved")
                            .withHint("run `jpm install`");
                patchDeps.addAll(paths(id, consumer));
            }
        }
        Hash keyHash = new Hash().add(Hash.sha256(jar)).add(Hash.sha256(Fs.read(patch)));
        if (options != null) {
            keyHash.add("release " + options.release());
            for (Path d : patchDeps) keyHash.add(Files.isDirectory(d) ? d.toString() : Hash.sha256(d));
        }
        String key = keyHash.hex().substring(0, 24);
        Path out = Fs.home()
                .resolve("patched")
                .resolve(key)
                .resolve(p.name() + "-" + p.version + (p.classifier() != null ? "-" + p.classifier() : "")
                        + "-patched.jar");
        if (Files.exists(out)) return out;
        return BuildLock.hold(
                out.getParent().resolveSibling(key + ".lock"),
                p.id + " " + p.version + " with its patch",
                () -> Files.exists(out) ? out : patchedJar(p, consumer, jar, owner, patch, options, patchDeps, key, out)
        );
    }

    private Path patchedJar(
            Graph.Pkg p,
            Project.Module consumer,
            Path jar,
            Manifest owner,
            Path patch,
            Manifest.PatchOptions options,
            List<Path> patchDeps,
            String key,
            Path out
    ) {
        Log.step("Patching", p.id + " " + p.version);
        Path sources = repo.fetch(p.group(), p.name(), p.version, "sources", "jar");
        if (sources == null)
            throw owner.error(
                    "patches",
                    p.id,
                    p.id + " " + p.version + " has no sources jar, so the patch cannot be applied"
            );
        Path work = out.getParent().resolve("src");
        Fs.deleteTree(work);
        Jars.extract(sources, work);
        Patches.apply(work, patch, p.id, p.version);
        Set<String> touched = Patches.touched(patch);
        List<Path> javaFiles = new ArrayList<>();
        Path overlay = out.getParent().resolve("overlay");
        Fs.deleteTree(overlay);
        Fs.mkdirs(overlay);
        Set<String> dropPrefixes = new LinkedHashSet<>();
        for (String t : touched) {
            Path f = work.resolve(t);
            if (t.endsWith(".java")) {
                if (Files.exists(f)) javaFiles.add(f);
                dropPrefixes.add(t.substring(0, t.length() - 5));
            } else if (Files.exists(f)) {
                Fs.write(overlay.resolve(t), "");
                try {
                    Files.copy(f, overlay.resolve(t), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw JpmException.io("Could not copy " + f, e);
                }
            }
        }
        if (!javaFiles.isEmpty()) {
            List<Graph.Edge> self = List.of(new Graph.Edge(p.id, false, Set.of()));
            List<Path> deps = new ArrayList<>();
            for (String id : graph.closure(self, Graph.Walk.ALL))
                if (!id.equals(p.id)) deps.addAll(paths(id, consumer));
            deps.addAll(patchDeps);
            deps = Compiler.distinct(deps);
            Jdk jdk = consumer != null ? jdk(consumer.manifest) : Toolchain.require(JavaSpec.any());
            int own = classRelease(jar);
            int release = Math.max(8, Math.min(jdk.major(), own));
            if (options != null && options.release() != null) {
                if (options.release() < own) {
                    throw owner.error(
                            "patches",
                            p.id,
                            "patches." + p.id + ".release is " + options.release() + ", lower than " + p.id
                                    + "'s own bytecode level (" + own + ")"
                    );
                }
                if (options.release() > jdk.major()) {
                    throw owner.error(
                            "patches",
                            p.id,
                            "patches." + p.id + ".release is " + options.release() + ", newer than the JDK " + jdk.id()
                                    + "; set \"java\" to " + options.release() + " or later"
                    );
                }
                release = options.release();
            }
            Path srcRoot = out.getParent().resolve("changed");
            Fs.deleteTree(srcRoot);
            for (Path f : javaFiles) {
                Path rel = work.relativize(f);
                Path target = srcRoot.resolve(rel.toString());
                Fs.mkdirs(target.getParent());
                try {
                    Files.copy(f, target);
                } catch (IOException e) {
                    throw JpmException.io("Could not copy " + f, e);
                }
            }
            String module = jdk.major() >= 9 ? Modules.descriptorName(jar) : null;
            List<Path> cp = new ArrayList<>();
            List<String> extra = new ArrayList<>(List.of("-nowarn"));
            if (module != null) {
                extra.add("--patch-module");
                extra.add(module + "=" + srcRoot + File.pathSeparator + jar);
                if (Files.exists(srcRoot.resolve("module-info.java"))) {
                    cp.addAll(deps);
                } else {
                    List<Path> mp = new ArrayList<>();
                    mp.add(jar);
                    mp.addAll(deps);
                    extra.add("--module-path");
                    extra.add(Compiler.join(mp));
                }
            } else {
                cp.add(jar);
                cp.addAll(deps);
            }
            try {
                Compiler.compile(new Compiler.Request(
                        "patch " + p.id,
                        jdk,
                        release,
                        List.of(srcRoot),
                        cp,
                        List.of(),
                        overlay,
                        out.getParent().resolve("state.json"),
                        extra,
                        key
                ));
            } catch (JpmException e) {
                String hint = options == null || options.dependencies().isEmpty()
                        ? "\nIf the patched classes use other libraries, list them in the patch's \"dependencies\": "
                                + "\"patches\": { \"" + p.id + "\": { \"file\": \"" + owner.patches.get(p.id)
                                + "\", \"dependencies\": { ... } } }"
                        : "";
                String rel = (options == null || options.release() == null) && release < jdk.major()
                        ? "\nThe patched classes are compiled for Java " + release + " (" + p.id
                                + "'s own level); for newer language"
                                + " features set the patch's \"release\"."
                        : "";
                throw e.withMessage(e.getMessage() + hint + rel);
            }
        }
        Jars.rewrite(jar, out, name -> {
            for (String d : dropPrefixes) {
                if (name.equals(d + ".class") || (name.startsWith(d + "$") && name.endsWith(".class"))) return true;
            }
            return false;
        }, overlay);
        return out;
    }

    private void checkTargets(Project.Module m, boolean tests, Jdk jdk, int release) {
        Set<String> compiled = new LinkedHashSet<>();
        Set<String> shipped = new LinkedHashSet<>();
        Set<String> processors = new LinkedHashSet<>();
        if (tests) {
            compiled.addAll(graph.closure(ResolveInputs.rootEdges(m, Manifest.Scope.TEST), Graph.Walk.COMPILE));
        } else {
            List<Graph.Edge> procEdges = new ArrayList<>();
            List<Graph.Edge> devApis = new ArrayList<>();
            for (Graph.Edge e : ResolveInputs.rootEdges(m, Manifest.Scope.DEV))
                (isProcessor(e.target(), m) ? procEdges : devApis).add(e);
            List<Graph.Edge> runtime = ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME);
            compiled.addAll(graph.closure(runtime, Graph.Walk.COMPILE));
            compiled.addAll(graph.closure(devApis, Graph.Walk.COMPILE));
            shipped.addAll(graph.closure(runtime, Graph.Walk.RUNTIME));
            processors.addAll(graph.closure(procEdges, Graph.Walk.ALL));
        }
        Set<String> all = new LinkedHashSet<>(compiled);
        all.addAll(shipped);
        all.addAll(processors);
        Hash h = new Hash().add(release + " " + jdk.major());
        for (String id : compiled) h.add("c " + id);
        for (String id : shipped) h.add("s " + id);
        for (String id : processors) h.add("p " + id);
        for (String id : all) h.add(id + " " + packageStamp(id, m));
        Path stampFile = m.cacheDir().resolve(tests ? "test-targets.key" : "targets.key");
        String stamp = h.hex();
        if (Files.isRegularFile(stampFile)) {
            List<String> cached = Fs.read(stampFile).lines().toList();
            if (!cached.isEmpty() && cached.getFirst().equals(stamp)) {
                for (String w : cached.subList(1, cached.size())) {
                    int tab = w.indexOf('\t');
                    Log.warn(w.substring(tab + 1), m.manifest.file, Integer.parseInt(w.substring(0, tab)));
                }
                return;
            }
        }
        List<Path> jars = new ArrayList<>();
        for (String id : all) jars.addAll(jars(id, m));
        JavaVersions.find(jars);
        Map<String, Integer> needs = new LinkedHashMap<>();
        for (String id : all) needs.put(id, packageRelease(id, m));
        for (String id : compiled) {
            if (needs.get(id) > jdk.major())
                throw newerTarget(
                        m,
                        id,
                        needs.get(id),
                        jdk.major(),
                        m.name() + " compiles with JDK " + jdk.major(),
                        "\"java\""
                )
                        .error();
        }
        for (String id : processors) {
            if (needs.get(id) > jdk.major())
                throw newerTarget(
                        m,
                        id,
                        needs.get(id),
                        jdk.major(),
                        m.name() + " runs its annotation processors on JDK " + jdk.major(),
                        "\"java\""
                )
                        .error();
        }
        StringBuilder out = new StringBuilder(stamp);
        for (String id : shipped) {
            int n = needs.get(id);
            if (n <= release) continue;
            String field = m.manifest.target != null ? "\"target\"" : "\"java\"";
            String range = n - 1 == release ? "Java " + release : "Java " + release + " to " + (n - 1);
            Newer w = newerTarget(
                    m,
                    id,
                    n,
                    release,
                    m.name() + " targets Java " + release + ", so it fails to load on " + range,
                    field
            );
            String text = w.msg() + " (" + w.hint() + ")";
            Log.warn(text, m.manifest.file, w.line());
            out.append('\n').append(w.line()).append('\t').append(text);
        }
        Fs.write(stampFile, out.toString());
    }

    private boolean isProcessor(String id, Project.Module m) {
        return processors.computeIfAbsent(id, k -> hasProcessor(k, m));
    }

    private boolean hasProcessor(String id, Project.Module m) {
        Graph.Pkg p = graph.get(id);
        if (p == null || p.kind == Graph.Kind.LOCAL) return false;
        for (Path jar : paths(id, m)) {
            if (!Files.isRegularFile(jar)) continue;
            try (ZipFile zf = new ZipFile(jar.toFile())) {
                if (zf.getEntry("META-INF/services/javax.annotation.processing.Processor") != null) return true;
            } catch (IOException ignored) {
            }
        }
        return false;
    }

    private String packageStamp(String id, Project.Module m) {
        Graph.Pkg p = graph.get(id);
        if (p == null) return "-";
        if (p.kind == Graph.Kind.LOCAL)
            return "target " + project.module(id.substring("workspace:".length())).manifest.targetMajor();
        StringBuilder b = new StringBuilder();
        for (Path jar : paths(id, m)) b.append(jar).append(' ').append(jarStamp(jar)).append(' ');
        return b.toString();
    }

    private int packageRelease(String id, Project.Module m) {
        Graph.Pkg p = graph.get(id);
        if (p == null) return 0;
        if (p.kind == Graph.Kind.LOCAL) {
            Integer t = project.module(id.substring("workspace:".length())).manifest.targetMajor();
            return t == null ? 0 : t;
        }
        return jars(id, m).stream().mapToInt(JavaVersions::of).max().orElse(0);
    }

    private List<Path> jars(String id, Project.Module m) {
        Graph.Pkg p = graph.get(id);
        if (p == null || p.kind == Graph.Kind.LOCAL) return List.of();
        return paths(id, m).stream().filter(Files::isRegularFile).toList();
    }

    private record Newer(String msg, String hint, int line, Path file) {
        JpmException error() {
            JpmException e = line > 0 ? JpmException.at(file, line, msg) : new JpmException(msg);
            return e.withHint(hint);
        }
    }

    private Newer newerTarget(Project.Module m, String id, int needs, int level, String what, String field) {
        Graph.Pkg p = graph.get(id);
        String name = p.kind == Graph.Kind.LOCAL || p.version == null ? id : id + " " + p.version;
        String msg = name + " is compiled for Java " + needs + ", but " + what;
        String raise = "set " + field + " to " + needs + " or newer";
        for (Manifest.Dependency d : m.manifest.dependencies) {
            if (ResolveInputs.idOf(d.key()).equals(id) && d.line() > 0)
                return new Newer(
                        msg,
                        raise + ", or use a version of " + id + " that runs on Java " + level,
                        d.line(),
                        m.manifest.file
                );
        }
        Map<String, Collection<Graph.Edge>> roots = new LinkedHashMap<>();
        for (Manifest.Scope s : Manifest.Scope.values())
            roots.put(m.name() + " (" + s.key + ")", ResolveInputs.rootEdges(m, s));
        List<List<String>> paths = graph.paths(roots, id);
        if (paths.isEmpty()) return new Newer(msg, raise, 0, m.manifest.file);
        List<String> path = paths.getFirst();
        return new Newer(
                msg + "; it comes in through " + String.join(" > ", path),
                raise + ", or use a version of " + path.get(1) + " that needs no newer Java than " + level,
                0,
                m.manifest.file
        );
    }

    /**
     * Bytecode level of the first class in a jar (e.g. 52 gives 8).
     */
    private static int classRelease(Path jar) {
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            var en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class") || e.getName().startsWith("META-INF/")) continue;
                try (InputStream in = zf.getInputStream(e)) {
                    byte[] h = in.readNBytes(8);
                    return ((h[6] & 0xff) << 8 | (h[7] & 0xff)) - 44;
                }
            }
        } catch (IOException ignored) {
        }
        return 8;
    }

    private Manifest patchOwner(String id) {
        for (Project.Module m : project.modules)
            if (m.manifest.patches.containsKey(id)) return m.manifest;
        if (project.root.patches.containsKey(id)) return project.root;
        return null;
    }

    private Path buildGit(Graph.Pkg p) {
        GitAhead ahead = parent == null ? gitAhead : parent.gitAhead;
        if (ahead != null) {
            GitAhead.Build started = ahead.of(this, p.id);
            if (started != null) return ahead.await(started);
            ahead.finish(p.id);
        }
        if (!building.add(p.id)) throw new JpmException("Dependency cycle through " + p.id);
        try {
            GitModule mod = GitModule.locate(DepKey.parse(p.id), p.commit);
            Path src = mod.checkout();

            Manifest owner = patchOwner(p.id);
            String patchHash = "";
            if (owner != null) {
                Path patch = owner.dir().resolve(owner.patches.get(p.id));
                patchHash = Hash.sha256(Fs.read(patch));
                Path patched = Fs.home()
                        .resolve("git-patched")
                        .resolve(Patches.safeName(p.id))
                        .resolve(p.commit.substring(0, 12) + "-" + patchHash.substring(0, 12));
                if (!Files.isDirectory(patched.resolve(".jpm-complete"))) {
                    Log.step("Patching", p.id + " " + p.version);
                    Patches.applyTo(src, patched, patch, p.id, p.version);
                    Fs.mkdirs(patched.resolve(".jpm-complete"));
                }
                src = patched;
            }

            List<Graph.Edge> edges = new ArrayList<>(p.deps.values());
            List<Path> cp = new ArrayList<>();
            for (String id : graph.closure(edges, Graph.Walk.COMPILE)) cp.addAll(paths(id, null));
            List<Manifest.Dependency> devDeps = mod.manifest().deps(Manifest.Scope.DEV);

            Manifest topConsumer = project.root.isWorkspaceRoot() ? null : project.root;
            Map<String, Object> provided = null;
            for (Project.Module m : project.modules) {
                Map<String, Object> v = m.manifest.libraryDefines.get(p.id);
                if (v != null) {
                    provided = v;
                    topConsumer = m.manifest;
                    break;
                }
            }
            if (topConsumer == null && !project.modules.isEmpty()) topConsumer = project.modules.getFirst().manifest;
            List<Defines.Value> defs = Defines.resolve(mod.manifest(), p.id, provided, topConsumer, env);

            Manifest consumerManifest = project.modules.getFirst().manifest;
            Jdk jdk = jdk(buildJdkManifest(mod.manifest(), consumerManifest));
            Integer t = mod.manifest().targetMajor();
            int release = t == null ? jdk.major() : t;
            if (release > jdk.major()) {
                throw new JpmException(p.id + " targets Java " + release + ", but this project builds with " + jdk.id())
                        .withHint("set \"java\" to \"" + release + "\" or newer");
            }

            Hash kh = new Hash()
                    .add(Jars.FORMAT)
                    .add(p.id)
                    .add(p.commit)
                    .add(patchHash)
                    .add(jdk.id())
                    .add(Integer.toString(release));
            for (Defines.Value v : defs) kh.add(v.name() + "=" + v.value());
            String base = kh.hex();
            String artifact = DepKey.parse(p.id).mavenArtifact();
            Path builds = Fs.home().resolve("builds").resolve(Patches.safeName(p.id));
            List<Path> tools = devDeps.isEmpty() ? List.of() : cachedTools(p, devDeps);
            if (tools != null) {
                Path built = builds.resolve(gitKey(base, cp, tools)).resolve(artifact + "-" + p.version + ".jar");
                if (Files.exists(built)) return built;
            }
            List<Path> proc = devDeps.isEmpty() ? List.of() : buildToolClasspath(p, devDeps);
            String key = gitKey(base, cp, proc);
            cp.addAll(proc);
            cp = Compiler.distinct(cp);
            Path buildDir = builds.resolve(key);
            Path jar = buildDir.resolve(artifact + "-" + p.version + ".jar");
            if (Files.exists(jar)) return jar;
            Path sources = src;
            List<Path> classpath = cp, tooling = proc;
            return BuildLock.hold(buildDir.resolveSibling(key + ".lock"), p.id + " " + p.version, () -> Files.exists(
                    jar
            )
                    ? jar
                    : compileGit(p, mod, sources, buildDir, jar, jdk, release, defs, classpath, tooling, key));
        } finally {
            building.remove(p.id);
        }
    }

    private Path compileGit(
            Graph.Pkg p,
            GitModule mod,
            Path src,
            Path buildDir,
            Path jar,
            Jdk jdk,
            int release,
            List<Defines.Value> defs,
            List<Path> cp,
            List<Path> proc,
            String key
    ) {
        Runnable step = () -> Log.step(
                "Building",
                p.id + " " + p.version + Log.dim(" (" + p.commit.substring(0, 7) + ")")
        );
        if (said == null) step.run();
        else said.accept(step);
        List<Path> roots = new ArrayList<>();
        roots.addAll(mod.manifest().sourceDirs(src));
        if (!defs.isEmpty() || mod.manifest().defineClass != null) {
            String fqcn = Defines.className(mod.manifest());
            Path gen = buildDir.resolve("generated");
            boolean kotlinOnly = !mod.manifest().targets.isEmpty()
                    || mod.manifest().kotlin != null
                            && mod.manifest().sourceDirs(src).stream().noneMatch(d -> !Fs.files(d, ".java").isEmpty());
            Fs.write(
                    gen.resolve(fqcn.replace('.', '/') + (kotlinOnly ? ".kt" : ".java")),
                    kotlinOnly
                            ? Defines.kotlinSource(fqcn, defs, mod.manifest().name, p.version)
                            : Defines.source(fqcn, defs, mod.manifest().name, p.version)
            );
            roots.add(gen);
        }
        Path classes = buildDir.resolve("classes");
        Path kotlinOut = buildDir.resolve("kotlin-classes");
        KotlinCompiler.compile(
                this,
                new KotlinCompiler.Request(
                        p.id,
                        mod.manifest().name,
                        Fragments.ofMain(mod.manifest(), src, Manifest.KotlinTarget.JVM, roots),
                        jdk,
                        release,
                        roots,
                        mod.manifest().resourceDirs(src),
                        cp,
                        List.of(),
                        kotlinOut,
                        buildDir.resolve("kotlin-classes.key"),
                        null
                )
        );
        List<Path> javaCp = cp;
        if (Files.isDirectory(kotlinOut)) {
            javaCp = new ArrayList<>(cp);
            javaCp.addFirst(kotlinOut);
        }
        Compiler.Request request = new Compiler.Request(
                p.id,
                jdk,
                release,
                roots,
                javaCp,
                proc,
                classes,
                buildDir.resolve("state.json"),
                mod.manifest().javacArgs,
                key,
                mod.manifest().resourceDirs(src)
        );
        Compiler.compile(
                javac == null
                        ? request
                        : request.with(new Compiler.Runner(javac, text -> said.accept(() -> Log.tool(text))))
        );
        Resources.sync(
                Files.isDirectory(kotlinOut) ? List.of(kotlinOut) : List.of(),
                classes,
                buildDir.resolve("kotlin-classes.list")
        );
        Resources.sync(mod.manifest().resourceDirs(src), classes, buildDir.resolve("resources.list"));
        List<Path> dirs = new ArrayList<>();
        dirs.add(classes);
        Map<String, String> attrs = new LinkedHashMap<>();
        if (!mod.manifest().mains.isEmpty()) attrs.put("Main-Class", mod.manifest().mains.values().iterator().next());
        attrs.put("Implementation-Title", p.id);
        attrs.put("Implementation-Version", p.version);
        attrs.put("Git-Commit", p.commit);
        Jars.write(jar, dirs, attrs);
        return jar;
    }

    /**
     * Build-only dependencies of a Git dependency (its {@code dev} scope). They never reach this project's
     * classpath, so they are resolved on their own, preferring the versions in that repository's lockfile. The result
     * is kept for the commit (ADR 0007), when {@code project.lock} does not have it.
     */
    private List<Path> buildToolClasspath(Graph.Pkg p, List<Manifest.Dependency> devDeps) {
        List<Resolver.Root> roots = BuildTools.roots(p);
        String key = devKey(p, roots);
        ToolsAhead ahead = parent == null ? toolsAhead : parent.toolsAhead;
        if (ahead != null) ahead.await(key);
        Graph locked = BuildTools.locked(graph, p, roots);
        if (locked != null) return toolJars(locked, roots, Graph.Walk.ALL);
        try {
            Lockfile before = Lockfile.read(keptTools(p, key));
            if (before != null && key.equals(before.inputs)) return toolJars(before.graph, roots, Graph.Walk.ALL);
        } catch (JpmException e) {
            Log.debug("resolving the dev dependencies of " + p.id + " again: " + e.getMessage());
        }
        return jarsOf(resolveTools(p, roots, key), roots, Graph.Walk.ALL);
    }

    private Graph resolveTools(Graph.Pkg p, List<Resolver.Root> roots, String key) {
        Graph g = BuildTools.resolve(p, roots, repo, provided);
        String text = new Lockfile(key, g).render();
        Install.fetch(g, repo, provided);
        Fs.write(keptTools(p, key), text);
        return g;
    }

    /**
     * What {@link #buildToolClasspath} gives when all of it is in the cache, without comparing the jars with their locked
     * checksums, or null. Only good to find out whether the dependency is built already: nothing may run or read these.
     */
    private List<Path> cachedTools(Graph.Pkg p, List<Manifest.Dependency> devDeps) {
        List<Resolver.Root> roots = BuildTools.roots(p);
        Graph locked = BuildTools.locked(graph, p, roots);
        if (locked != null) return cached(locked) ? jarsOf(locked, roots, Graph.Walk.ALL) : null;
        String key = devKey(p, roots);
        try {
            Lockfile before = Lockfile.read(keptTools(p, key));
            if (before == null || !key.equals(before.inputs)) return null;
            return cached(before.graph) ? jarsOf(before.graph, roots, Graph.Walk.ALL) : null;
        } catch (JpmException e) {
            Log.debug("cannot tell the dev dependencies of " + p.id + " from the cache: " + e.getMessage());
            return null;
        }
    }

    /**
     * Whether all jars of a graph are downloaded; says of each package where its jar is.
     */
    private boolean cached(Graph tools) {
        for (Graph.Pkg t : tools.pkgs.values()) {
            if (t.kind != Graph.Kind.MAVEN) return false;
            if (!t.hasJar) continue;
            t.artifact = repo.local(t.group(), t.name(), t.version, t.classifier(), t.type);
            if (!Files.isRegularFile(t.artifact)) return false;
        }
        return true;
    }

    private static Path keptTools(Graph.Pkg p, String key) {
        return Fs.home()
                .resolve("builds")
                .resolve(Patches.safeName(p.id))
                .resolve("dev-" + key.substring(0, 24) + ".jsonc");
    }

    private String gitKey(String base, List<Path> cp, List<Path> tools) {
        List<Path> all = new ArrayList<>(cp);
        all.addAll(tools);
        Hash h = new Hash().add(base);
        for (Path c : Compiler.distinct(all))
            h.add(c.toString()).add(Files.isDirectory(c) ? visible(c).hash() : jarStamp(c));
        return h.hex().substring(0, 24);
    }

    /**
     * Everything the versions of a Git dependency's dev dependencies follow from, besides what is published.
     */
    private String devKey(Graph.Pkg p, List<Resolver.Root> roots) {
        Hash h = new Hash().add("dev-v1").add(p.id).add(p.commit).add(Profiles.Context.current().jdk());
        for (String r : repo.repositories()) h.add(r);
        for (Resolver.Root r : roots)
            h.add(r.key().toString()).add(String.valueOf(r.spec())).add(new TreeSet<>(r.exclusions()).toString());
        return h.hex();
    }

    /**
     * Resolves and fetches a standalone set of dependencies, returning their jars as {@code walk} reaches them.
     */
    public List<Path> resolveTool(List<Resolver.Root> roots, Graph prev, Graph.Walk walk) {
        return toolJars(new Resolver(roots, repo, prev).with(provided).resolve(), roots, walk);
    }

    private List<Path> toolJars(Graph g, List<Resolver.Root> roots, Graph.Walk walk) {
        Install.fetch(g, repo, provided);
        return jarsOf(g, roots, walk);
    }

    private List<Path> jarsOf(Graph g, List<Resolver.Root> roots, Graph.Walk walk) {
        List<Graph.Edge> edges = new ArrayList<>();
        for (Resolver.Root r : roots) edges.add(new Graph.Edge(ResolveInputs.idOf(r.key()), false, Set.of()));
        Builder sub = new Builder(project, g, repo, Env.Mode.PRODUCTION);
        List<Path> out = new ArrayList<>();
        for (String id : g.closure(edges, walk)) out.addAll(sub.paths(id, null));
        return out;
    }
}
