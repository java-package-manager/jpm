package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.api.log.Log;
import dev.jpm.git.GitRepo;
import dev.jpm.maven.MavenRepo;
import dev.jpm.util.JpmException;
import dev.jpm.util.Parallel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What Git packages need only to be built: their {@code dev} dependencies, which never reach the project's classpath.
 * They are resolved with the project and locked in the {@code "build"} section of {@code project.lock} (ADR 0007).
 */
public final class BuildTools {
    private BuildTools() {
    }

    /**
     * The dev dependencies of a Git package, as its manifest lists them.
     */
    public static List<Resolver.Root> roots(Graph.Pkg p) {
        return GitModule.locate(DepKey.parse(p.id), p.commit)
                .manifest()
                .deps(Manifest.Scope.DEV)
                .stream()
                .map(d -> new Resolver.Root(p.id, d.key(), d.spec(), d.exclusions()))
                .toList();
    }

    /**
     * The locked graph of what a Git package needs to be built, or null when the lock does not have all of
     * {@code roots}: an older jpm wrote it, or imported the package's Gradle or Maven build otherwise.
     */
    public static Graph locked(Graph graph, Graph.Pkg p, List<Resolver.Root> roots) {
        Graph tools = graph.tools.get(p.id);
        return tools != null && roots.stream().allMatch(r -> tools.get(ResolveInputs.idOf(r.key())) != null)
                ? tools
                : null;
    }

    /**
     * Resolves it, preferring the versions in that repository's own lockfile; {@code ext:} dependencies come from
     * {@code provided}.
     */
    public static Graph resolve(Graph.Pkg p, List<Resolver.Root> roots, MavenRepo repo, ExtensionDeps provided) {
        return new Resolver(roots, repo, lockedIn(p)).with(provided).resolve();
    }

    private record Todo(Graph graph, Graph.Pkg pkg, List<Resolver.Root> roots) {
    }

    /**
     * Fills {@link Graph#tools} of a graph just resolved. What {@code before} has for the same commit is kept, unless
     * {@code again} says otherwise. Fails when one cannot be resolved, as the lock would not have all that a build needs.
     */
    static void lock(Graph graph, Graph before, MavenRepo repo, ExtensionDeps provided, Predicate<String> again) {
        lock(graph, before, repo, provided, again, new HashSet<>());
    }

    private static void lock(
            Graph graph,
            Graph before,
            MavenRepo repo,
            ExtensionDeps provided,
            Predicate<String> again,
            Set<String> seen
    ) {
        List<Todo> alone = new ArrayList<>(), together = new ArrayList<>();
        for (Graph.Pkg p : graph.pkgs.values()) {
            if (p.kind != Graph.Kind.GIT || p.commit == null) continue;
            List<Resolver.Root> roots = roots(p);
            if (roots.isEmpty()) continue;
            Graph.Pkg was = before == null ? null : before.get(p.id);
            Graph kept =
                    was == null || !p.commit.equals(was.commit) || again.test(p.id) ? null : locked(before, p, roots);
            if (kept != null) graph.tools.put(p.id, used(kept, roots));
            else if (seen.add(p.id + "@" + p.commit))
                (roots.stream().anyMatch(r -> r.key().isGit()) ? alone : together).add(new Todo(graph, p, roots));
        }
        Map<Todo, Graph> found =
                Parallel.ask("Resolving", "build tools", together, t -> t.pkg().id, t -> found(t, repo, provided));
        found.forEach((t, tools) -> graph.tools.put(t.pkg().id, tools));
        for (Todo t : alone) {
            Graph tools = found(t, repo, provided);
            lock(tools, null, repo, provided, again, seen);
            graph.tools.put(t.pkg().id, tools);
        }
    }

    private static Graph found(Todo t, MavenRepo repo, ExtensionDeps provided) {
        try {
            Graph tools = resolve(t.pkg(), t.roots(), repo, provided);
            Install.fetch(tools, repo, provided);
            Install.origins(tools, null, repo);
            return used(tools, t.roots());
        } catch (JpmException e) {
            throw e.withMessage("Cannot lock what " + t.pkg().id + " needs to be built: " + e.getMessage());
        }
    }

    /**
     * Drops every package that nothing needs, so none stays locked.
     */
    private static Graph used(Graph tools, List<Resolver.Root> roots) {
        List<Graph.Edge> edges = roots.stream()
                .map(r -> new Graph.Edge(ResolveInputs.idOf(r.key()), false, r.exclusions()))
                .toList();
        tools.pkgs.keySet().retainAll(tools.closure(edges, Graph.Walk.ALL));
        tools.tools.keySet().retainAll(tools.pkgs.keySet());
        return tools;
    }

    private static Graph lockedIn(Graph.Pkg p) {
        String text = GitRepo.of(DepKey.parse(p.id)).show(p.commit, Manifest.LOCK);
        if (text == null) return null;
        try {
            Path tmp = Files.createTempFile("jpm-lock", ".lock");
            try {
                Files.writeString(tmp, text);
                Lockfile lock = Lockfile.read(tmp);
                return lock == null ? null : lock.graph;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException | JpmException e) {
            Log.debug("ignoring lockfile of " + p.id + ": " + e.getMessage());
            return null;
        }
    }
}
