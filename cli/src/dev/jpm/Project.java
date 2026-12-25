package dev.jpm;

import dev.jpm.util.JpmException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A project on disk: either a single module, or a workspace root listing several modules. Used for the
 * project being built and for Git checkouts alike.
 */
public final class Project {
    /**
     * One buildable module.
     */
    public static final class Module {
        public final Project project;
        public final Path dir;
        public final Manifest manifest;

        Module(Project project, Path dir, Manifest manifest) {
            this.project = project;
            this.dir = dir;
            this.manifest = manifest;
        }

        /**
         * The module's name, from its manifest.
         */
        public String name() {
            return manifest.name;
        }

        /**
         * Lockstep by default: a module without its own version uses the workspace version.
         * {@code JPM_VERSION_OVERRIDE} replaces every module's version, for versions only CI computes.
         */
        public String version() {
            String override = versionOverride();
            if (override != null) return override;
            if (manifest.version != null) return manifest.version;
            if (project.root.version != null) return project.root.version;
            return "0.0.0";
        }

        /**
         * The module's package id in the dependency graph: {@code workspace:<name>}.
         */
        public String id() {
            return "workspace:" + name();
        }

        /**
         * The first source folder (the only one unless the manifest lists {@code "sources"}).
         */
        public Path srcDir() {
            return srcDirs().getFirst();
        }

        /**
         * The first resource folder (the only one unless the manifest lists {@code "resources"}).
         */
        public Path assetsDir() {
            return assetsDirs().getFirst();
        }

        /**
         * The module's source folders: {@code "sources"}, or the layout's one (and {@code src/main/kotlin} for Kotlin in the Maven layout).
         */
        public List<Path> srcDirs() {
            return manifest.sourceDirs(dir);
        }

        /**
         * The module's resource folders: {@code "resources"}, or the layout's one.
         */
        public List<Path> assetsDirs() {
            return manifest.resourceDirs(dir);
        }

        /**
         * The layout's test source folder.
         */
        public Path testDir() {
            return manifest.layout.tests(dir);
        }

        /**
         * Test source folders: {@link #testDir()}, and {@code src/test/kotlin} for Kotlin in the Maven layout.
         */
        public List<Path> testDirs() {
            return manifest.testSourceDirs(dir);
        }

        /**
         * The test resource folders.
         */
        public List<Path> testResourcesDirs() {
            return manifest.testResourceDirs(dir);
        }

        /**
         * True unless the module is {@code "visibility": "internal"}.
         */
        public boolean isPublic() {
            return "public".equals(manifest.visibility);
        }

        /**
         * Directory name relative to the workspace root ("" for a single-module project).
         */
        public String relDir() {
            return project.dir.relativize(dir).toString().replace('\\', '/');
        }

        /**
         * Where the module's build output and state go: {@code .cache/build/<name>} in the project.
         */
        public Path cacheDir() {
            return project.dir.resolve(".cache").resolve("build").resolve(name());
        }

        @Override
        public String toString() {
            return name();
        }
    }

    /**
     * {@code JPM_VERSION_OVERRIDE}, or null.
     */
    public static String versionOverride() {
        String v = System.getenv("JPM_VERSION_OVERRIDE");
        return v == null || v.isBlank() ? null : v.trim();
    }

    public final Path dir;
    public final Manifest root;
    public final List<Module> modules;

    /**
     * True for {@link #isolatedView}: the one module is resolved on its own.
     */
    private final boolean view;

    private Project(Path dir, Manifest root, List<Module> modules) {
        this(dir, root, modules, false);
    }

    private Project(Path dir, Manifest root, List<Module> modules, boolean view) {
        this.dir = dir;
        this.root = root;
        this.modules = modules;
        this.view = view;
    }

    /**
     * Loads the project whose root is exactly {@code dir}.
     */
    public static Project load(Path dir) {
        return load(dir, Map.of());
    }

    private static Project load(Path dir, Map<Path, String> unsaved) {
        dir = dir.toAbsolutePath().normalize();
        Manifest root = Manifest.load(dir, null, unsaved);
        List<Module> modules = new ArrayList<>();
        Project p = new Project(dir, root, modules);
        if (root.isWorkspaceRoot()) {
            for (String rel : root.workspace) {
                Path md = dir.resolve(rel).normalize();
                if (!md.startsWith(dir))
                    throw root.error("workspace", rel, "workspace entry \"" + rel + "\" is outside the workspace");
                if (!exists(md, unsaved)) {
                    throw root.error("workspace", rel, "workspace module \"" + rel + "\" has no " + Manifest.FILE)
                            .withHint(
                                    Files.isDirectory(md)
                                            ? "add one to " + rel + "/, or take " + rel + " out of \"workspace\""
                                            : "the folder does not exist: correct the path, or take it out of "
                                                    + "\"workspace\""
                            );
                }
                Manifest m = Manifest.load(md, root, unsaved);
                if (m.isWorkspaceRoot()) {
                    throw m.error("workspace", null, "nested workspaces are not supported").withHint(
                            "list its modules in the \"workspace\" of " + root.file + ", such as \"" + rel
                                    + "/" + m.workspace.getFirst() + "\""
                    );
                }
                modules.add(new Module(p, md, m));
            }
            if (!root.dependencies.isEmpty() || !root.mains.isEmpty()) {
                throw JpmException.at(
                        root.file,
                        root.dependencies.isEmpty() ? root.lineOf("main", null) : root.dependencies.getFirst().line(),
                        "a workspace root lists modules only; move dependencies and main into a module"
                );
            }
        } else {
            modules.add(new Module(p, dir, root));
        }
        Set<String> names = new LinkedHashSet<>();
        for (Module m : modules) {
            if (!names.add(m.name()))
                throw m.manifest.error("name", null, "another workspace module is named \"" + m.name() + "\" already")
                        .withHint("give each module a \"name\" of its own");
        }
        for (Module m : modules) {
            for (Manifest.KotlinTarget t : m.manifest.otherTargets()) link(p, m, t.dependencies());
            link(p, m, m.manifest.dependencies);
        }
        if (root.isWorkspaceRoot() && root.isolated)
            throw root.error("isolated", null, "\"isolated\" applies to workspace modules, not the root");
        return p;
    }

    private static void link(Project p, Module m, List<Manifest.Dependency> dependencies) {
        for (var it = dependencies.listIterator(); it.hasNext(); ) {
            Manifest.Dependency d = it.next();
            if (!d.key().isWorkspace()) continue;
            Module target = p.module(d.key().artifact());
            if (target == null) {
                throw JpmException.at(
                        m.manifest.file,
                        d.line(),
                        "no workspace module named \"" + d.key().artifact() + "\""
                )
                        .withHint(
                                "the modules are " + String.join(", ", p.modules.stream().map(Module::name).toList())
                        );
            }
            if (!target.name().equals(d.key().artifact())) {
                it.set(new Manifest.Dependency(
                        DepKey.parse("workspace:" + target.name()),
                        d.spec(),
                        d.scope(),
                        d.line(),
                        d.exclusions(),
                        d.runtimeOnly(),
                        d.api(),
                        d.tests(),
                        d.target()
                ));
            }
            if (m.manifest.isolated) {
                throw JpmException.at(
                        m.manifest.file,
                        d.line(),
                        "an isolated module cannot depend on workspace modules"
                                + " (it is resolved in a graph of its own)"
                );
            }
            if (target.manifest.isolated) {
                throw JpmException.at(
                        m.manifest.file,
                        d.line(),
                        target.name() + " is isolated, so no module can depend on it"
                );
            }
            for (String t : m.manifest.targetsOf(d)) {
                if (target.manifest.builds(t)) continue;
                throw JpmException.at(
                        m.manifest.file,
                        d.line(),
                        target.name() + " is not built for the target " + t + ", which " + m.name() + " needs it for"
                )
                        .withHint("add \"" + t + "\": {} to the \"targets\" of its \"kotlin\""
                                + (d.target() == null && m.manifest.targets.size() > 1
                                        ? ", or move the dependency to the targets of " + m.name()
                                                + " that " + target.name() + " is built for"
                                        : ""));
            }
        }
    }

    /**
     * The modules resolved in a graph of their own ({@code "isolated": true}).
     */
    public List<Module> isolatedModules() {
        if (view) return List.of();
        return modules.stream()
                .filter(m -> m.manifest.isolated && root.isWorkspaceRoot())
                .toList();
    }

    /**
     * The modules resolved together in the workspace graph.
     */
    public List<Module> sharedModules() {
        if (view) return modules;
        return modules.stream()
                .filter(m -> !(m.manifest.isolated && root.isWorkspaceRoot()))
                .toList();
    }

    /**
     * A project holding only one isolated module of this workspace, with the workspace's root manifest:
     * what that module is resolved and built as.
     */
    public Project isolatedView(Module m) {
        if (this.view) return this;
        List<Module> one = new ArrayList<>();
        Project view = new Project(dir, root, one, true);
        one.add(new Module(view, m.dir, m.manifest));
        return view;
    }

    /**
     * Finds the project for a working directory: the nearest {@code project.jsonc}, or the workspace
     * root that lists it, also when the folders between them have manifests, as a module in another module's folder has.
     */
    public static Project find(Path cwd) {
        return find(cwd, Map.of());
    }

    /**
     * Like {@link #find(Path)}, taking the text of the manifests in {@code unsaved} (by absolute, normalized path)
     * from there instead of from disk.
     */
    public static Project find(Path cwd, Map<Path, String> unsaved) {
        Path d = cwd.toAbsolutePath().normalize();
        Path found = null;
        for (Path p = d; p != null; p = p.getParent()) {
            if (exists(p, unsaved)) {
                found = p;
                break;
            }
        }
        if (found == null) {
            throw Manifest.notFound("No " + Manifest.FILE + " found in " + d + " or any parent directory", d);
        }
        for (Path p = found.getParent(); p != null; p = p.getParent()) {
            if (exists(p, unsaved)) {
                Manifest m = Manifest.load(p, null, unsaved);
                if (m.isWorkspaceRoot()) {
                    for (String rel : m.workspace) {
                        if (p.resolve(rel).normalize().equals(found)) return load(p, unsaved);
                    }
                }
            }
        }
        return load(found, unsaved);
    }

    private static boolean exists(Path dir, Map<Path, String> unsaved) {
        Path file = dir.resolve(Manifest.FILE);
        return unsaved.containsKey(file) || Files.exists(file);
    }

    /**
     * The module with this name, or else in this folder (relative to the root); null when there is none.
     */
    public Module module(String nameOrDir) {
        for (Module m : modules)
            if (m.name().equals(nameOrDir)) return m;
        for (Module m : modules)
            if (m.relDir().equals(nameOrDir) || m.dir.getFileName().toString().equals(nameOrDir)) return m;
        return null;
    }

    /**
     * The module containing the path, or the only module.
     */
    public Module moduleAt(Path cwd) {
        Path c = cwd.toAbsolutePath().normalize();
        Module best = null;
        for (Module m : modules) {
            if (c.startsWith(m.dir) && (best == null || m.dir.getNameCount() > best.dir.getNameCount())) best = m;
        }
        if (best != null && (best.dir != dir || modules.size() == 1)) return best;
        return modules.size() == 1 ? modules.getFirst() : null;
    }

    /**
     * The root manifest as a module, for scripts and hooks declared on a workspace root.
     */
    public Module rootModule() {
        if (!root.isWorkspaceRoot()) return modules.getFirst();
        return new Module(this, dir, root);
    }

    /**
     * The Maven repositories the project resolves from: the root's, then those that workspace modules add, in
     * workspace order, each once.
     */
    public List<String> repositories() {
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String r : root.repositories)
            if (seen.add(r.replaceAll("/+$", ""))) out.add(r);
        for (Module m : modules) {
            for (String r : m.manifest.repositories)
                if (seen.add(r.replaceAll("/+$", ""))) out.add(r);
        }
        return out;
    }

    /**
     * The project's {@code project.lock}, next to the root manifest.
     */
    public Path lockFile() {
        return dir.resolve(Manifest.LOCK);
    }

    /**
     * Workspace modules in build order.
     */
    public List<Module> buildOrder() {
        Map<String, Module> byName = new LinkedHashMap<>();
        for (Module m : modules) byName.put(m.name(), m);
        List<Module> out = new ArrayList<>();
        Set<String> done = new LinkedHashSet<>();
        for (Module m : modules) visit(m, byName, done, new LinkedHashSet<>(), out);
        return out;
    }

    private void visit(Module m, Map<String, Module> byName, Set<String> done, Set<String> stack, List<Module> out) {
        if (done.contains(m.name())) return;
        stack.add(m.name());
        for (Manifest.Dependency d : m.manifest.declaredDependencies()) {
            if (!d.key().isWorkspace()) continue;
            Module target = module(d.key().artifact());
            if (stack.contains(target.name())) {
                List<String> cycle = new ArrayList<>(stack);
                cycle = cycle.subList(cycle.indexOf(target.name()), cycle.size());
                throw JpmException.at(
                        m.manifest.file,
                        d.line(),
                        "the workspace modules depend on each other in a circle: " + String.join(" -> ", cycle)
                                + " -> " + target.name()
                )
                        .withHint("move what they share into a module that depends on none of them");
            }
            visit(target, byName, done, stack, out);
        }
        stack.remove(m.name());
        done.add(m.name());
        out.add(m);
    }
}
