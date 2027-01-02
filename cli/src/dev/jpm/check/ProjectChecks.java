package dev.jpm.check;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.build.Builder;
import dev.jpm.build.Modules;
import dev.jpm.check.impl.ClassFiles;
import dev.jpm.check.impl.ModuleRequires;
import dev.jpm.license.Licenses;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ReleaseAge;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.util.Reasons;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * jpm's own checks of a project, each returning what it found. They never throw for what they check.
 */
public final class ProjectChecks {
    private ProjectChecks() {
    }

    /**
     * A warning for every repository the manifests list that no locked Maven package came from. It says nothing when
     * the origin of some package is not known (offline, for files cached before jpm recorded it).
     */
    public static List<Problem> repositories(Project p, Graph g, MavenRepo repo) {
        List<Graph> all = g.withSections();
        String first = repo.repositories().getFirst();
        Set<String> used = new HashSet<>();
        for (Graph graph : all) {
            for (Graph.Pkg pkg : graph.pkgs.values()) {
                if (pkg.kind != Graph.Kind.MAVEN) continue;
                if (!pkg.originKnown) return List.of();
                used.add(slash(pkg.repository != null ? pkg.repository : first));
            }
        }
        List<Problem> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<Manifest> manifests = new ArrayList<>(List.of(p.root));
        for (Project.Module m : p.modules)
            if (!manifests.contains(m.manifest)) manifests.add(m.manifest);
        for (Manifest mf : manifests) {
            for (String r : mf.repositories) {
                String url = slash(r);
                if (used.contains(url) || !seen.add(url)) continue;
                out.add(
                        Problem.warning(
                                "repositories",
                                "no locked package comes from the repository " + r,
                                mf.file,
                                line(mf, "repositories")
                        )
                                .withHint(
                                        "remove it from \"repositories\" if nothing needs it (a parent POM or BOM may "
                                                + "still come from it)"
                                )
                );
            }
        }
        return out;
    }

    private static String slash(String s) {
        return s.endsWith("/") ? s : s + "/";
    }

    /**
     * Every field that names a file or folder names one that exists: sources, resources, patches, script and hook files;
     * and every {@code filter} glob matches a resource.
     */
    public static List<Problem> paths(Project p) {
        List<Problem> out = new ArrayList<>();
        for (Project.Module m : p.modules) {
            Manifest mf = m.manifest;
            for (String s : mf.sources) {
                if (!Files.isDirectory(m.dir.resolve(s))) out.add(missing(mf, "source folder " + s, "sources"));
            }
            for (String s : mf.resources) {
                if (!Files.isDirectory(m.dir.resolve(s))) out.add(missing(mf, "resource folder " + s, "resources"));
            }
            for (Map.Entry<String, String> e : mf.patches.entrySet()) {
                if (!Files.isRegularFile(mf.dir().resolve(e.getValue()))) {
                    out.add(missing(mf, "patch " + e.getValue() + " of " + e.getKey(), "patches", e.getKey()));
                }
            }
            filters(out, m);
            if (mf.minify != null && mf.minify.includeIgnored()) {
                out.add(
                        Problem.warning(
                                "manifest",
                                "minify.include is ignored because minify.exclude is set",
                                mf.file,
                                line(mf, "minify", "include")
                        )
                                .withHint(
                                        "keep one of them: \"include\" lists what may be removed, \"exclude\" what is "
                                                + "always kept"
                                )
                );
            }
            files(out, m, mf.scripts, "scripts", "script");
            files(out, m, mf.hooks, "hooks", "hook");
        }
        return out;
    }

    private static void filters(List<Problem> out, Project.Module m) {
        Manifest mf = m.manifest;
        if (mf.filter.isEmpty()) return;
        List<String> resources = new ArrayList<>();
        for (Path dir : m.assetsDirs()) {
            if (!Files.isDirectory(dir)) continue;
            try (var files = Files.walk(dir)) {
                files.filter(Files::isRegularFile)
                        .forEach(f -> resources.add(dir.relativize(f).toString().replace('\\', '/')));
            } catch (IOException e) {
                out.add(Problem.error(
                        "paths",
                        m.name() + ": could not read " + dir + ": " + Reasons.reason(e),
                        mf.file,
                        null
                ));
                return;
            }
        }
        for (String glob : mf.filter) {
            PathMatcher matcher;
            try {
                matcher = FileSystems.getDefault().getPathMatcher("glob:" + glob);
            } catch (PatternSyntaxException e) {
                out.add(Problem.error(
                        "paths",
                        "the filter " + glob + " is not a glob: " + e.getDescription(),
                        mf.file,
                        line(mf, "filter")
                ));
                continue;
            }
            if (mf.deps(Manifest.Scope.DEV).isEmpty()
                    && resources.stream().noneMatch(r -> matcher.matches(Path.of(r)))) {
                out.add(
                        Problem.warning(
                                "paths",
                                "the filter " + glob + " matches no resource",
                                mf.file,
                                line(mf, "filter")
                        )
                                .withHint("globs are relative to the resource folder, such as \"*.properties\" or "
                                        + "\"config/**.yml\"")
                );
            }
        }
    }

    private static void files(
            List<Problem> out,
            Project.Module m,
            Map<String, String> entries,
            String field,
            String what
    ) {
        for (Map.Entry<String, String> e : entries.entrySet()) {
            String v = e.getValue().strip();
            boolean file = !v.contains(" ") && (v.endsWith(".java") || v.endsWith(".sh"));
            if (file && !Files.isRegularFile(m.dir.resolve(v)))
                out.add(missing(m.manifest, what + " file " + v + " (" + e.getKey() + ")", field, e.getKey()));
        }
    }

    private static Problem missing(Manifest mf, String what, String... keys) {
        return Problem.error("paths", "the " + what + " does not exist", mf.file, line(mf, keys));
    }

    /**
     * Licenses: published modules (with a {@code "group"}) say which, every id is on the SPDX license list, and the
     * project's license file and {@code "license"} agree (or the one that is missing is suggested from the other), and
     * the file has no placeholders left.
     */
    public static List<Problem> license(Project p) {
        List<Problem> out = new ArrayList<>();
        for (Project.Module m : p.modules) {
            Manifest mf = m.manifest;
            String own = mf.license;
            if (own == null) {
                if (mf.group != null && !"private".equals(mf.visibility) && Licenses.file(p.dir) == null) {
                    out.add(
                            Problem.warning(
                                    "license",
                                    m.name() + " has a \"group\" but no \"license\"",
                                    mf.file,
                                    line(mf, "group")
                            )
                                    .withHint("set one with `jpm license <SPDX id>`, such as `jpm license MIT`, which "
                                            + "also writes the license file")
                    );
                }
                continue;
            }
            if (line(mf, "license") == null) continue;
            for (String id : Licenses.unknown(own)) {
                String suggestion = Licenses.suggest(id);
                out.add(
                        Problem.warning(
                                "license",
                                "\"" + id + "\" is not an SPDX license id",
                                mf.file,
                                line(mf, "license")
                        )
                                .withHint(
                                        suggestion != null
                                                ? "did you mean \"" + suggestion + "\"?"
                                                : "use an id from https://spdx.org/licenses/, such as MIT or "
                                                        + "Apache-2.0"
                                )
                );
            }
        }
        if (p.root.isWorkspaceRoot() && p.root.license != null) {
            for (String id : Licenses.unknown(p.root.license)) {
                String suggestion = Licenses.suggest(id);
                out.add(
                        Problem.warning(
                                "license",
                                "\"" + id + "\" is not an SPDX license id",
                                p.root.file,
                                line(p.root, "license")
                        )
                                .withHint(
                                        suggestion != null
                                                ? "did you mean \"" + suggestion + "\"?"
                                                : "use an id from https://spdx.org/licenses/, such as MIT or "
                                                        + "Apache-2.0"
                                )
                );
            }
        }
        String license = p.root.license != null
                ? p.root.license
                : p.modules.size() == 1 ? p.modules.getFirst().manifest.license : null;
        Manifest owner = p.root.license != null || p.modules.size() != 1 ? p.root : p.modules.getFirst().manifest;
        Path file = Licenses.file(p.dir);
        if (file != null) {
            String text = Fs.read(file);
            List<Licenses.Placeholder> left = Licenses.placeholders(text);
            if (!left.isEmpty()) {
                boolean known = license != null
                        && Licenses.ids(license).size() == 1
                        && Licenses.unknown(license).isEmpty()
                        && left.stream().allMatch(Licenses::fills);
                out.add(
                        Problem.warning(
                                "license",
                                "the license still has " + (left.size() == 1 ? "a placeholder" : "placeholders") + ": "
                                        + String.join(", ", left.stream().map(Licenses.Placeholder::text).toList()),
                                file,
                                left.getFirst().line()
                        )
                                .withHint("replace " + (left.size() == 1 ? "it" : "them") + " in the file"
                                        + (known
                                                ? ", or run `jpm license " + license + " --force`, which writes it"
                                                        + " again with the year and the author"
                                                : ""))
                );
            }
            List<String> detected = Licenses.detect(text);
            if (license == null) {
                out.add(
                        Problem.warning(
                                "license",
                                p.dir.relativize(file) + " is " + (detected.isEmpty() ? "there" : detected.getFirst())
                                        + ", but " + p.dir.relativize(owner.file) + " has no \"license\"",
                                owner.file,
                                null
                        )
                                .withHint(
                                        detected.isEmpty()
                                                ? "add \"license\" with its SPDX id (https://spdx.org/licenses/)"
                                                : "add \"license\": \"" + detected.getFirst()
                                                        + "\" (or run `jpm license " + detected.getFirst()
                                                        + "`, which keeps the file)"
                                )
                );
            } else if (!detected.isEmpty() && !Licenses.names(license, detected)) {
                out.add(
                        Problem.warning(
                                "license",
                                "\"license\" is " + license + ", but " + p.dir.relativize(file)
                                        + " is " + detected.getFirst(),
                                owner.file,
                                line(owner, "license")
                        )
                                .withHint("make them agree: the license file is what users read")
                );
            }
        } else if (license != null && Licenses.unknown(license).isEmpty() && Licenses.ids(license).size() == 1) {
            String id = Licenses.find(Licenses.ids(license).getFirst()).id();
            out.add(
                    Problem.warning(
                            "license",
                            "the project is " + id + " but has no license file",
                            owner.file,
                            line(owner, "license")
                    )
                            .withHint("`jpm license " + id + "` writes LICENSE from SPDX's text")
            );
        }
        return out;
    }

    /**
     * Every locked Maven version and Git tag, the extensions' included, is at least the minimum release age old, or
     * is the version {@code releaseAgeExceptions} names for it; exceptions that no longer do anything are warnings
     * (ADR 0018).
     */
    public static List<Problem> releaseAge(Project p, Graph g, MavenRepo repo) {
        List<Problem> out = new ArrayList<>();
        ReleaseAge age = ReleaseAge.of(p.root, repo);
        Manifest root = p.root;
        if (!age.active()) {
            for (String id : root.releaseAgeExceptions.keySet()) {
                out.add(
                        Problem.warning(
                                "release-age",
                                "the exception for " + id + " does nothing: there is no \"minimumReleaseAge\"",
                                root.file,
                                line(root, "releaseAgeExceptions", id)
                        )
                                .withHint("remove it, or set \"minimumReleaseAge\", such as \"7 days\"")
                );
            }
            return out;
        }
        Map<String, String> locked = new LinkedHashMap<>();
        List<Graph> graphs = g.withSections();
        for (Graph each : graphs) {
            for (Graph.Pkg pkg : each.pkgs.values()) {
                if (locked.putIfAbsent(pkg.id, pkg.version) != null) continue;
                String version = pkg.version;
                Instant released;
                if (pkg.kind == Graph.Kind.MAVEN) {
                    if (ReleaseAge.isSnapshot(version)) continue;
                    Optional<Instant> when;
                    try {
                        when = age.mavenReleased(pkg.id, version);
                    } catch (JpmException e) {
                        out.add(Problem.error("release-age", e.getMessage(), root.file, null));
                        continue;
                    }
                    if (when.isEmpty()) {
                        out.add(
                                Problem.warning(
                                        "release-age",
                                        "no repository says when " + pkg.id + " " + version + " was released",
                                        root.file,
                                        null
                                )
                                        .withHint(
                                                "its age cannot be checked; the repository sends no Last-Modified time "
                                                        + "for the POM"
                                        )
                        );
                        continue;
                    }
                    released = when.get();
                } else if (pkg.kind == Graph.Kind.GIT && pkg.tag != null) {
                    released = age.tagDate(DepKey.parse(pkg.id), pkg.tag);
                    if (released == null) continue;
                } else {
                    continue;
                }
                if (age.oldEnough(released) || age.excepted(pkg.id, version)) {
                    if (age.excepted(pkg.id, version) && age.oldEnough(released)) {
                        out.add(
                                Problem.warning(
                                        "release-age",
                                        "the exception for " + pkg.id + " " + version
                                                + " is not needed: it was released " + age.ago(released) + " ago",
                                        root.file,
                                        line(root, "releaseAgeExceptions", pkg.id)
                                )
                                        .withHint("remove it from" + " \"releaseAgeExceptions\"")
                        );
                    }
                    continue;
                }
                Problem.Severity sev = Problem.Severity.ERROR;
                Path file = root.file;
                Integer at = null;
                for (Project.Module m : p.modules) {
                    for (Manifest.Dependency d : m.manifest.declaredDependencies()) {
                        if (d.key().toString().equals(pkg.id) && at == null) {
                            file = m.manifest.file;
                            at = d.line();
                        }
                    }
                }
                out.add(new Problem(
                        sev,
                        pkg.id + " " + version + " was released " + age.ago(released)
                                + " ago, less than the minimum release age (" + ReleaseAge.describe(age.minimum) + ")",
                        file,
                        at,
                        "take it now with \"releaseAgeExceptions\": {\"" + pkg.id + "\": \"" + version
                                + "\"} in " + p.dir.relativize(root.file)
                                + ", or wait until it is " + ReleaseAge.describe(age.minimum) + " old",
                        "release-age"
                ));
            }
        }
        for (Map.Entry<String, String> e : root.releaseAgeExceptions.entrySet()) {
            String now = locked.get(e.getKey());
            if (e.getValue().equals(now)) continue;
            out.add(
                    Problem.warning(
                            "release-age",
                            "the exception for " + e.getKey() + " " + e.getValue() + " is not needed: "
                                    + (now == null ? "it is not a dependency" : "the locked version is " + now),
                            root.file,
                            line(root, "releaseAgeExceptions", e.getKey())
                    )
                            .withHint("remove it from \"releaseAgeExceptions\"")
            );
        }
        return out;
    }

    /**
     * Declared dependencies that none of the module's compiled classes refer to: runtime and dev dependencies by its main
     * classes, test dependencies by its main and test classes. Jars without classes (aggregators such as
     * junit-jupiter), annotation processors and runtime-only dependencies are not reported; nor are constants, which
     * javac copies into the classes that use them.
     */
    public static List<Problem> unusedDependencies(Builder b, Project.Module m) {
        List<Problem> out = new ArrayList<>();
        Map<String, Set<String>> references = new HashMap<>();
        try {
            Set<String> main = ClassFiles.referencedClasses(Builder.classesDir(m));
            Set<String> all = new HashSet<>(main);
            all.addAll(ClassFiles.referencedClasses(Builder.testClassesDir(m)));
            for (Manifest.Dependency d : m.manifest.dependencies) {
                if (d.runtimeOnly() || d.key().isGradle() || d.key().isExtension()) continue;
                String id = ResolveInputs.idOf(d.key());
                List<Path> paths = d.key().isWorkspace() ? workspaceClasses(b, d) : b.paths(id, m);
                if (paths.isEmpty()) continue;
                Set<String> provided = new HashSet<>();
                boolean processor = false;
                for (Path jar : paths) {
                    provided.addAll(ClassFiles.classesIn(jar).keySet());
                    processor |= ClassFiles.hasEntry(jar, "META-INF/services/javax.annotation.processing.Processor");
                }
                if (provided.isEmpty() || processor) continue;
                Set<String> refs = d.scope() == Manifest.Scope.TEST ? all : main;
                if (provided.stream().noneMatch(refs::contains)) {
                    OnlyThrough through = onlyThrough(b, m, d, refs, references);
                    if (through != null && through.needed()) continue;
                    Problem p = through == null ? null : through.problem();
                    String hint = removal(m, d, "remove it with ")
                            + (d.scope() == Manifest.Scope.TEST
                                    ? ", or keep it if the tests only load it at runtime (such as a logging backend)"
                                    : ", or make it \"runtimeOnly\" if it is only loaded at runtime");
                    out.add(
                            p != null
                                    ? p
                                    : Problem.warning(
                                            "unused-dependencies",
                                            m.name() + " does not use " + d.key() + " (" + d.scope().key + ")",
                                            m.manifest.file,
                                            d.line()
                                    )
                                            .withHint(hint)
                    );
                }
            }
        } catch (IOException | JpmException e) {
            out.add(Problem.error(
                    "unused-dependencies",
                    m.name() + ": could not read its classes: "
                            + (e instanceof IOException io ? Reasons.reason(io) : e.getMessage()),
                    m.manifest.file,
                    null
            ));
        }
        return out;
    }

    private record OnlyThrough(boolean needed, Problem problem) {
    }

    /**
     * For a dependency whose own classes the module does not use: needed when another dependency refers to its classes
     * and nothing else brings it in (it fills in what that one leaves out, so compiling needs it); a warning naming the
     * packages only it brings in that the module or another dependency refers to, as what to depend on instead; null
     * when neither applies. {@code references} keeps what the classes of each package refer to, for the next dependency.
     */
    private static OnlyThrough onlyThrough(
            Builder b,
            Project.Module m,
            Manifest.Dependency d,
            Set<String> refs,
            Map<String, Set<String>> references
    ) throws IOException {
        Graph graph = b.graph;
        String id = ResolveInputs.idOf(d.key());
        List<Manifest.Scope> scopes = d.scope() == Manifest.Scope.TEST
                ? List.of(Manifest.Scope.RUNTIME, Manifest.Scope.DEV, Manifest.Scope.TEST)
                : List.of(Manifest.Scope.RUNTIME, Manifest.Scope.DEV);
        Graph.Edge own = null;
        List<Graph.Edge> others = new ArrayList<>();
        for (Manifest.Scope s : scopes) {
            for (Graph.Edge e : ResolveInputs.rootEdges(m, s)) {
                if (e.target().equals(id) && s == d.scope()) own = e;
                else others.add(e);
            }
        }
        if (own == null) return null;
        List<String> kept = graph.closure(others, Graph.Walk.ALL);
        List<String> lost = new ArrayList<>(graph.closure(List.of(own), Graph.Walk.ALL));
        lost.removeAll(kept);
        if (lost.isEmpty()) return null;
        List<String> needed = new ArrayList<>();
        String neededBy = null;
        for (String l : lost) {
            Graph.Pkg p = graph.get(l);
            if (p == null || p.kind == Graph.Kind.LOCAL) continue;
            Set<String> classes = new HashSet<>();
            for (Path jar : b.paths(l, m)) classes.addAll(ClassFiles.classesIn(jar).keySet());
            if (classes.stream().anyMatch(refs::contains)) {
                needed.add(l);
                continue;
            }
            readReferences(b, m, kept, references);
            for (String k : kept) {
                Set<String> r = references.get(k);
                if (r == null) continue;
                if (classes.stream().anyMatch(r::contains)) {
                    needed.add(l);
                    if (neededBy == null) neededBy = k;
                    break;
                }
            }
        }
        if (needed.contains(id)) return new OnlyThrough(true, null);
        if (needed.isEmpty()) return null;
        String flag = switch (d.scope()) {
            case RUNTIME -> "";
            case DEV -> " --dev";
            case TEST -> " --test";
        };
        String names = String.join(", ", needed);
        return new OnlyThrough(
                false,
                Problem.warning(
                        "unused-dependencies",
                        m.name() + " does not use " + d.key() + " (" + d.scope().key + ") itself, only " + names
                                + ", which it brings in" + (neededBy == null ? "" : " (" + neededBy + " needs it)"),
                        m.manifest.file,
                        d.line()
                )
                        .withHint("depend on " + (needed.size() == 1 ? "it" : "them") + " directly: `jpm add" + flag
                                + " " + String.join(" ", needed) + "`, then " + removal(m, d, ""))
        );
    }

    /**
     * Puts what the classes of each of {@code ids} refer to into {@code references}, reading several jars at once.
     */
    private static void readReferences(
            Builder b,
            Project.Module m,
            List<String> ids,
            Map<String, Set<String>> references
    ) throws IOException {
        Map<String, List<Path>> todo = new LinkedHashMap<>();
        for (String id : ids) {
            Graph.Pkg p = b.graph.get(id);
            if (p != null && p.kind != Graph.Kind.LOCAL && !references.containsKey(id)) todo.put(id, b.paths(id, m));
        }
        Map<String, Set<String>> read = new ConcurrentHashMap<>();
        try {
            todo.entrySet().parallelStream().forEach(e -> {
                Set<String> r = new HashSet<>();
                try {
                    for (Path jar : e.getValue()) r.addAll(ClassFiles.referencedClassesIn(jar));
                } catch (IOException x) {
                    throw new UncheckedIOException(x);
                }
                read.put(e.getKey(), r);
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        references.putAll(read);
    }

    private static String removal(Project.Module m, Manifest.Dependency d, String command) {
        long scopes = m.manifest.dependencies.stream()
                .filter(o -> o.key().equals(d.key()))
                .count();
        return scopes > 1
                ? "remove " + d.key() + " from \"" + d.scope().key + "\""
                : command + "`jpm remove " + d.key() + "`";
    }

    private static List<Path> workspaceClasses(Builder b, Manifest.Dependency d) {
        Project.Module sib = b.project.module(d.key().artifact());
        return sib == null ? List.of() : List.of(Builder.classesDir(sib));
    }

    /**
     * Dependencies a named module's classes use but its {@code module-info.java} does not require. They compile, because
     * jpm lets the module read the class path, but not for anyone who runs or builds it with plain module semantics. What
     * it reads through another module's {@code requires transitive} is required; a workspace module without a
     * {@code module-info.java}, a jar whose file name makes no module name, and one with a package that another module
     * or the JDK has too, cannot be.
     */
    public static List<Problem> moduleRequires(Builder b, Project.Module m) {
        Path moduleInfo = Modules.moduleInfo(m.srcDirs());
        if (moduleInfo == null) return List.of();
        List<Problem> out = new ArrayList<>();
        try {
            Jdk jdk = b.jdk(m.manifest);
            Integer target = m.manifest.targetMajor();
            Map<Path, String> ids = new LinkedHashMap<>();
            for (String id : b.classpathIds(m, Builder.Cp.COMPILE))
                for (Path p : b.paths(id, m)) ids.putIfAbsent(p, id);
            Set<Path> runtime = new HashSet<>(b.classpath(m, Builder.Cp.RUNTIME));
            for (ModuleRequires.Missing x : ModuleRequires.missing(
                    Modules.declaration(jdk, moduleInfo),
                    Builder.classesDir(m),
                    List.copyOf(ids.keySet()),
                    jdk,
                    target == null ? jdk.major() : target
            )) {
                out.add(
                        Problem.warning(
                                "module-requires",
                                m.name() + " uses " + ids.get(x.jar()) + " (" + x.usedClass()
                                        + "), which its module-info.java does not require",
                                moduleInfo,
                                null
                        )
                                .withHint("add `requires " + (runtime.contains(x.jar()) ? "" : "static ") + x.module()
                                        + ";`")
                );
            }
        } catch (IOException | JpmException e) {
            out.add(Problem.error(
                    "module-requires",
                    m.name() + ": could not read its classes: "
                            + (e instanceof IOException io ? Reasons.reason(io) : e.getMessage()),
                    moduleInfo,
                    null
            ));
        }
        return out;
    }

    /**
     * Classes that two entries of the module's runtime classpath both have, so which one loads depends on the order.
     */
    public static List<Problem> duplicateClasses(Builder b, Project.Module m) {
        List<Problem> out = new ArrayList<>();
        try {
            Map<String, Path> owner = new LinkedHashMap<>();
            Map<String, List<String>> clashes = new LinkedHashMap<>();
            for (Path entry : b.runtimeClasspath(m)) {
                for (String cls : ClassFiles.classesIn(entry).keySet()) {
                    Path first = owner.putIfAbsent(cls, entry);
                    if (first != null && !first.equals(entry)) {
                        clashes.computeIfAbsent(name(first) + " and " + name(entry), k -> new ArrayList<>())
                                .add(cls.replace('/', '.'));
                    }
                }
            }
            for (Map.Entry<String, List<String>> e : clashes.entrySet()) {
                List<String> classes = e.getValue();
                out.add(
                        Problem.warning(
                                "duplicate-classes",
                                m.name() + ": " + e.getKey() + " both have " + classes.size()
                                        + (classes.size() == 1 ? " class" : " classes") + " (" + classes.getFirst()
                                        + (classes.size() > 1 ? ", ..." : "") + ")",
                                m.manifest.file,
                                null
                        )
                                .withHint("exclude one of them, or drop the dependency that brings the second copy")
                );
            }
        } catch (IOException | JpmException e) {
            out.add(Problem.error(
                    "duplicate-classes",
                    m.name() + ": could not read its classpath: "
                            + (e instanceof IOException io ? Reasons.reason(io) : e.getMessage()),
                    m.manifest.file,
                    null
            ));
        }
        return out;
    }

    private static String name(Path p) {
        return p.getFileName() == null
                ? p.toString()
                : p.getFileName().toString().equals("classes") ? p.toString() : p.getFileName().toString();
    }

    private static final Pattern TESTCASE = Pattern.compile(
            "<testcase\\s+name=\"([^\"]*)\"\\s+classname=\"([^\"]*)\"[^>]*?(?:/>|>(.*?)</testcase>)",
            Pattern.DOTALL
    );
    private static final Pattern FAILURE =
            Pattern.compile("<(failure|error)(?:\\s+message=\"([^\"]*)\")?[^>]*>(.*?)</\\1>", Pattern.DOTALL);

    /**
     * The failed tests in a JUnit XML report folder, each at its test class's source line when the stack trace names it.
     */
    public static List<Problem> testFailures(Path reports, Project.Module m) {
        List<Problem> out = new ArrayList<>();
        if (!Files.isDirectory(reports)) return out;
        try (var files = Files.list(reports)) {
            for (Path f : (Iterable<Path>) files.filter(x -> x.getFileName().toString().endsWith(".xml"))::iterator) {
                String report = f.getFileName().toString(),
                        target = report.substring(0, report.length() - 4).replaceFirst("^TEST-", "");
                String on = Manifest.KotlinTarget.KNOWN.contains(target) ? " (" + target + ")" : "";
                Matcher tc = TESTCASE.matcher(Fs.read(f));
                while (tc.find()) {
                    if (tc.group(3) == null) continue;
                    Matcher fail = FAILURE.matcher(tc.group(3));
                    if (!fail.find()) continue;
                    String cls = unescape(tc.group(2)), test = unescape(tc.group(1));
                    String msg = fail.group(2) == null ? fail.group(1) : unescape(fail.group(2));
                    Path file = null;
                    Integer line = null;
                    String simple = cls.substring(cls.lastIndexOf('.') + 1).replaceAll("\\$.*", "");
                    Matcher at =
                            Pattern.compile("at " + Pattern.quote(cls) + "[.$][^(]*\\(" + Pattern.quote(simple)
                                    + "\\.(?:java|kt):(\\d+)\\)")
                                    .matcher(fail.group(3));
                    for (Path dir : m.testDirs()) {
                        Path src = dir.resolve(cls.replaceAll("\\$.*", "").replace('.', '/') + ".java");
                        if (!Files.exists(src))
                            src = dir.resolve(cls.replaceAll("\\$.*", "").replace('.', '/') + ".kt");
                        if (Files.exists(src)) {
                            file = src;
                            if (at.find()) line = Integer.parseInt(at.group(1));
                            break;
                        }
                    }
                    out.add(Problem.error("tests", cls + " > " + test + on + ": " + msg, file, line));
                }
            }
        } catch (IOException e) {
            out.add(Problem.error(
                    "tests",
                    m.name() + ": could not read the test reports: " + Reasons.reason(e),
                    null,
                    null
            ));
        }
        return out;
    }

    private static String unescape(String s) {
        return s.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#10;", "\n")
                .replace("&amp;", "&");
    }

    /**
     * The 1-based line of a field in a manifest ({@code "patches", "<dep>"} for a member), or null when it has none.
     */
    static Integer line(Manifest mf, String... keys) {
        Jsonc.Node n = mf.root;
        for (String k : keys) {
            if (n == null || !n.isObject()) return null;
            Jsonc.Member member = n.members.get(k);
            if (member == null) return null;
            if (k.equals(keys[keys.length - 1])) return mf.line(member.keyStart);
            n = member.value;
        }
        return null;
    }
}
