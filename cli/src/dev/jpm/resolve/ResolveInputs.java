package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.Http;
import dev.jpm.util.JpmException;
import dev.jpm.version.VersionSpecs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * What resolution starts from: each module's root edges, the hash of everything that feeds resolution, and package ids.
 */
public final class ResolveInputs {
    private static final String KOTLIN_TEST = "org.jetbrains.kotlin:kotlin-test";

    private ResolveInputs() {
    }

    /**
     * JUnit added to tests when no test framework is declared.
     */
    public static final String JUNIT_JUPITER = "org.junit.jupiter:junit-jupiter";

    /**
     * The JUnit version added to tests when no test framework is declared: JUnit 6, which needs Java 17.
     */
    public static final String JUNIT_VERSION = "6.1.3";

    /**
     * The JUnit version added instead for a module that targets a Java older than 17.
     */
    public static final String JUNIT_5_VERSION = "5.14.5";

    /**
     * The JUnit version added to a module's tests when it declares no test framework.
     */
    public static String junitVersion(Manifest m) {
        Integer target = m.targetMajor();
        return target != null && target < 17 ? JUNIT_5_VERSION : JUNIT_VERSION;
    }

    /**
     * The manifests that may hold patches, by the id their patch dependencies are requested from.
     */
    static Map<String, Manifest> patchManifests(Project project) {
        Map<String, Manifest> out = new LinkedHashMap<>();
        if (project.root.isWorkspaceRoot()) out.put("workspace root", project.root);
        for (Project.Module m : project.modules) out.put(m.id(), m.manifest);
        return out;
    }

    /**
     * Effective dependencies of a module on the JVM, including implicit ones (JUnit for tests, not for an empty folder:
     * Git does not keep it, and the lockfile has to fit a clone); none for a module that is not built for it.
     */
    public static List<Manifest.Dependency> effectiveDeps(Project.Module m) {
        if (!m.manifest.jvm()) return List.of();
        List<Manifest.Dependency> deps = new ArrayList<>(m.manifest.dependencies);
        boolean hasTests = m.testDirs().stream().anyMatch(d -> !Fs.files(d, null).isEmpty());
        boolean hasFramework = deps.stream().anyMatch(d -> d.scope() == Manifest.Scope.TEST
                && d.key().isMaven()
                && (d.key().group().startsWith("org.junit")
                        || d.key().group().equals("junit")
                        || d.key().group().equals("org.testng")
                        || d.key().group().startsWith("io.kotest")
                        || d.key().group().startsWith("net.jqwik")));
        if (hasTests && !hasFramework) {
            deps.add(new Manifest.Dependency(
                    DepKey.parse(JUNIT_JUPITER),
                    junitVersion(m.manifest),
                    Manifest.Scope.TEST,
                    0
            ));
        }
        return deps;
    }

    /**
     * A hash of everything that feeds resolution; the lockfile is reused while it matches.
     */
    public static String inputs(Project project) {
        Hash h = new Hash().add("v1");
        for (String r : project.repositories()) h.add("repo " + r);
        if (project.root.java != null) h.add("java " + project.root.java);
        for (Project.Module m : project.modules) {
            h.add("module " + m.name() + (m.manifest.isolated ? " isolated" : ""));
            for (Manifest.Dependency d : effectiveDeps(m)) {
                h.add(d.scope().key + " " + d.key() + " " + d.spec() + " " + d.exclusions()
                        + (d.runtimeOnly() ? " rt" : ""));
            }
            for (Manifest.KotlinTarget t : m.manifest.otherTargets()) {
                h.add("target " + t.name());
                for (Manifest.Dependency d : targetDeps(m, t.name()))
                    h.add(d.key() + " " + d.spec() + " " + d.exclusions());
                for (Manifest.Dependency d : targetTestDeps(m, t.name()))
                    h.add("test " + d.key() + " " + d.spec() + " " + d.exclusions());
            }
        }
        for (Manifest.ExtensionDecl d : project.root.declaredExtensions) h.add("extension " + d.key() + " " + d.spec());
        for (Map.Entry<String, Manifest> e : patchManifests(project).entrySet()) {
            for (Map.Entry<String, Manifest.PatchOptions> po : e.getValue().patchOptions.entrySet()) {
                for (Manifest.Dependency d : po.getValue().dependencies()) {
                    h.add("patch " + e.getKey() + " " + po.getKey() + " " + d.key() + " " + d.spec()
                            + " " + d.exclusions());
                }
            }
        }
        return h.hex().substring(0, 32);
    }

    /**
     * Root edges of a module for one scope. Workspace siblings map to their LOCAL packages.
     */
    public static List<Graph.Edge> rootEdges(Project.Module m, Manifest.Scope scope) {
        List<Graph.Edge> out = new ArrayList<>();
        for (Manifest.Dependency d : effectiveDeps(m)) {
            if (d.scope() != scope) continue;
            out.add(new Graph.Edge(idOf(d.key()), d.runtimeOnly(), d.exclusions()));
        }
        return out;
    }

    /**
     * What a module uses in a Kotlin target other than the JVM; none for a module that is not built for it.
     */
    public static List<Manifest.Dependency> targetDeps(Project.Module m, String target) {
        if (!m.manifest.builds(target)) return List.of();
        return m.manifest.dependencies(target)
                .stream()
                .filter(d -> d.scope() == Manifest.Scope.RUNTIME)
                .toList();
    }

    /**
     * What the tests of a module use in a Kotlin target other than the JVM, besides {@link #targetDeps}: the target's
     * {@code "test"}, and kotlin-test when there are tests and neither names it.
     */
    public static List<Manifest.Dependency> targetTestDeps(Project.Module m, String target) {
        if (!m.manifest.builds(target)) return List.of();
        List<Manifest.Dependency> out = new ArrayList<>(m.manifest.targets.get(target)
                .dependencies()
                .stream()
                .filter(d -> d.scope() == Manifest.Scope.TEST)
                .toList());
        DepKey library = DepKey.parse(KOTLIN_TEST);
        if (hasTests(m, target)
                && Stream.concat(out.stream(), targetDeps(m, target).stream())
                        .noneMatch(d -> d.key().equals(library)))
            out.add(new Manifest.Dependency(library, m.manifest.kotlin.version(), Manifest.Scope.TEST, 0));
        return out;
    }

    /**
     * Whether a module has Kotlin tests for a target other than the JVM.
     */
    public static boolean hasTests(Project.Module m, String target) {
        return m.manifest.builds(target)
                && m.manifest.testSourceDirs(m.dir, target).stream().anyMatch(d -> !Fs.files(d, ".kt").isEmpty());
    }

    /**
     * The edges of {@link #targetTestDeps}.
     */
    public static List<Graph.Edge> targetTestEdges(Project.Module m, String target) {
        return targetTestDeps(m, target)
                .stream()
                .map(d -> new Graph.Edge(idOf(d.key()), d.runtimeOnly(), d.exclusions()))
                .toList();
    }

    /**
     * The edges of {@link #targetDeps}: what a module's build for the target starts from.
     */
    public static List<Graph.Edge> targetEdges(Project.Module m, String target) {
        return targetDeps(m, target)
                .stream()
                .map(d -> new Graph.Edge(idOf(d.key()), d.runtimeOnly(), d.exclusions()))
                .toList();
    }

    /**
     * The graph that a declared dependency of a module is resolved in: the module's JVM one, or that of the target it is
     * for.
     */
    public static Graph graphOf(Graph g, Project.Module m, Manifest.Dependency d) {
        String target = m.manifest.targetsOf(d).stream().findFirst().orElse(Manifest.KotlinTarget.JVM);
        return target.equals(Manifest.KotlinTarget.JVM) ? g.forModule(m.name()) : g.targets.getOrDefault(target, g);
    }

    /**
     * The Kotlin targets other than the JVM that a project's modules are built for.
     */
    public static Set<String> targets(Project project) {
        Set<String> out = new TreeSet<>();
        for (Project.Module m : project.sharedModules())
            for (Manifest.KotlinTarget t : m.manifest.otherTargets()) out.add(t.name());
        return out;
    }

    /**
     * Adds LOCAL packages for the modules built for a target to its graph.
     */
    static void addLocal(Graph g, Project project, String target) {
        for (Project.Module m : project.sharedModules()) {
            if (!m.manifest.builds(target)) continue;
            Graph.Pkg p = new Graph.Pkg(m.id(), Graph.Kind.LOCAL);
            p.version = m.version();
            p.dir = m.dir;
            for (Graph.Edge e : targetEdges(m, target)) p.deps.put(e.target(), e);
            g.put(p);
        }
    }

    /**
     * The package id of a key in the dependency graph.
     */
    public static String idOf(DepKey k) {
        return k.toString();
    }

    static Graph.Kind kindOf(DepKey k) {
        return k.isGit()
                ? Graph.Kind.GIT
                : k.isGradle() ? Graph.Kind.GRADLE : k.isExtension() ? Graph.Kind.EXTENSION : Graph.Kind.MAVEN;
    }

    /**
     * Adds LOCAL packages for the project's own modules so classpaths can be walked through them.
     */
    public static void addLocal(Graph g, Project project) {
        for (Project.Module m : project.sharedModules()) {
            if (!m.manifest.jvm()) continue;
            Graph.Pkg p = new Graph.Pkg(m.id(), Graph.Kind.LOCAL);
            p.version = m.version();
            p.dir = m.dir;
            for (Manifest.Dependency d : m.manifest.deps(Manifest.Scope.RUNTIME)) {
                String id = idOf(d.key());
                p.deps.put(id, new Graph.Edge(id, d.runtimeOnly(), d.exclusions()));
            }
            for (Manifest.Dependency d : m.manifest.deps(Manifest.Scope.DEV)) {
                if (!d.api()) continue;
                String id = idOf(d.key());
                p.deps.putIfAbsent(id, new Graph.Edge(id, false, d.exclusions(), true));
            }
            g.put(p);
        }
    }

    static void validateSpec(Manifest m, Manifest.Dependency d) {
        try {
            if (d.key().isMaven()) VersionSpecs.parse(d.spec());
        } catch (IllegalArgumentException e) {
            throw JpmException.at(m.file, d.line(), d.key() + ": " + e.getMessage());
        }
        if (d.key().isMaven() && VersionSpecs.parse(d.spec()).isExact() && Http.invalid(d.spec()) != null)
            throw JpmException.at(m.file, d.line(), d.key() + ": \"" + d.spec() + "\" is not a version");
    }
}
