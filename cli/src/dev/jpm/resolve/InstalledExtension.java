package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Compiler;
import dev.jpm.build.Env;
import dev.jpm.build.NativeExtensions;
import dev.jpm.git.GitRepo;
import dev.jpm.maven.MavenRepo;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.util.Releases;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * An installed extension: declared in a project's {@code "extensions"}, or installed with {@code jpm add -g} for
 * {@code jpm x} (ADR 0030), with the manifest it describes itself in (ADR 0023).
 *
 * @param descriptor the {@code "extension"} block of its manifest
 * @param source     {@code project}, {@code global}, or {@code not installed} for one {@code jpm x} runs once
 * @param key        its dependency key
 * @param spec       the version it was declared or installed with
 * @param pkg        its locked package
 * @param project    the one-dependency project it is resolved and built as
 * @param graph      that project's resolved graph
 * @param module     its Git module, whose checkout is its source root
 * @param added      for a global extension, when it was added (milliseconds), else 0
 */
public record InstalledExtension(
        Manifest.ExtensionDescriptor descriptor,
        String source,
        DepKey key,
        String spec,
        Graph.Pkg pkg,
        Project project,
        Graph graph,
        GitModule module,
        long added
) {
    /**
     * The extension's id, such as {@code java-package-manager/maven-publish}.
     */
    public String id() {
        return descriptor.id();
    }

    /**
     * True for an extension installed with {@code jpm add -g}.
     */
    public boolean global() {
        return source.equals("global");
    }

    /**
     * Where {@code jpm add -g} installs extensions: one folder per id, {@code <owner>/<name>}.
     */
    public static Path globalRoot() {
        return Fs.home().resolve("global");
    }

    /**
     * The extensions a project declares, in the order of its {@code "extensions"}; {@code g} is the project's graph,
     * with an {@code "extensions"} section for each.
     */
    public static List<InstalledExtension> ofProject(Project p, Graph g) {
        List<InstalledExtension> out = new ArrayList<>();
        for (Manifest.ExtensionDecl d : p.root.declaredExtensions) {
            Graph eg = g.extensions.get(d.name());
            if (eg == null) {
                throw new JpmException(Manifest.LOCK + " has no section for the extension " + d.key())
                        .withHint("run `jpm install`");
            }
            InstalledExtension e = load(Extensions.project(p, d), eg, d.key(), d.spec(), "project", 0);
            if (e.descriptor.scope() == Manifest.ExtensionScope.GLOBAL) {
                throw JpmException.at(
                        p.root.file,
                        d.line(),
                        e.id() + " is a global extension (its scope is \"global\"), so a project cannot declare it"
                )
                        .withHint("install it with `jpm add -g " + d.key() + "` and run it with `jpm x`");
            }
            for (InstalledExtension o : out) {
                if (o.id().equals(e.id()))
                    throw JpmException.at(
                            p.root.file,
                            d.line(),
                            o.key() + " and " + d.key() + " are both the extension " + e.id()
                    );
            }
            out.add(e);
        }
        return out;
    }

    /**
     * The extensions installed with {@code jpm add -g}, in the order they were added. With {@code install}, each is
     * brought up to date with its own lockfile (as running it needs); without, only what is locked is read, and an
     * extension that cannot be read is left out.
     */
    public static List<InstalledExtension> global(boolean install) {
        List<InstalledExtension> out = new ArrayList<>();
        for (Path dir : globalDirs()) {
            try {
                out.add(loadGlobal(dir, install));
            } catch (JpmException e) {
                if (install) Log.warn("skipping the global extension in " + dir + ": " + e.summary());
                else Log.debug("skipping the global extension in " + dir + ": " + e.getMessage());
            }
        }
        out.sort(Comparator.comparingLong(InstalledExtension::added).thenComparing(InstalledExtension::id));
        return out;
    }

    /**
     * The folders of the global extensions, {@code ~/.jpm/global/<owner>/<name>}.
     */
    public static List<Path> globalDirs() {
        List<Path> dirs = new ArrayList<>();
        Path root = globalRoot();
        if (!Files.isDirectory(root)) return dirs;
        try (var owners = Files.list(root)) {
            for (Path owner : owners.sorted().toList()) {
                if (!Files.isDirectory(owner) || owner.getFileName().toString().startsWith(".")) continue;
                try (var names = Files.list(owner)) {
                    names.filter(d -> Files.isRegularFile(d.resolve(Manifest.FILE))).sorted().forEach(dirs::add);
                }
            }
        } catch (IOException e) {
            throw JpmException.io("Could not read " + root, e);
        }
        return dirs;
    }

    /**
     * The global extension installed in {@code dir}, a project with the extension as its one dependency.
     */
    public static InstalledExtension loadGlobal(Path dir, boolean install) {
        Project p = Project.load(dir);
        if (p.root.dependencies.size() != 1)
            throw new JpmException(dir + " is not a global extension made by `jpm add -g`")
                    .withHint("delete the folder if nothing else needs it");
        Manifest.Dependency d = p.root.dependencies.getFirst();
        Graph g;
        if (install) {
            g = Install.run(p, new MavenRepo(p.repositories()), Install.Options.normal());
        } else {
            Lockfile lock = Lockfile.read(p.lockFile());
            if (lock == null)
                throw new JpmException(dir + " has no " + Manifest.LOCK).withHint("`jpm update -g` writes it");
            g = lock.graph;
        }
        long added = 0;
        Path stamp = dir.resolve("added");
        if (Files.isRegularFile(stamp)) {
            try {
                added = Long.parseLong(Fs.read(stamp).strip());
            } catch (NumberFormatException ignored) {
                added = 0;
            }
        }
        return load(p, g, d.key(), d.spec(), "global", added);
    }

    /**
     * Reads the manifest of the extension {@code key}, resolved in {@code g} as the one dependency of {@code project}.
     */
    public static InstalledExtension load(
            Project project,
            Graph g,
            DepKey key,
            String spec,
            String source,
            long added
    ) {
        Graph.Pkg pkg = g.get(key.toString());
        if (pkg == null) throw new JpmException(key + " is not resolved").withHint("run `jpm install`");
        if (pkg.kind != Graph.Kind.GIT || pkg.commit == null) {
            throw new JpmException(
                    key + " is not an extension: jpm reads an extension's manifest from its Git repository"
            )
                    .withHint("declare extensions by their Git key, such as github:owner/repo");
        }
        GitModule module = GitModule.locate(key, pkg.commit);
        Manifest.ExtensionDescriptor d = module.manifest().extension;
        if (d == null) {
            throw new JpmException(key + " is not an extension: its " + Manifest.FILE + " has no \"extension\"")
                    .withHint("add it as a dependency of a module instead, in \"runtime\", \"dev\" or \"test\"");
        }
        return new InstalledExtension(d, source, key, spec, pkg, project, g, module, added);
    }

    /**
     * The environment variable with the runtime classpath of an extension a {@code java:<class>} run starts, entries
     * joined with the platform's path separator: the one it runs with on the JVM, set for a native run too, so that a
     * native binary can start a class of its extension on a JVM (ADR 0024).
     */
    public static final String CLASSPATH_VARIABLE = "JPM_EXTENSION_CLASSPATH";

    /**
     * The environment variable with the {@code java} executable jpm starts a {@code java:<class>} run with on the JVM,
     * the one of {@link #JAVA_HOME_VARIABLE}, set for a native run too.
     */
    public static final String JAVA_VARIABLE = "JPM_EXTENSION_JAVA";

    /**
     * The environment variable with the home of the extension's own JDK ({@link #jdk}) for a {@code java:<class>} run:
     * a native binary that reads the platform's classes from a JDK on disk, as jpm-format's does, takes that one
     * (ADR 0028).
     */
    public static final String JAVA_HOME_VARIABLE = "JPM_JAVA_HOME";

    /**
     * The environment variable with the folder an extension caches in, for every run ({@link #cache}).
     */
    public static final String CACHE_VARIABLE = "JPM_EXTENSION_CACHE";

    /**
     * The folder in jpm's home with the caches of all extensions, which CI keeps as a whole (ADR 0037).
     */
    public static final String CACHES = "extension-cache";

    /**
     * How a {@code "run"} of the extension is started.
     *
     * @param command the command line
     * @param env     the environment it adds to the one of the call: {@link #CACHE_VARIABLE}, and for a
     *                {@code java:<class>} run {@link #CLASSPATH_VARIABLE}, {@link #JAVA_VARIABLE} and
     *                {@link #JAVA_HOME_VARIABLE}
     */
    public record Launch(List<String> command, Map<String, String> env) {
    }

    /**
     * How to start {@code run} (a command's {@code "run"}, in the form of ADR 0023) followed by {@code args}:
     * {@code java:<class>} runs the class's native binary when the extension declares {@code "native"} and one was
     * downloaded from its release (ADR 0028) or built when it was installed (ADR 0024), otherwise the class with the
     * extension's own JDK ({@link #jdk}) and classpath, and either way with {@link #CLASSPATH_VARIABLE},
     * {@link #JAVA_VARIABLE} and {@link #JAVA_HOME_VARIABLE} set (a native run whose JDK or classpath cannot be had
     * runs without them); {@code release:<asset>} runs that file of its release, downloaded first when it is not there
     * yet (ADR 0035); a path is a file of the extension (with {@code {os}} and {@code {arch}} replaced, and
     * {@code .exe} on Windows), anything else a program on PATH.
     */
    public Launch launch(List<String> run, List<String> args) {
        return launch(run, args, NativeExtensions.standard(), this::classpath, this::jdk);
    }

    /**
     * The JDK the extension is built with and runs on: the one its {@code "java"} names, installed first if it is missing
     * and jpm may install JDKs, whatever JDK the machine or the project uses; any JDK when it names none.
     *
     * @throws JpmException when there is none, saying which extension needs it
     */
    public Jdk jdk() {
        String java = module.manifest().java;
        try {
            return Toolchain.require(JavaSpec.parse(java));
        } catch (JpmException e) {
            throw java == null ? e : e.withMessage(id() + " needs the JDK its \"java\" names: " + e.getMessage());
        }
    }

    Launch launch(
            List<String> run,
            List<String> args,
            NativeExtensions natives,
            Supplier<List<Path>> classpath,
            Supplier<Jdk> jdk
    ) {
        List<String> out = new ArrayList<>();
        Map<String, String> env = new LinkedHashMap<>();
        env.put(CACHE_VARIABLE, cache().toString());
        String first = run.getFirst();
        if (first.startsWith("java:")) {
            String main = first.substring(5);
            Optional<Path> binary = descriptor.nativeImage()
                    ? natives.find(id(), nativeVersion(), main, nativeArgs())
                    : Optional.empty();
            if (binary.isPresent()) {
                Log.debug("running " + main + " of " + id() + " natively: " + binary.get());
                try {
                    env.putAll(variables(jdk.get(), Compiler.join(classpath.get())));
                } catch (JpmException e) {
                    Log.debug(
                            "running " + main + " of " + id() + " without " + CLASSPATH_VARIABLE + ": " + e.getMessage()
                    );
                }
                out.add(binary.get().toString());
            } else {
                Jdk own = jdk.get();
                String cp = Compiler.join(classpath.get());
                env.putAll(variables(own, cp));
                out.add(own.java());
                out.add("-cp");
                out.add(cp);
                out.add(main);
            }
        } else if (first.startsWith(Manifest.RELEASE_RUN)) {
            String asset = programAsset(first.substring(Manifest.RELEASE_RUN.length()));
            out.add(natives.program(id(), nativeVersion(), releaseOf(asset)).toString());
        } else {
            out.add(program(first).toString());
        }
        out.addAll(run.subList(1, run.size()));
        out.addAll(args);
        return new Launch(out, env);
    }

    /**
     * The folder the extension caches in, the same for each of its versions; the extension creates it.
     */
    public Path cache() {
        return Fs.home().resolve(CACHES).resolve(id());
    }

    private static Map<String, String> variables(Jdk jdk, String classpath) {
        return Map.of(
                CLASSPATH_VARIABLE,
                classpath,
                JAVA_VARIABLE,
                jdk.java(),
                JAVA_HOME_VARIABLE,
                jdk.home().toString()
        );
    }

    /**
     * The schema of the settings file it declares (ADR 0026), as editors get it: its {@code https://} URL, or the
     * absolute path of the file in the extension's checkout, which is checked out when it is not yet; null when it
     * declares no settings.
     */
    public String settingsSchema() {
        Manifest.ExtensionSettings s = descriptor.settings();
        if (s == null) return null;
        if (s.schemaIsUrl()) return s.schema();
        return module.checkout().resolve(s.schema()).toString();
    }

    /**
     * The schema path it declares when its repository has no such file at the locked commit, else null: read from Git,
     * without checking it out.
     */
    public String missingSettingsSchema() {
        Manifest.ExtensionSettings s = descriptor.settings();
        if (s == null || s.schemaIsUrl()) return null;
        String path = module.subdir().isEmpty() ? s.schema() : module.subdir() + "/" + s.schema();
        return GitRepo.of(key).show(pkg.commit, path) == null ? s.schema() : null;
    }

    /**
     * The extension's runtime classpath: its jar, built from its checkout when needed, and its dependencies.
     */
    public List<Path> classpath() {
        MavenRepo repo = new MavenRepo(project.repositories());
        Install.addRepositories(graph, repo);
        Builder b = new Builder(project, graph, repo, Env.Mode.PRODUCTION);
        return b.classpath(project.modules.getFirst(), Builder.Cp.RUNTIME);
    }

    /**
     * The version its native binaries are kept by: the locked commit.
     */
    public String nativeVersion() {
        return pkg.commit;
    }

    /**
     * The {@code "nativeArgs"} of its own manifest, which native-image gets when it is built natively, as for
     * {@code jpm build --native}.
     */
    public List<String> nativeArgs() {
        return module.manifest().nativeArgs;
    }

    /**
     * The binary its release may publish for {@code mainClass} on this platform: the release of its locked tag
     * ({@link DepKey#releaseUrl}), and the asset {@link #releaseAsset}; null for an extension from another host than
     * GitHub, or locked to a branch or commit rather than a tag (ADR 0028).
     */
    public NativeExtensions.Release release(String mainClass) {
        return releaseOf(releaseAsset(mainClass));
    }

    private NativeExtensions.Release releaseOf(String asset) {
        String url = key.releaseUrl(pkg.tag);
        return url == null ? null : new NativeExtensions.Release(url, asset);
    }

    /**
     * The name of the asset a {@code release:<asset>} run means on this platform: {@code {os}} and {@code {arch}}
     * replaced, and {@code .exe} added on Windows unless the name ends in it.
     */
    public static String programAsset(String asset) {
        String name = asset.replace("{os}", os()).replace("{arch}", arch());
        return os().equals("windows") && !name.endsWith(".exe") ? name + ".exe" : name;
    }

    /**
     * Downloads the programs its {@code release:<asset>} runs name (ADR 0035), when the extension is installed or
     * updated, so that no call waits for them. One that cannot be had is a warning, since the extension may have
     * others and the project other extensions; a call that needs it tries again and fails.
     *
     * @throws JpmException when one does not match its release's {@code SHA256SUMS}
     */
    public void downloadPrograms(NativeExtensions natives) {
        downloadPrograms(natives, this::releaseOf);
    }

    void downloadPrograms(NativeExtensions natives, Function<String, NativeExtensions.Release> releases) {
        for (String program : descriptor.releasePrograms()) {
            try {
                natives.program(id(), nativeVersion(), releases.apply(programAsset(program)));
            } catch (JpmException e) {
                if (e.getCause() instanceof Releases.ChecksumMismatch) throw e;
                Log.warn(e.summary());
            }
        }
    }

    /**
     * The name of the asset of its release with the binary for {@code mainClass} on this platform:
     * {@code <name>-<os>-<arch>} for an extension whose runs name one class, and {@code <name>-<class>-<os>-<arch>}
     * (the fully qualified class) for each of several; {@code <name>} is the last part of its id, {@code <os>} and
     * {@code <arch>} are as {@link #os()} and {@link #arch()} name them, and {@code .exe} is added on Windows, as for
     * jpm's own binaries ({@code jpm-linux-x64}).
     */
    public String releaseAsset(String mainClass) {
        String name = id().substring(id().lastIndexOf('/') + 1);
        String prefix = descriptor.javaMains().size() > 1 ? name + "-" + mainClass : name;
        return prefix + "-" + os() + "-" + arch() + (os().equals("windows") ? ".exe" : "");
    }

    /**
     * Downloads or builds a native binary for every {@code java:<class>} the extension runs
     * ({@link Manifest.ExtensionDescriptor#javaMains}), when it declares {@code "native": true} and native builds are
     * on: the binary its release publishes for the platform, checked against the release's {@code SHA256SUMS}
     * (ADR 0028), else one built with its classpath and its own Java version (ADR 0024). Called when the extension is
     * installed or updated, never on a call; a binary that is already there is kept, and a build that fails leaves
     * the class on the JVM with a warning. The extension's jar is built only for classes that are not downloaded. The
     * programs of {@link #downloadPrograms} are downloaded first, whether or not it declares {@code "native"}.
     *
     * @throws JpmException when a downloaded binary does not match its release's {@code SHA256SUMS}
     */
    public void buildNative(NativeExtensions natives) {
        downloadPrograms(natives);
        buildNative(natives, this::classpath, this::release);
    }

    /**
     * Downloads the native binaries the extension's release publishes, as {@link #buildNative(NativeExtensions)} does,
     * but builds none: a class without one runs on the JVM. For an extension that runs once, where a build of minutes
     * costs more than it saves.
     */
    public void downloadNative(NativeExtensions natives) {
        downloadNative(natives, this::release);
    }

    private List<String> downloadNative(NativeExtensions natives, Function<String, NativeExtensions.Release> releases) {
        if (!descriptor.nativeImage() || !natives.enabled()) return List.of();
        List<String> missing = new ArrayList<>();
        for (String main : descriptor.javaMains()) {
            if (natives.download(id(), nativeVersion(), main, releases.apply(main)).isEmpty()) missing.add(main);
        }
        return missing;
    }

    void buildNative(NativeExtensions natives, Supplier<List<Path>> classpath) {
        buildNative(natives, classpath, this::release);
    }

    void buildNative(
            NativeExtensions natives,
            Supplier<List<Path>> classpath,
            Function<String, NativeExtensions.Release> releases
    ) {
        List<String> mains = downloadNative(natives, releases);
        if (mains.isEmpty()) return;
        List<Path> cp;
        try {
            cp = classpath.get();
        } catch (JpmException e) {
            Log.warn("Could not build " + id() + " natively (" + e.summary() + "); it runs on the JVM");
            return;
        }
        JavaSpec java = JavaSpec.parse(module.manifest().java);
        for (String main : mains) natives.build(id(), nativeVersion(), cp, main, java, nativeArgs());
    }

    private Path program(String first) {
        String name = first.replace("{os}", os()).replace("{arch}", arch());
        boolean win = os().equals("windows");
        boolean path = name.contains("/") || name.contains("\\") || !first.equals(name);
        Path root = module.checkout();
        for (String candidate : win && !name.endsWith(".exe") ? List.of(name, name + ".exe") : List.of(name)) {
            Path f = root.resolve(candidate).normalize();
            if (f.startsWith(root) && Files.isRegularFile(f)) {
                if (!win && !Files.isExecutable(f)) {
                    try {
                        f.toFile().setExecutable(true);
                    } catch (SecurityException ignored) {
                        Log.debug("could not make " + f + " executable");
                    }
                }
                return f;
            }
        }
        if (!path) {
            Path onPath = Exec.which(name);
            if (onPath != null) return onPath;
        }
        throw new JpmException(id() + " runs \"" + name + "\", which is "
                + (path ? "not a file of the extension" : "neither a file of the extension nor a program on PATH"));
    }

    /**
     * The operating system as {@code {os}} in a {@code "run"} names it: {@code linux}, {@code macos} or {@code windows}.
     */
    public static String os() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win") ? "windows" : os.contains("mac") || os.contains("darwin") ? "macos" : "linux";
    }

    /**
     * The architecture as {@code {arch}} in a {@code "run"} names it: {@code x64} or {@code arm64}.
     */
    public static String arch() {
        String a = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return a.equals("aarch64") || a.equals("arm64") ? "arm64" : "x64";
    }
}
