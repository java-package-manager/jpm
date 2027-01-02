package dev.jpm.audit;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.audit.impl.Osv;
import dev.jpm.npm.NpmLock;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.version.Version;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code jpm audit}: the locked packages with known vulnerabilities, from the OSV database
 * (<a href="https://osv.dev">osv.dev</a>): Maven packages by name and version, Git packages by commit, and the npm packages of Kotlin targets.
 */
public final class Audit {
    private Audit() {
    }

    /**
     * Where OSV is: {@code JPM_OSV_URL}, else {@code https://api.osv.dev}.
     */
    public static String osvUrl() {
        String v = System.getenv("JPM_OSV_URL");
        return v == null || v.isBlank() ? "https://api.osv.dev" : v;
    }

    /**
     * One vulnerability of one package.
     *
     * @param pkg      the package id, such as {@code org.apache.logging.log4j:log4j-core}, or {@code npm:} and an npm package's name
     * @param version  its locked version
     * @param id       the OSV id, such as {@code GHSA-jfh8-c2jp-5v3q}
     * @param aliases  other ids, such as {@code CVE-2021-44228}
     * @param severity {@code CRITICAL}, {@code HIGH}, {@code MODERATE}, {@code LOW}, or null when OSV gives none
     * @param summary  a one-line summary
     * @param fixed    the lowest version that fixes it for this version, or null when OSV names none
     * @param path     how the project gets the package: the module, then each package down to it
     * @param scope    the module's scope that the path starts from: {@code runtime}, {@code dev} or {@code test}
     */
    public record Finding(
            String pkg,
            String version,
            String id,
            List<String> aliases,
            String severity,
            String summary,
            String fixed,
            List<String> path,
            String scope
    ) {
    }

    /**
     * Every finding for the project's graph (its modules' packages, not tools), without the ignored ids.
     */
    public static List<Finding> run(Project project, Graph graph, String osvUrl, Set<String> ignore) {
        Map<String, Route> routes = routes(project, graph, null);
        for (Map.Entry<String, Graph> t : graph.targets.entrySet())
            routes(project, t.getValue(), t.getKey()).forEach(routes::putIfAbsent);
        List<Asked> asked = new ArrayList<>();
        List<Osv.Query> queries = new ArrayList<>();
        for (Graph.Pkg p : graph.packages()) {
            if (p.kind == Graph.Kind.MAVEN && p.version != null) {
                String[] gac = p.id.split(":");
                queries.add(new Osv.Query("Maven", gac[0] + ":" + gac[1], p.version, null));
                asked.add(Asked.of(p, routes));
            } else if (p.kind == Graph.Kind.GIT && p.commit != null) {
                queries.add(new Osv.Query(null, null, null, p.commit));
                asked.add(Asked.of(p, routes));
            }
        }
        for (Map.Entry<String, Asked> e : npm(project).entrySet()) {
            queries.add(new Osv.Query("npm", e.getValue().name(), e.getValue().version(), null));
            asked.add(e.getValue());
        }
        if (queries.isEmpty()) return List.of();
        Osv osv = new Osv(osvUrl);
        List<List<String>> ids = osv.ids(queries);
        List<Finding> out = new ArrayList<>();
        for (int i = 0; i < asked.size() && i < ids.size(); i++) {
            Asked p = asked.get(i);
            for (String id : ids.get(i)) {
                Map<String, Object> v = osv.vulnerability(id);
                List<String> aliases = new ArrayList<>();
                if (v.get("aliases") instanceof List<?> l)
                    for (Object a : l) aliases.add(String.valueOf(a));
                if (ignore.contains(id) || aliases.stream().anyMatch(ignore::contains)) continue;
                String severity = v.get("database_specific") instanceof Map<?, ?> d
                        && d.get("severity") instanceof String s
                        ? s
                        : null;
                String summary = v.get("summary") instanceof String s
                        ? s
                        : v.get("details") instanceof String d ? d.lines().findFirst().orElse("") : "";
                out.add(new Finding(
                        p.id(),
                        p.version(),
                        id,
                        List.copyOf(aliases),
                        severity,
                        summary,
                        fixed(v, p),
                        p.route().path(),
                        p.route().scope().key
                ));
            }
        }
        out.sort((a, b) -> Integer.compare(rank(b.severity()), rank(a.severity())));
        return out;
    }

    /**
     * How severe a severity is, for sorting: 4 for {@code CRITICAL} down to 1 for {@code LOW}, 0 for none.
     */
    public static int rank(String severity) {
        if (severity == null) return 0;
        return switch (severity.toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 4;
            case "HIGH" -> 3;
            case "MODERATE", "MEDIUM" -> 2;
            case "LOW" -> 1;
            default -> 0;
        };
    }

    private static String fixed(Map<String, Object> v, Asked p) {
        if (p.name() == null || !(v.get("affected") instanceof List<?> affected)) return null;
        String name = p.name();
        Version current = Version.of(p.version());
        String best = null;
        for (Object o : affected) {
            if (!(o instanceof Map<?, ?> a)
                    || !(a.get("package") instanceof Map<?, ?> pk)
                    || !name.equals(pk.get("name")))
                continue;
            if (!(a.get("ranges") instanceof List<?> ranges)) continue;
            for (Object r : ranges) {
                if (!(r instanceof Map<?, ?> rm) || !(rm.get("events") instanceof List<?> events)) continue;
                String introduced = null;
                for (Object e : events) {
                    if (!(e instanceof Map<?, ?> em)) continue;
                    if (em.get("introduced") instanceof String in) introduced = in;
                    if (em.get("fixed") instanceof String fx) {
                        boolean inRange = (introduced == null
                                || introduced.equals("0")
                                || current.compareTo(Version.of(introduced)) >= 0)
                                && current.compareTo(Version.of(fx)) < 0;
                        if (inRange && (best == null || Version.of(fx).compareTo(Version.of(best)) < 0)) best = fx;
                    }
                }
            }
        }
        return best;
    }

    private record Route(List<String> path, Manifest.Scope scope) {
    }

    private record Asked(String id, String name, String version, Route route) {
        static Asked of(Graph.Pkg p, Map<String, Route> routes) {
            String name = null;
            if (p.kind == Graph.Kind.MAVEN) {
                String[] gac = p.id.split(":");
                name = gac[0] + ":" + gac[1];
            }
            return new Asked(
                    p.id,
                    name,
                    p.version,
                    routes.getOrDefault(p.id, new Route(List.of(p.id), Manifest.Scope.RUNTIME))
            );
        }
    }

    private static Map<String, Asked> npm(Project project) {
        Map<String, Asked> out = new LinkedHashMap<>();
        for (NpmLock lock : NpmLock.of(project)) {
            for (NpmLock.Pkg p : lock.packages().values()) {
                List<String> path = new ArrayList<>(List.of(lock.module().name()));
                for (String n : p.path()) path.add(NPM + n);
                out.putIfAbsent(
                        p.id(),
                        new Asked(NPM + p.name(), p.name(), p.version(), new Route(path, Manifest.Scope.RUNTIME))
                );
            }
        }
        return out;
    }

    /**
     * How many packages {@link #run} asks about.
     */
    public static int size(Project project, Graph graph) {
        return graph.packages().size() + npm(project).size();
    }

    /**
     * What the id of an npm package starts with.
     */
    static final String NPM = "npm:";

    private static Map<String, Route> routes(Project project, Graph graph, String target) {
        Map<String, Route> out = new LinkedHashMap<>();
        for (Project.Module m : project.modules) {
            Deque<Route> queue = new ArrayDeque<>();
            for (Manifest.Scope s : Manifest.Scope.values()) {
                List<Graph.Edge> edges = target == null
                        ? ResolveInputs.rootEdges(m, s)
                        : switch (s) {
                            case RUNTIME -> ResolveInputs.targetEdges(m, target);
                            case TEST -> ResolveInputs.targetTestEdges(m, target);
                            default -> List.of();
                        };
                for (Graph.Edge e : edges) queue.add(new Route(List.of(m.name(), e.target()), s));
            }
            while (!queue.isEmpty()) {
                Route route = queue.poll();
                String id = route.path().getLast();
                if (out.containsKey(id)) continue;
                out.put(id, route);
                Graph.Pkg p = graph.get(id);
                if (p == null) continue;
                for (String d : p.deps.keySet()) {
                    if (out.containsKey(d)) continue;
                    List<String> next = new ArrayList<>(route.path());
                    next.add(d);
                    queue.add(new Route(next, route.scope()));
                }
            }
        }
        return out;
    }
}
