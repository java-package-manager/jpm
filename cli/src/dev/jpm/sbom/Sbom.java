package dev.jpm.sbom;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.license.Licenses;
import dev.jpm.maven.Pom;
import dev.jpm.npm.NpmLock;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ResolveInputs;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * {@code jpm sbom}: a CycloneDX 1.6 software bill of materials for the locked graph. Every package the project's
 * modules depend on is a component with its package URL, its SHA-256 from {@code project.lock}, its license
 * from its POM, and whether it ships at run time, and so are the npm packages of its Kotlin targets; extensions and tools are left out, as {@code jpm audit} leaves
 * them out. The output has no timestamp, and its serial number is derived from its content, so the same lock
 * always gives the same file.
 */
public final class Sbom {
    private Sbom() {
    }

    /**
     * The CycloneDX version written.
     */
    public static final String SPEC_VERSION = "1.6";

    /**
     * The bill of materials for a project and its resolved graph.
     *
     * @param project    the project
     * @param graph      its resolved graph, with the graphs of isolated modules and of Kotlin targets
     * @param poms       reads the cached POMs of Maven packages, for their licenses; null leaves licenses out
     * @param jpmVersion the version of jpm, named as the tool that wrote it
     * @return the document, as nested maps and lists for {@link Jsonc#write(Object)}
     */
    public static Map<String, Object> of(Project project, Graph graph, Pom.Loader poms, String jpmVersion) {
        List<Graph> graphs = new ArrayList<>();
        graphs.add(graph);
        graphs.addAll(graph.isolated.values());
        graphs.addAll(graph.ownDev.values());
        Map<String, Graph.Pkg> pkgs = new TreeMap<>();
        for (Graph g : graphs) {
            for (Graph.Pkg p : g.pkgs.values())
                if (p.kind != Graph.Kind.LOCAL) pkgs.putIfAbsent(p.id, p);
        }
        Set<String> runtime = new LinkedHashSet<>(), any = new LinkedHashSet<>();
        for (Project.Module m : project.modules) {
            Graph g = graph.forModule(m.name());
            runtime.addAll(g.closure(ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME), Graph.Walk.RUNTIME));
            for (Manifest.Scope s : Manifest.Scope.values())
                any.addAll(g.closure(ResolveInputs.rootEdges(m, s), Graph.Walk.ALL));
        }

        boolean workspace = project.root.isWorkspaceRoot();
        Map<String, Object> bom = new LinkedHashMap<>();
        bom.put("bomFormat", "CycloneDX");
        bom.put("specVersion", SPEC_VERSION);
        bom.put("version", 1);
        Map<String, Object> metadata = new LinkedHashMap<>();
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("type", "application");
        tool.put("group", "dev.jpm");
        tool.put("name", "jpm");
        tool.put("version", jpmVersion);
        metadata.put("tools", obj("components", List.of(tool)));
        Map<String, Object> root =
                workspace ? workspaceComponent(project) : moduleComponent(project.modules.getFirst());
        metadata.put("component", root);
        bom.put("metadata", metadata);

        List<Object> components = new ArrayList<>();
        Map<String, String> refs = new LinkedHashMap<>();
        for (Project.Module m : project.modules) {
            Map<String, Object> c = workspace ? moduleComponent(m) : root;
            refs.put(m.id(), (String) c.get("bom-ref"));
            if (workspace) components.add(c);
        }
        for (Graph.Pkg p : pkgs.values()) {
            if (!any.contains(p.id)) continue;
            Map<String, Object> c = component(p, poms);
            c.put("scope", runtime.contains(p.id) ? "required" : "excluded");
            refs.put(p.id, (String) c.get("bom-ref"));
            components.add(c);
        }
        Map<String, Set<String>> targetEdges = new LinkedHashMap<>();
        for (Map.Entry<String, Graph> t : graph.targets.entrySet())
            targetComponents(project, t.getValue(), t.getKey(), poms, refs, components, targetEdges);
        npmComponents(project, refs, components, targetEdges);
        bom.put("components", components);

        List<Object> dependencies = new ArrayList<>();
        if (workspace) {
            List<String> on = new ArrayList<>();
            for (Project.Module m : project.modules) on.add(refs.get(m.id()));
            dependencies.add(dependency((String) root.get("bom-ref"), on));
        }
        for (Project.Module m : project.modules) {
            Set<String> on = new LinkedHashSet<>();
            for (Manifest.Scope s : Manifest.Scope.values()) {
                for (Graph.Edge e : ResolveInputs.rootEdges(m, s))
                    if (refs.containsKey(e.target())) on.add(refs.get(e.target()));
            }
            on.addAll(remove(targetEdges, refs.get(m.id())));
            dependencies.add(dependency(refs.get(m.id()), new ArrayList<>(on)));
        }
        for (Graph.Pkg p : pkgs.values()) {
            if (!refs.containsKey(p.id)) continue;
            Set<String> on = new LinkedHashSet<>();
            for (String d : p.deps.keySet())
                if (refs.containsKey(d)) on.add(refs.get(d));
            on.addAll(remove(targetEdges, refs.get(p.id)));
            dependencies.add(dependency(refs.get(p.id), new ArrayList<>(on)));
        }
        targetEdges.forEach((ref, on) -> dependencies.add(dependency(ref, new ArrayList<>(on))));
        bom.put("dependencies", dependencies);

        String serial = "urn:uuid:" + UUID.nameUUIDFromBytes(Jsonc.write(bom).getBytes(StandardCharsets.UTF_8));
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : bom.entrySet()) {
            out.put(e.getKey(), e.getValue());
            if (e.getKey().equals("specVersion")) out.put("serialNumber", serial);
        }
        return out;
    }

    private static Set<String> remove(Map<String, Set<String>> edges, String ref) {
        Set<String> on = edges.remove(ref);
        return on == null ? Set.of() : on;
    }

    @SuppressWarnings("unchecked")
    private static void targetComponents(
            Project project,
            Graph g,
            String target,
            Pom.Loader poms,
            Map<String, String> moduleRefs,
            List<Object> components,
            Map<String, Set<String>> edges
    ) {
        Map<String, Map<String, Object>> known = new LinkedHashMap<>();
        for (Object c : components)
            known.put((String) ((Map<String, Object>) c).get("bom-ref"), (Map<String, Object>) c);
        List<Project.Module> modules = project.modules.stream()
                .filter(m -> m.manifest.builds(target))
                .toList();
        Set<String> used = new LinkedHashSet<>();
        for (Project.Module m : modules)
            used.addAll(g.closure(ResolveInputs.targetEdges(m, target), Graph.Walk.RUNTIME));
        Map<String, String> refs = new LinkedHashMap<>();
        for (Project.Module m : modules) refs.put(m.id(), moduleRefs.get(m.id()));
        for (Graph.Pkg p : g.pkgs.values()) {
            if (p.kind == Graph.Kind.LOCAL || !used.contains(p.id)) continue;
            Map<String, Object> c = component(p, poms);
            Map<String, Object> before = known.get((String) c.get("bom-ref"));
            if (before == null) components.add(c);
            (before == null ? c : before).put("scope", "required");
            refs.put(p.id, (String) c.get("bom-ref"));
        }
        for (Project.Module m : modules) {
            Set<String> on = edges.computeIfAbsent(refs.get(m.id()), k -> new LinkedHashSet<>());
            for (Graph.Edge e : ResolveInputs.targetEdges(m, target))
                if (refs.containsKey(e.target())) on.add(refs.get(e.target()));
        }
        for (Graph.Pkg p : g.pkgs.values()) {
            if (p.kind == Graph.Kind.LOCAL || !refs.containsKey(p.id)) continue;
            Set<String> on = edges.computeIfAbsent(refs.get(p.id), k -> new LinkedHashSet<>());
            for (String d : p.deps.keySet())
                if (refs.containsKey(d)) on.add(refs.get(d));
        }
    }

    private static void npmComponents(
            Project project,
            Map<String, String> moduleRefs,
            List<Object> components,
            Map<String, Set<String>> edges
    ) {
        Set<String> known = new LinkedHashSet<>();
        for (NpmLock lock : NpmLock.of(project)) {
            Map<String, String> refs = new LinkedHashMap<>();
            for (NpmLock.Pkg p : lock.packages().values()) refs.put(p.id(), npmPurl(p));
            Set<String> on = edges.computeIfAbsent(moduleRefs.get(lock.module().id()), k -> new LinkedHashSet<>());
            for (String id : lock.direct()) on.add(refs.get(id));
            for (NpmLock.Pkg p : lock.packages().values()) {
                String ref = refs.get(p.id());
                Set<String> uses = edges.computeIfAbsent(ref, k -> new LinkedHashSet<>());
                for (String id : p.dependencies()) uses.add(refs.get(id));
                if (known.add(ref)) components.add(component(p, ref));
            }
        }
    }

    private static Map<String, Object> component(NpmLock.Pkg p, String purl) {
        int slash = p.name().startsWith("@") ? p.name().indexOf('/') : -1;
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("type", "library");
        c.put("bom-ref", purl);
        if (slash > 0) c.put("group", p.name().substring(0, slash));
        c.put("name", p.name().substring(slash + 1));
        c.put("version", p.version());
        c.put("purl", purl);
        if (p.sha512() != null) c.put("hashes", List.of(obj("alg", "SHA-512", "content", p.sha512())));
        if (p.license() != null) {
            String id = Licenses.forNameOrUrl(p.license(), null);
            c.put("licenses", List.of(obj("license", id != null ? obj("id", id) : obj("name", p.license()))));
        }
        c.put("scope", "required");
        return c;
    }

    private static String npmPurl(NpmLock.Pkg p) {
        return "pkg:npm/" + enc(p.name()).replace("%2F", "/") + "@" + enc(p.version());
    }

    private static Map<String, Object> obj(Object... keysAndValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) m.put((String) keysAndValues[i], keysAndValues[i + 1]);
        return m;
    }

    private static Map<String, Object> dependency(String ref, List<String> on) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("ref", ref);
        d.put("dependsOn", on);
        return d;
    }

    private static Map<String, Object> workspaceComponent(Project project) {
        Manifest r = project.root;
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("type", "application");
        c.put("bom-ref", "workspace");
        if (r.group != null) c.put("group", r.group);
        c.put("name", r.name != null ? r.name : project.dir.getFileName().toString());
        c.put("version", r.version != null ? r.version : "0.0.0");
        describe(c, r);
        return c;
    }

    private static Map<String, Object> moduleComponent(Project.Module m) {
        Manifest man = m.manifest;
        String group = man.group != null ? man.group : m.project.root.group;
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("type", man.mains.isEmpty() ? "library" : "application");
        c.put("bom-ref", group != null ? purl(group, m.name(), m.version(), null) : m.id());
        if (group != null) c.put("group", group);
        c.put("name", m.name());
        c.put("version", m.version());
        if (group != null) c.put("purl", purl(group, m.name(), m.version(), null));
        describe(c, man.license != null ? man : m.project.root);
        if (man.description != null) c.put("description", man.description);
        return c;
    }

    private static void describe(Map<String, Object> c, Manifest man) {
        if (man.license != null) c.put("licenses", List.of(obj("expression", man.license)));
        if (man.url != null) c.put("externalReferences", List.of(obj("type", "website", "url", man.url)));
    }

    private static Map<String, Object> component(Graph.Pkg p, Pom.Loader poms) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("type", "library");
        switch (p.kind) {
            case MAVEN -> {
                String purl = purl(p.group(), p.name(), p.version, p.classifier());
                c.put("bom-ref", purl);
                c.put("group", p.group());
                c.put("name", p.name());
                c.put("version", p.version);
                c.put("purl", purl);
                if (p.sha256 != null) c.put("hashes", List.of(obj("alg", "SHA-256", "content", p.sha256)));
                List<Object> licenses = poms == null ? List.of() : licenses(poms, p);
                if (!licenses.isEmpty()) c.put("licenses", licenses);
            }
            case GIT -> {
                DepKey k = DepKey.parse(p.id);
                String purl = gitPurl(k, p);
                c.put("bom-ref", purl);
                c.put("group", k.group());
                c.put("name", k.module() != null ? k.artifact() + "/" + k.module() : k.artifact());
                c.put("version", p.version != null ? p.version : p.commit);
                c.put("purl", purl);
                String host = switch (k.host()) {
                    case "gitlab" -> "gitlab.com";
                    case "codeberg" -> "codeberg.org";
                    default -> "github.com";
                };
                c.put(
                        "externalReferences",
                        List.of(obj(
                                "type",
                                "vcs",
                                "url",
                                "https://" + host + "/" + k.group() + "/" + k.artifact()
                                        + ".git" + (p.commit != null ? "#" + p.commit : "")
                        ))
                );
            }
            default -> {
                c.put("bom-ref", p.id + "@" + p.version);
                c.put("name", p.id);
                c.put("version", p.version);
            }
        }
        return c;
    }

    /**
     * The package URL of a Maven artifact: {@code pkg:maven/group/artifact@version}, with its classifier.
     */
    public static String purl(String group, String artifact, String version, String classifier) {
        return "pkg:maven/" + enc(group) + "/" + enc(artifact) + "@" + enc(version)
                + (classifier == null ? "" : "?classifier=" + enc(classifier));
    }

    private static String gitPurl(DepKey k, Graph.Pkg p) {
        String version = p.commit != null ? p.commit : p.version;
        String sub = k.module() == null ? "" : "#" + enc(k.module());
        if (k.host().equals("github") || k.host().equals("gitlab")) {
            return "pkg:" + k.host() + "/" + enc(k.group()) + "/" + enc(k.artifact()) + "@" + enc(version) + sub;
        }
        return "pkg:generic/" + enc(k.artifact()) + "@" + enc(version)
                + "?vcs_url=" + enc("git+https://codeberg.org/" + k.group() + "/" + k.artifact() + ".git") + sub;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static List<Object> licenses(Pom.Loader poms, Graph.Pkg p) {
        Pom pom;
        try {
            pom = poms.load(p.group(), p.name(), p.version);
        } catch (RuntimeException e) {
            return List.of();
        }
        for (Element e : pom.chain) {
            Element ls = child(e, "licenses");
            if (ls == null) continue;
            List<Object> out = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (Node n = ls.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (!(n instanceof Element l) || !l.getTagName().equals("license")) continue;
                Element ne = child(l, "name"), ue = child(l, "url");
                String name = ne == null ? null : ne.getTextContent().strip(),
                        url = ue == null ? null : ue.getTextContent().strip();
                String id = Licenses.forNameOrUrl(name, url);
                Map<String, Object> lic = new LinkedHashMap<>();
                if (id != null) lic.put("id", id);
                else if (name != null && !name.isEmpty()) lic.put("name", name);
                else continue;
                if (url != null && !url.isEmpty() && id == null) lic.put("url", url);
                if (seen.add(lic.toString())) out.add(obj("license", lic));
            }
            return out;
        }
        return List.of();
    }

    private static Element child(Element parent, String name) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && e.getTagName().equals(name)) return e;
        }
        return null;
    }
}
