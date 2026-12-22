package dev.jpm.resolve;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphTest {
    private static Graph.Pkg pkg(Graph g, String id, String... deps) {
        Graph.Pkg p = new Graph.Pkg(id, Graph.Kind.MAVEN);
        p.version = "1";
        for (String d : deps) {
            boolean rt = d.startsWith("rt:");
            String t = rt ? d.substring(3) : d;
            p.deps.put(t, new Graph.Edge(t, rt, Set.of()));
        }
        g.put(p);
        return p;
    }

    @Test
    void closureHonorsScopesAndExclusions() {
        Graph g = new Graph();
        pkg(g, "a:a", "b:b", "rt:c:c");
        pkg(g, "b:b", "d:d");
        pkg(g, "c:c");
        pkg(g, "d:d");
        List<Graph.Edge> roots = List.of(new Graph.Edge("a:a", false, Set.of()));
        assertEquals(List.of("a:a", "b:b", "c:c", "d:d"), g.closure(roots, Graph.Walk.RUNTIME));
        assertEquals(List.of("a:a", "b:b", "d:d"), g.closure(roots, Graph.Walk.COMPILE));
        List<Graph.Edge> excl = List.of(new Graph.Edge("a:a", false, Set.of("d:*")));
        assertEquals(List.of("a:a", "b:b", "c:c"), g.closure(excl, Graph.Walk.RUNTIME));
    }

    @Test
    void exclusionsApplyPerPath() {
        Graph g = new Graph();
        pkg(g, "a:a", "x:x");
        pkg(g, "b:b", "x:x");
        pkg(g, "x:x");
        List<Graph.Edge> roots =
                List.of(new Graph.Edge("a:a", false, Set.of("x:x")), new Graph.Edge("b:b", false, Set.of()));
        assertTrue(g.closure(roots, Graph.Walk.RUNTIME).contains("x:x"));
    }

    @Test
    void whyPathsHonorExclusions() {
        Graph g = new Graph();
        pkg(g, "a:a", "x:x");
        pkg(g, "b:b", "c:c");
        pkg(g, "c:c", "x:x");
        pkg(g, "x:x");
        Map<String, Collection<Graph.Edge>> roots = new LinkedHashMap<>();
        roots.put("app", List.of(new Graph.Edge("a:a", false, Set.of()), new Graph.Edge("b:b", false, Set.of("*"))));
        assertEquals(List.of(List.of("app", "a:a", "x:x")), g.paths(roots, "x:x"));
        g.get("a:a").deps.put("c:c", new Graph.Edge("c:c", false, Set.of("x:x")));
        assertEquals(List.of(List.of("app", "a:a", "x:x")), g.paths(roots, "x:x"));
    }

    @Test
    void lockfileRoundTrips() throws Exception {
        Graph g = new Graph();
        Graph.Pkg a = pkg(g, "a:a", "b:b");
        a.sha256 = "abc";
        a.deps.put("c:c", new Graph.Edge("c:c", true, Set.of("x:y", "z:*")));
        Graph.Pkg git = new Graph.Pkg("github:u/r", Graph.Kind.GIT);
        git.version = "1.2.0";
        git.tag = "v1.2.0";
        git.commit = "0123456789abcdef0123456789abcdef01234567";
        g.put(git);
        pkg(g, "b:b");
        pkg(g, "c:c");
        Path f = Files.createTempFile("jpm", ".lock");
        new Lockfile("inputs1", g).write(f);
        Lockfile back = Lockfile.read(f);
        assertEquals("inputs1", back.inputs);
        assertEquals(new Lockfile("inputs1", g).render(), back.render());
        assertEquals(Graph.Kind.GIT, back.graph.get("github:u/r").kind);
        assertEquals(Set.of("x:y", "z:*"), back.graph.get("a:a").deps.get("c:c").exclusions());
        assertTrue(back.graph.get("a:a").deps.get("c:c").runtimeOnly());
        assertEquals(4, back.render().lines().filter(l -> l.startsWith("    \"")).count());
    }

    @Test
    void classifiers() {
        assertTrue(Graph.excluded("h:i:linux", Set.of("h:i")));
        Graph.Pkg p = new Graph.Pkg("h:i:linux", Graph.Kind.MAVEN);
        assertEquals("i", p.name());
        assertEquals("linux", p.classifier());
    }
}
