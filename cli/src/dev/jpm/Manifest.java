package dev.jpm;

import dev.jpm.api.json.Jsonc;
import dev.jpm.impl.ManifestReader;
import dev.jpm.impl.ScopeChecks;
import dev.jpm.impl.TargetReader;
import dev.jpm.util.Fs;
import dev.jpm.util.Http;
import dev.jpm.util.JpmException;
import dev.jpm.util.Strings;
import dev.jpm.version.Version;
import dev.jpm.version.VersionSpec;
import dev.jpm.version.VersionSpecs;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * The parsed {@code project.jsonc}.
 */
public final class Manifest {
    public static final String FILE = "project.jsonc";
    public static final String LOCK = "project.lock";
    /**
     * The JSON Schema of project.jsonc, src/assets/dev/jpm/project.schema.json, as attached to every release.
     */
    public static final String SCHEMA_URL =
            "https://github.com/java-package-manager/jpm/releases/latest/download/project.schema.json";

    /**
     * The schema of one jpm release, which never changes: what a manifest pins to describe exactly that jpm's fields.
     */
    public static String versionedSchemaUrl(String version) {
        return "https://github.com/java-package-manager/jpm/releases/download/" + version + "/project.schema.json";
    }

    /**
     * Every top-level field jpm reads. The schema describes the same set (SchemaTest checks).
     */
    public static final Set<String> FIELDS = Set.of(
            "name",
            "version",
            "group",
            "java",
            "target",
            "main",
            "runtime",
            "dev",
            "test",
            "define",
            "scripts",
            "hooks",
            "patches",
            "workspace",
            "visibility",
            "isolated",
            "repositories",
            "defineClass",
            "javacArgs",
            "nativeArgs",
            "testJvmArgs",
            "testJobs",
            "splitTests",
            "kotlin",
            "groovy",
            "scala",
            "exclude",
            "layout",
            "sources",
            "resources",
            "filter",
            "relocate",
            "minify",
            "package",
            "artifactName",
            "description",
            "license",
            "url",
            "extensions",
            "extension",
            "minimumReleaseAge",
            "releaseAgeExceptions",
            "trustedKeys",
            "jpm",
            "$schema"
    );

    /**
     * The dependency sections of a manifest; {@link #key} is the section's name in {@code project.jsonc}.
     */
    public enum Scope {
        RUNTIME("runtime"), DEV("dev"), TEST("test");
        public final String key;

        Scope(String key) {
            this.key = key;
        }
    }

    /**
     * A script with {@code "generates"}: jpm runs it before compiling, into a folder of its own ({@code JPM_GENERATED}),
     * whenever its inputs or its definition changed, and adds the folder to the module's sources or resources.
     *
     * @param name   the script's name
     * @param kind   {@code sources} or {@code resources}
     * @param inputs files and folders, relative to the module, whose changes make it run again
     */
    public record Generator(String name, String kind, List<String> inputs) {
    }

    /**
     * The type of a define, which is the type of its constant in the generated class.
     */
    public enum DefineType {
        STRING, INT, BOOLEAN
    }

    /**
     * A {@code define} entry. {@code value}/{@code env}/{@code defaultValue} may be null.
     */
    public record Define(String name, DefineType type, Object value, String env, Object defaultValue, int line) {
        public boolean hasSource() {
            return value != null || env != null;
        }
    }

    /**
     * Options of a patch: {@code dependencies} are compile-only for the patched classes (resolved with the
     * project, never on anyone's runtime classpath); {@code release} compiles them for a newer Java than
     * the library's own bytecode level.
     */
    public record PatchOptions(List<Dependency> dependencies, Integer release) {
    }

    /**
     * A declared dependency. Written as a version string, or as an object
     * {@code {"version": "...", "exclude": [...], "runtimeOnly": true}}. {@code api}: a dev dependency that
     * consumers compile against too (Gradle's compileOnlyApi); never at run time.
     *
     * <p>{@code tests}: a {@code test} dependency on a workspace module that brings that module's compiled tests too
     * (Gradle's test fixtures), so tests can share base classes and helpers.
     *
     * <p>{@code target}: the one of the module's {@link #targets} that the dependency is for, in whose section it is
     * declared; null for a dependency in the manifest's own sections, which every target has.
     */
    public record Dependency(
            DepKey key,
            String spec,
            Scope scope,
            int line,
            Set<String> exclusions,
            boolean runtimeOnly,
            boolean api,
            boolean tests,
            String target
    ) {
        /**
         * A dependency in the manifest's own sections.
         */
        public Dependency(
                DepKey key,
                String spec,
                Scope scope,
                int line,
                Set<String> exclusions,
                boolean runtimeOnly,
                boolean api,
                boolean tests
        ) {
            this(key, spec, scope, line, exclusions, runtimeOnly, api, tests, null);
        }

        /**
         * This dependency, declared for one target.
         */
        public Dependency forTarget(String name) {
            return new Dependency(key, spec, scope, line, exclusions, runtimeOnly, api, tests, name);
        }

        /**
         * Where the manifest declares it: the names of the objects down to its section, such as {@code runtime}, or
         * {@code kotlin}, {@code targets}, {@code js}, {@code runtime}.
         */
        public List<String> section() {
            return target == null ? List.of(scope.key) : List.of("kotlin", "targets", target, scope.key);
        }

        /**
         * How messages name its section: {@code runtime}, or {@code js runtime} for a target's own.
         */
        public String scopeName() {
            return target == null ? scope.key : target + " " + scope.key;
        }

        /**
         * A dependency with no options.
         */
        public Dependency(DepKey key, String spec, Scope scope, int line) {
            this(key, spec, scope, line, Set.of(), false, false, false);
        }

        /**
         * A dependency with exclusions, and runtime-only or not.
         */
        public Dependency(DepKey key, String spec, Scope scope, int line, Set<String> exclusions, boolean runtimeOnly) {
            this(key, spec, scope, line, exclusions, runtimeOnly, false, false);
        }

        /**
         * A dependency with exclusions, runtime-only or not, and {@code "api"} or not.
         */
        public Dependency(
                DepKey key,
                String spec,
                Scope scope,
                int line,
                Set<String> exclusions,
                boolean runtimeOnly,
                boolean api
        ) {
            this(key, spec, scope, line, exclusions, runtimeOnly, api, false);
        }
    }

    /**
     * {@code "kotlin"}: the module has Kotlin sources, compiled with this Kotlin version. {@code plugins} are compiler
     * plugins as {@code group:artifact} (version: the Kotlin version) or {@code group:artifact:version}, or the short
     * name of one of Kotlin's own ({@code "assignment"} is {@code org.jetbrains.kotlin:kotlin-assignment-compiler-plugin-embeddable});
     * {@code args} go to kotlinc, {@code -J} entries to the JVM running it.
     */
    public record Kotlin(String version, List<String> plugins, List<String> args) {
        /**
         * Kotlin's own compiler plugins, by the short names "plugins" accepts.
         */
        public static final Set<String> BUILT_IN = Set.of(
                "assignment",
                "sam-with-receiver",
                "allopen",
                "noarg",
                "serialization",
                "lombok",
                "power-assert",
                "parcelize",
                "atomicfu",
                "js-plain-objects",
                "compose"
        );

        /**
         * Maven coordinates (group:artifact:version) of each plugin.
         */
        public List<String> pluginCoordinates() {
            List<String> out = new ArrayList<>();
            for (String p : plugins) {
                if (!p.contains(":"))
                    out.add("org.jetbrains.kotlin:kotlin-" + p + "-compiler-plugin-embeddable:" + version);
                else out.add(p.split(":").length == 2 ? p + ":" + version : p);
            }
            return out;
        }
    }

    /**
     * A platform the module's Kotlin is built for ({@code "kotlin": {"targets": {...}}}).
     *
     * @param name         Kotlin's name for it: one of {@link #KNOWN}
     * @param args         arguments of the compiler for this target, after the module's
     * @param dependencies dependencies of this target alone
     * @param main         the main function of a Kotlin/Native program, such as {@code com.example.main}; null when the module is
     *                     a library there, and for the other targets
     * @param line         its line in the manifest
     */
    public record KotlinTarget(String name, List<String> args, List<Dependency> dependencies, String main, int line) {
        /**
         * The JVM: what a module without {@code "targets"} is built for.
         */
        public static final String JVM = "jvm";
        /**
         * JavaScript.
         */
        public static final String JS = "js";
        /**
         * WebAssembly with a JavaScript host: a browser or Node.js.
         */
        public static final String WASM_JS = "wasmJs";
        /**
         * WebAssembly for hosts with the WebAssembly System Interface.
         */
        public static final String WASM_WASI = "wasmWasi";
        /**
         * The targets of Kotlin/Native.
         */
        public static final List<String> NATIVE = List.of(
                "linuxX64",
                "linuxArm64",
                "macosX64",
                "macosArm64",
                "mingwX64",
                "iosArm64",
                "iosSimulatorArm64",
                "iosX64",
                "tvosArm64",
                "tvosSimulatorArm64",
                "tvosX64",
                "watchosArm32",
                "watchosArm64",
                "watchosDeviceArm64",
                "watchosSimulatorArm64",
                "watchosX64",
                "androidNativeArm32",
                "androidNativeArm64",
                "androidNativeX64",
                "androidNativeX86"
        );
        /**
         * The targets jpm builds.
         */
        public static final List<String> KNOWN =
                Stream.concat(Stream.of(JVM, JS, WASM_JS, WASM_WASI), NATIVE.stream()).toList();

        /**
         * Whether Kotlin/Native builds the target.
         */
        public static boolean isNative(String target) {
            return NATIVE.contains(target);
        }

        /**
         * The name the Kotlin/Native compiler and published libraries have for one of its targets: {@code linux_x64}.
         */
        public static String konan(String target) {
            return target.replace("androidNative", "android")
                    .replaceAll("([a-z])([A-Z])", "$1_$2")
                    .toLowerCase(Locale.ROOT);
        }

        /**
         * The family a target shares code with, whose folders are between the module's and its own: {@code native} or
         * {@code wasm}; null when there is none.
         */
        public static String family(String target) {
            if (isNative(target)) return "native";
            return target.equals(WASM_JS) || target.equals(WASM_WASI) ? "wasm" : null;
        }

        /**
         * Its family, when it has one, and the target.
         */
        static List<String> andFamily(String target) {
            return family(target) == null ? List.of(target) : List.of(family(target), target);
        }
    }

    public final Path file;
    public final String source;
    public final Jsonc.Node root;
    private final ManifestReader reader;

    public final String name;
    public final String version;
    public final String group;
    public final String java;
    public final String target;
    /**
     * Entry points: name to class. A single {@code main} string is stored under "main".
     */
    public final Map<String, String> mains;

    public final List<Dependency> dependencies;
    public final Map<String, Define> defines;
    /**
     * Values this project provides for defines declared by its dependencies: dep key to (name to value).
     */
    public final Map<String, Map<String, Object>> libraryDefines;

    public final Map<String, String> scripts;
    /**
     * Dependencies of {@code .java} scripts, by script name: dependency key to version, resolved apart from the project.
     */
    public final Map<String, Map<String, String>> scriptDependencies;
    /**
     * Scripts that generate code, by name: run before compiling, their output added to the sources or resources.
     */
    public final Map<String, Generator> generators;

    public final Map<String, String> hooks;
    /**
     * Patched dependency to its patch file.
     */
    public final Map<String, String> patches;
    /**
     * Patched dependency to the options of its patch (a patch given as an object); absent for a plain path.
     */
    public final Map<String, PatchOptions> patchOptions;

    public final List<String> workspace;
    public final String visibility;
    /**
     * Resolved in its own graph, so its dependencies do not move the other modules' versions.
     */
    public final boolean isolated;

    public final List<String> repositories;
    /**
     * The jpm the project runs with ({@code "jpm"}, only in the workspace root): a version, or a range that
     * {@code project.lock} pins (ADR 0020). Null when it names none.
     */
    public final String jpmVersion;
    /**
     * How old a version must be before jpm picks it and {@code jpm check} accepts it locked (ADR 0018); null for no minimum.
     */
    public final Duration minimumReleaseAge;
    /**
     * Package id to the one version of it that may be younger than {@link #minimumReleaseAge}.
     */
    public final Map<String, String> releaseAgeExceptions;
    /**
     * OpenPGP key fingerprint (upper case, no spaces) to the package patterns the key may sign; empty when signatures
     * are not checked (see {@code dev.jpm.signing.Signatures}).
     */
    public final Map<String, List<String>> trustedKeys;

    public final String defineClass;
    public final List<String> javacArgs;
    public final List<String> nativeArgs;
    /**
     * Options for the JVM that runs the tests, e.g. {@code --add-opens} or {@code -Xmx2g}.
     */
    public final List<String> testJvmArgs;
    /**
     * How many JVMs run tests at the same time ({@code "testJobs"}, only in the workspace root), or null.
     */
    public final Integer testJobs;
    /**
     * Whether jpm may run the module's test classes in several JVMs at the same time, true unless the manifest says no.
     */
    public final boolean splitTests;
    /**
     * Packages left out of what this module's {@code runtime} and {@code dev} dependencies bring in, like an exclusion on
     * each of them (Gradle's {@code configurations.all { exclude(...) }} for what the platform provides). {@code test}
     * dependencies are not affected. A workspace module adds its own to the root's.
     */
    public final Set<String> exclude;
    /**
     * Kotlin settings, or null for a module without Kotlin.
     */
    public final Kotlin kotlin;
    /**
     * The platforms the module's Kotlin is built for, by name, in the manifest's order; empty for a module that does not
     * list any, which is built for the JVM.
     */
    public final Map<String, KotlinTarget> targets;
    /**
     * {@code "groovy"}: the Groovy version that compiles the module's .groovy sources (joint with its Java), or null.
     */
    public final String groovy;
    /**
     * {@code "scala"}: the Scala version (2.13 or 3) that compiles the module's .scala sources (seeing its Java), or null.
     */
    public final String scala;

    public final Layout layout;
    /**
     * Resources (globs relative to the resource folder) copied with ${NAME} replaced by define values.
     */
    public final List<String> filter;
    /**
     * Source folders relative to the module, replacing the layout's one; empty for the layout's.
     */
    public final List<String> sources;
    /**
     * Resource folders relative to the module, replacing the layout's one; empty for the layout's.
     */
    public final List<String> resources;
    /**
     * Packages moved to new names in flat bundles (Shadow's relocation): package to new package.
     */
    public final Map<String, String> relocate;
    /**
     * Unused dependency classes dropped from flat bundles, or null when the bundle keeps every class.
     */
    public final Minify minify;
    /**
     * What `jpm build` produces: "jar" (default) or "bundle" (jar-in-jar with isolated modules).
     */
    public final String packaging;
    /**
     * The base name of the files in {@code dist/} ({@code "artifactName"}); the module's name unless it is set. Only of
     * those files: the module keeps its name everywhere else, published coordinates included.
     */
    public final String artifactName;

    public final String description;
    public final String license;
    public final String url;
    /**
     * The extensions this project uses, declared in {@code "extensions"} by dependency key; only in a root manifest.
     */
    public final List<ExtensionDecl> declaredExtensions;
    /**
     * True when this manifest is an extension's own ({@code "extension": {...}}), which {@code jpm add} detects.
     */
    public final boolean isExtension;
    /**
     * What an extension's manifest says it adds ({@code "extension"}); null for other manifests.
     */
    public final ExtensionDescriptor extension;

    /**
     * Where an extension can be used ({@code "extension.scope"}, ADR 0030).
     */
    public enum ExtensionScope {
        /**
         * In a project that declares it, and with {@code jpm x}: the default.
         */
        ANY,
        /**
         * Only in a project that declares it: {@code jpm add -g} and {@code jpm x} refuse it.
         */
        PROJECT,
        /**
         * Only with {@code jpm x}: a project cannot declare it.
         */
        GLOBAL
    }

    /**
     * What a {@code "run"} starts with that names a file of the extension's release (ADR 0035).
     */
    public static final String RELEASE_RUN = "release:";

    /**
     * An extension's description of itself ({@code "extension"} in its own manifest): its id, its commands, what it
     * runs after built-in commands, what makes its {@code ext:} dependencies, and the checks it adds to {@code jpm check}.
     *
     * @param id          unique, {@code <owner>/<name>}, such as {@code java-package-manager/maven-publish}
     * @param description what it does, or null
     * @param commands    its commands, in the manifest's order
     * @param after       what it runs after a built-in command, by the command's name as hooks take it ({@code build:release})
     * @param resolve     what makes its {@code ext:} dependencies (jpm appends {@code <name> <version>}), or an empty list
     * @param checks      the checks it adds to {@code jpm check}
     * @param nativeImage whether jpm builds its {@code java:} runs natively when it installs it ({@code "native"}, ADR 0024)
     * @param settings    the settings file it reads and that file's schema ({@code "settings"}, ADR 0026), or null
     * @param lsp         the language server {@code jpm lsp} runs for it ({@code "lsp"}), or null
     * @param scope       where it can be used ({@code "scope"}, ADR 0030)
     * @param file        the manifest it was read from, for messages
     * @param line        the line of {@code "extension"}, for messages
     */
    public record ExtensionDescriptor(
            String id,
            String description,
            List<ExtensionCommand> commands,
            Map<String, List<String>> after,
            List<String> resolve,
            List<ExtensionCheck> checks,
            boolean nativeImage,
            ExtensionSettings settings,
            ExtensionLsp lsp,
            ExtensionScope scope,
            Path file,
            int line
    ) {
        /**
         * The last part of the id, which names the extension in {@code ext:<name>/...} and in check ids.
         */
        public String shortName() {
            return id.substring(id.indexOf('/') + 1);
        }

        /**
         * The command named {@code name}, or null.
         */
        public ExtensionCommand command(String name) {
            for (ExtensionCommand c : commands)
                if (c.name().equals(name)) return c;
            return null;
        }

        /**
         * The distinct classes its {@code java:<class>} runs name, among its commands, checks, {@code "after"},
         * {@code "resolve"} and {@code "lsp"}, in that order: what jpm builds natively when the extension declares
         * {@code "native"}.
         */
        public List<String> javaMains() {
            return named("java:");
        }

        /**
         * The distinct assets its {@code release:<asset>} runs name, in the order of {@link #javaMains}, with
         * {@code {os}} and {@code {arch}} as they are written: programs jpm downloads from the extension's release
         * when it is installed (ADR 0035).
         */
        public List<String> releasePrograms() {
            return named(RELEASE_RUN);
        }

        private List<String> named(String prefix) {
            List<List<String>> runs = new ArrayList<>();
            for (ExtensionCommand c : commands) runs.add(c.run());
            for (ExtensionCheck k : checks) runs.add(k.run());
            runs.addAll(after.values());
            runs.add(resolve);
            if (lsp != null) runs.add(lsp.run());
            Set<String> out = new LinkedHashSet<>();
            for (List<String> r : runs) {
                if (!r.isEmpty() && r.getFirst().startsWith(prefix)) out.add(r.getFirst().substring(prefix.length()));
            }
            return List.copyOf(out);
        }
    }

    /**
     * A command an extension adds: {@code name} is what follows {@code jpm} ({@code maven-publish}, {@code format check}).
     *
     * @param name        the command
     * @param description what it does, or null
     * @param run         what jpm runs: {@code java:<class>}, a file of the extension or a program on PATH, then arguments
     * @param requires    built-in commands that run first, such as {@code build --bundle}
     * @param aliases     other names, which other extensions may share
     * @param parallel    whether it may run at the same time as other actions on an alias
     * @param breaks      ids of extensions it must not share an alias with
     * @param arguments   its arguments without a flag, in order
     * @param options     its options
     * @param line        its line in the manifest
     */
    public record ExtensionCommand(
            String name,
            String description,
            List<String> run,
            List<String> requires,
            List<String> aliases,
            boolean parallel,
            List<String> breaks,
            List<ExtensionArgument> arguments,
            List<ExtensionOption> options,
            int line
    ) {
        /**
         * The option named {@code name}, or null.
         */
        public ExtensionOption option(String name) {
            for (ExtensionOption o : options)
                if (o.name().equals(name)) return o;
            return null;
        }
    }

    /**
     * An argument of an extension's command, without a flag.
     *
     * @param name        what it is called in help
     * @param argument    its kind ({@code module}, {@code file}, {@code dir} or another word), or null
     * @param description what it is, or null
     * @param repeatable  whether it may be given more than once (only the last argument)
     * @param required    whether it must be given
     */
    public record ExtensionArgument(
            String name,
            String argument,
            String description,
            boolean repeatable,
            boolean required
    ) {
    }

    /**
     * An option of an extension's command; {@code argument} names the kind of its value, null for a flag.
     *
     * @param name        such as {@code --module}
     * @param argument    the kind of its value ({@code module}, {@code file}, {@code dir} or another word), or null for a flag
     * @param repeatable  whether it may be given more than once
     * @param description what it does, or null
     * @param breaks      ids of extensions whose actions on an alias this one must not share it with
     * @param shortName   its short form, such as {@code -m}, or null; jpm passes the extension the long form
     */
    public record ExtensionOption(
            String name,
            String argument,
            boolean repeatable,
            String description,
            List<String> breaks,
            String shortName
    ) {
    }

    /**
     * The settings file an extension reads in a project or module folder, and its JSON Schema (ADR 0026), which
     * editors map to the file without a {@code "$schema"} line.
     *
     * @param file         the file's name, such as {@code jpm-format.jsonc}; never a path
     * @param schema       an {@code https://} URL, or a path relative to the extension's own manifest folder that stays
     *                     inside it, normalized and with {@code /} as separator, such as {@code schema/jpm-format.schema.json}
     * @param affectsBuild whether the file changes what a build makes, so that jpm recommends {@code jpm clean} when it
     *                     is not as the last build had it, as it does for {@code project.jsonc}
     */
    public record ExtensionSettings(String file, String schema, boolean affectsBuild) {
        /**
         * True when {@code schema} is a URL rather than a file of the extension.
         */
        public boolean schemaIsUrl() {
            return schema.startsWith("https://");
        }
    }

    /**
     * The language server of an extension, which {@code jpm lsp} starts when a file it is for is opened, and keeps
     * running: a program that speaks LSP on its stdin and stdout.
     *
     * @param run       what starts it, in the form of a command's {@code "run"}
     * @param files     globs of the files it is for: of the file's name, or with a {@code /} of its path in the project
     * @param languages LSP language ids of the files it is for, such as {@code java}, whatever their names
     * @param features  what jpm asks it for, of {@link #FEATURES}
     */
    public record ExtensionLsp(List<String> run, List<String> files, List<String> languages, List<String> features) {
        /**
         * The features an extension can declare.
         */
        public static final List<String> FEATURES =
                List.of("diagnostics", "formatting", "rangeFormatting", "codeActions");

        /**
         * Whether a file is one it is for.
         *
         * @param path     the file, relative to the project's folder
         * @param language the language id the editor gave it, or null
         */
        public boolean handles(Path path, String language) {
            if (language != null && languages.contains(language)) return true;
            for (String glob : files) {
                Path tested = glob.contains("/") ? path : path.getFileName();
                if (tested != null && FileSystems.getDefault().getPathMatcher("glob:" + glob).matches(tested))
                    return true;
            }
            return false;
        }
    }

    /**
     * A check an extension adds to {@code jpm check}, by id; {@code jpm check} runs {@code run} (in the form of a
     * command's {@code "run"}).
     */
    public record ExtensionCheck(String id, String description, List<String> run) {
    }

    /**
     * An extension declared in {@code "extensions"}: {@code "github:me/jpm-foo": "^1.0"}.
     */
    public record ExtensionDecl(DepKey key, String spec, int line) {
        /**
         * The name of its section in {@code project.lock} and of its folder in {@code .cache/extensions}: its artifact
         * without a {@code jpm-} prefix. Not a command: an extension's commands come from its manifest.
         */
        public String name() {
            return key.mavenArtifact().replaceFirst("^jpm-", "");
        }
    }

    /**
     * Fields a workspace module takes from the workspace root when it does not set them itself.
     * {@code javacArgs}, {@code nativeArgs} and {@code testJvmArgs} are the root's followed by the module's own;
     * {@code exclude} and {@code relocate} add to the module's own, a module's relocation of a package winning.
     */
    public static final List<String> INHERITED = List.of(
            "java",
            "target",
            "group",
            "license",
            "url",
            "layout",
            "javacArgs",
            "nativeArgs",
            "testJvmArgs",
            "splitTests",
            "kotlin",
            "groovy",
            "scala",
            "exclude",
            "relocate"
    );

    private Manifest(Path file, String source) {
        this(file, source, null);
    }

    /**
     * {@code parent}: the workspace root this module belongs to, whose settings it inherits; or null.
     */
    private Manifest(Path file, String source, Manifest parent) {
        this.file = file;
        this.source = source;
        try {
            this.root = Jsonc.parseNode(source);
            this.reader = new ManifestReader(file, source, root);
        } catch (Jsonc.ParseException e) {
            throw JpmException.at(
                    file,
                    e.line,
                    e.getMessage().replaceFirst(" at line \\d+, column \\d+$", "") + " (column " + e.column + ")"
            );
        }
        if (!root.isObject()) throw err(root, "the manifest must be a JSON object");

        Set<String> known = FIELDS;
        for (Jsonc.Member m : root.members.values()) {
            if (!known.contains(m.key)) {
                JpmException e = JpmException.at(file, line(m.keyStart), "unknown field \"" + m.key + "\"");
                String near = Strings.closest(m.key, known);
                throw near == null ? e : e.withHint("did you mean \"" + near + "\"?");
            }
        }

        this.name = reader.str("name", true);
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) throw err(root.get("name"), "invalid name \"" + name + "\"");
        this.version = reader.str("version", false);
        this.group = inherit(reader.str("group", false), parent == null ? null : parent.group);
        this.java = inherit(reader.str("java", false), parent == null ? null : parent.java);
        this.target = inherit(reader.str("target", false), parent == null ? null : parent.target);
        this.visibility = reader.str("visibility", false) == null ? "public" : reader.str("visibility", false);
        if (!visibility.equals("public") && !visibility.equals("internal")) {
            throw err(root.get("visibility"), "visibility must be \"public\" or \"internal\"");
        }
        Jsonc.Node iso = root.get("isolated");
        if (iso != null && !(iso.value instanceof Boolean)) throw err(iso, "isolated must be true or false");
        this.isolated = iso != null && Boolean.TRUE.equals(iso.value);
        this.defineClass = reader.str("defineClass", false);

        Map<String, String> m = new LinkedHashMap<>();
        Jsonc.Node mainNode = root.get("main");
        if (mainNode != null) {
            if (mainNode.isString()) m.put("main", (String) mainNode.value);
            else if (mainNode.isObject()) {
                for (Jsonc.Member e : mainNode.members.values()) {
                    if (!e.value.isString()) throw err(e.value, "main." + e.key + " must be a class name");
                    m.put(e.key, (String) e.value.value);
                }
            } else throw err(mainNode, "main must be a class name or an object of names to classes");
        }
        this.mains = m;

        Set<String> moduleExcludes = new TreeSet<>();
        Jsonc.Node exNode = root.get("exclude");
        if (exNode != null) moduleExcludes.addAll(reader.exclusions(exNode));
        if (parent != null) moduleExcludes.addAll(parent.exclude);
        this.exclude = Collections.unmodifiableSet(moduleExcludes);

        List<Dependency> deps = new ArrayList<>();
        for (Scope s : Scope.values()) {
            Jsonc.Node n = root.get(s.key);
            if (n == null) continue;
            if (!n.isObject()) throw err(n, s.key + " must be an object of dependency to version");
            for (Jsonc.Member e : n.members.values()) {
                DepKey key;
                try {
                    key = DepKey.declared(e.key);
                } catch (JpmException ex) {
                    throw ex.in(file, line(e.keyStart));
                }
                deps.add(reader.dependency(key, e, s, exclude));
            }
        }
        this.targets = TargetReader.read(reader, root, exclude, parent != null);
        if (targets.containsKey(KotlinTarget.JVM)) deps.addAll(targets.get(KotlinTarget.JVM).dependencies());
        this.dependencies = ScopeChecks.dedupe(file, deps);

        Map<String, Define> defs = new LinkedHashMap<>();
        Map<String, Map<String, Object>> libDefs = new LinkedHashMap<>();
        Jsonc.Node dn = root.get("define");
        if (dn != null) {
            if (!dn.isObject()) throw err(dn, "define must be an object");
            for (Jsonc.Member e : dn.members.values()) {
                if (e.key.contains(":")) {
                    if (!e.value.isObject())
                        throw err(e.value, "define values for " + e.key + " must be an object of name to value");
                    Map<String, Object> vals = new LinkedHashMap<>();
                    for (Jsonc.Member v : e.value.members.values()) vals.put(v.key, v.value.value);
                    libDefs.put(DepKey.declared(e.key).toString(), vals);
                    continue;
                }
                if (!e.key.matches("[A-Za-z_][A-Za-z0-9_]*"))
                    throw err(e.value, "define name \"" + e.key + "\" is not a valid Java identifier");
                defs.put(e.key, reader.parseDefine(e));
            }
        }
        this.defines = defs;
        this.libraryDefines = libDefs;

        ManifestReader.Scripts sc = reader.scripts();
        this.scripts = sc.commands();
        this.scriptDependencies = sc.dependencies();
        this.generators = sc.generators();
        this.hooks = reader.stringMap("hooks");
        Map<String, String> pf = new LinkedHashMap<>();
        Map<String, PatchOptions> po = new LinkedHashMap<>();
        Jsonc.Node pn = root.get("patches");
        if (pn != null) {
            if (!pn.isObject()) throw err(pn, "patches must be an object of dependency to patch file");
            for (Jsonc.Member e : pn.members.values()) {
                if (e.value.isString()) {
                    pf.put(e.key, (String) e.value.value);
                    continue;
                }
                if (!e.value.isObject()) {
                    throw err(
                            e.value,
                            "patches." + e.key
                                    + " must be a patch file or {\"file\": ..., \"dependencies\": {...}, \"release\": "
                                    + "N}"
                    );
                }
                for (String k : e.value.members.keySet()) {
                    if (!Set.of("file", "dependencies", "release").contains(k))
                        throw err(e.value.get(k), "unknown patch option \"" + k + "\"");
                }
                Jsonc.Node f = e.value.get("file");
                if (f == null || !f.isString()) throw err(e.value, "patches." + e.key + " needs a \"file\"");
                pf.put(e.key, (String) f.value);
                List<Dependency> pd = new ArrayList<>();
                Jsonc.Node dn2 = e.value.get("dependencies");
                if (dn2 != null) {
                    if (!dn2.isObject())
                        throw err(dn2, "patches." + e.key + ".dependencies must be an object of dependency to version");
                    for (Jsonc.Member d : dn2.members.values()) {
                        DepKey key;
                        try {
                            key = DepKey.declared(d.key);
                        } catch (JpmException ex) {
                            throw ex.in(file, line(d.keyStart));
                        }
                        if (key.isWorkspace()) throw err(d.value, "patch dependencies cannot be workspace modules");
                        pd.add(reader.dependency(key, d, Scope.DEV, exclude));
                    }
                }
                Integer release = null;
                Jsonc.Node rn = e.value.get("release");
                if (rn != null) {
                    if (!(rn.value instanceof BigDecimal bd) || bd.scale() > 0 || bd.intValue() < 8) {
                        throw err(rn, "patches." + e.key + ".release must be a Java version (8 or later)");
                    }
                    release = bd.intValue();
                }
                po.put(e.key, new PatchOptions(List.copyOf(pd), release));
            }
        }
        this.patches = pf;
        this.patchOptions = po;
        for (String h : hooks.keySet()) {
            if (!h.matches("(pre|post)(build|test|install|start)(:[A-Za-z0-9_-]+)?")) {
                throw err(
                        root.get("hooks").get(h),
                        "unknown hook \"" + h + "\" (expected e.g. prebuild, postbuild:release, pretest)"
                );
            }
        }
        this.workspace = reader.stringList("workspace");
        this.repositories = reader.stringList("repositories");
        for (String r : repositories) {
            String wrong = Http.invalid(r);
            if (wrong != null) throw error("repositories", r, "the repository \"" + r + "\" is not a URL: " + wrong);
        }
        this.minimumReleaseAge = releaseAge(parent);
        this.jpmVersion = jpmVersion(parent);
        this.releaseAgeExceptions = releaseAgeExceptions(parent);
        this.trustedKeys = trustedKeys(parent);
        this.javacArgs = parent == null
                ? reader.stringList("javacArgs")
                : concat(parent.javacArgs, reader.stringList("javacArgs"));
        this.nativeArgs = parent == null
                ? reader.stringList("nativeArgs")
                : concat(parent.nativeArgs, reader.stringList("nativeArgs"));
        this.testJvmArgs = parent == null
                ? reader.stringList("testJvmArgs")
                : concat(parent.testJvmArgs, reader.stringList("testJvmArgs"));
        this.testJobs = testJobs(parent);
        Jsonc.Node split = root.get("splitTests");
        if (split != null && !(split.value instanceof Boolean)) throw err(split, "splitTests must be true or false");
        this.splitTests = split == null ? parent == null || parent.splitTests : Boolean.TRUE.equals(split.value);
        Kotlin ownKotlin = reader.parseKotlin(parent == null ? null : parent.kotlin);
        this.kotlin = ownKotlin != null || parent == null ? ownKotlin : parent.kotlin;
        String ownGroovy = reader.languageVersion("groovy"), ownScala = reader.languageVersion("scala");
        this.groovy = ownGroovy != null || parent == null ? ownGroovy : parent.groovy;
        this.scala = ownScala != null || parent == null ? ownScala : parent.scala;
        this.packaging = reader.str("package", false) == null ? "jar" : reader.str("package", false);
        this.description = reader.str("description", false);
        this.license = inherit(reader.str("license", false), parent == null ? null : parent.license);
        this.url = inherit(reader.str("url", false), parent == null ? null : parent.url);
        Jsonc.Node ext = root.get("extensions");
        if (ext != null && !ext.isObject())
            throw err(ext, "extensions must be an object of extension dependency keys to their versions");
        List<ExtensionDecl> decls = new ArrayList<>();
        if (ext != null) {
            for (Jsonc.Member e : ext.members.values()) {
                if (!e.key.contains(":")) {
                    throw JpmException.at(
                            file,
                            line(e.keyStart),
                            "\"" + e.key + "\" in extensions is not an extension:"
                                    + " \"extensions\" holds only extension dependency keys and their versions, such as"
                                    + " \"github:me/jpm-foo\": \"^1.0\"; an extension reads its settings from its own "
                                    + "files"
                    );
                }
                if (parent != null)
                    throw JpmException.at(
                            file,
                            line(e.keyStart),
                            "declare extensions in the workspace root's " + FILE + ", not in a module's"
                    );
                DepKey key;
                try {
                    key = DepKey.declared(e.key);
                } catch (JpmException ex) {
                    throw ex.in(file, line(e.keyStart));
                }
                if (key.isWorkspace() || key.isExtension() || key.isGradle()) {
                    throw JpmException.at(
                            file,
                            line(e.keyStart),
                            e.key + " cannot be an extension: use a Maven or Git dependency key"
                    );
                }
                if (!(e.value.value instanceof String spec))
                    throw err(e.value, "the extension " + e.key + " needs a version, such as \"^1.0\"");
                ExtensionDecl d = new ExtensionDecl(key, spec, line(e.keyStart));
                for (ExtensionDecl o : decls) {
                    if (o.name().equals(d.name()))
                        throw JpmException.at(
                                file,
                                d.line(),
                                o.key() + " and " + key + " would both be locked as " + d.name()
                                        + "; declare only one of them"
                        );
                }
                decls.add(d);
            }
        }
        this.declaredExtensions = List.copyOf(decls);
        Jsonc.Node marker = root.get("extension");
        if (marker != null && !marker.isObject())
            throw err(
                    marker,
                    "extension must be an object describing the extension, such as {\"id\": \"me/lint\", \"commands\": "
                            + "{...}}"
            );
        this.isExtension = marker != null;
        this.extension = marker == null ? null : descriptor(marker);
        if (!packaging.equals("jar") && !packaging.equals("bundle"))
            throw err(root.get("package"), "package must be \"jar\" or \"bundle\"");
        String ownArtifactName = reader.str("artifactName", false);
        if (ownArtifactName != null && !ownArtifactName.matches("[A-Za-z0-9][A-Za-z0-9._+-]*")) {
            throw err(
                    root.get("artifactName"),
                    "invalid artifactName \"" + ownArtifactName + "\": it is the start of a file name in dist/,"
                            + " such as \"my-app\" (letters, digits, '.', '_', '+' and '-', starting with a letter or "
                            + "digit)"
            );
        }
        this.artifactName = inherit(ownArtifactName, name);
        String layoutName = reader.str("layout", false);
        this.layout = layoutName == null && parent != null ? parent.layout : Layout.named(layoutName);
        if (layout == null) throw err(root.get("layout"), "layout must be \"jpm\" or \"maven\"");
        this.filter = reader.stringList("filter");
        this.sources = reader.folders("sources");
        this.resources = reader.folders("resources");
        Map<String, String> ownRelocate = reader.stringMap("relocate");
        for (Map.Entry<String, String> e : ownRelocate.entrySet()) {
            if (!e.getKey().matches("[\\w$]+(\\.[\\w$]+)*") || !e.getValue().matches("[\\w$]+(\\.[\\w$]+)*")) {
                throw err(
                        root.get("relocate"),
                        "relocate maps a package to a package, e.g. \"org.yaml.snakeyaml\": \"my.shaded.snakeyaml\""
                );
            }
        }
        Map<String, String> relocations = new LinkedHashMap<>();
        if (parent != null) relocations.putAll(parent.relocate);
        relocations.putAll(ownRelocate);
        this.relocate = Collections.unmodifiableMap(relocations);
        this.minify = minify(root.get("minify"));
        TargetReader.check(reader, this);
    }

    /**
     * Whether the module is built for the JVM: it lists no targets, or {@code jvm} is one of them.
     */
    public boolean jvm() {
        return targets.isEmpty() || targets.containsKey(KotlinTarget.JVM);
    }

    /**
     * Whether the module is built for a target.
     */
    public boolean builds(String target) {
        return target.equals(KotlinTarget.JVM) ? jvm() : targets.containsKey(target);
    }

    /**
     * The targets the module is built for other than the JVM.
     */
    public List<KotlinTarget> otherTargets() {
        return targets.values().stream()
                .filter(t -> !t.name().equals(KotlinTarget.JVM))
                .toList();
    }

    /**
     * What a target depends on: the dependencies every target has, and its own.
     */
    public List<Dependency> dependencies(String target) {
        if (target.equals(KotlinTarget.JVM)) return dependencies;
        List<Dependency> out = new ArrayList<>(dependencies.stream().filter(d -> d.target() == null).toList());
        KotlinTarget t = targets.get(target);
        if (t != null) out.addAll(t.dependencies());
        return out;
    }

    /**
     * Every dependency the manifest declares: {@link #dependencies}, and those of the other targets.
     */
    public List<Dependency> declaredDependencies() {
        if (otherTargets().isEmpty()) return dependencies;
        List<Dependency> out = new ArrayList<>(dependencies);
        for (KotlinTarget t : otherTargets()) out.addAll(t.dependencies());
        return out;
    }

    /**
     * The sections dependencies can be declared in, each as the names of the objects down to it.
     */
    public List<List<String>> dependencySections() {
        List<List<String>> out = new ArrayList<>();
        for (Scope s : Scope.values()) out.add(List.of(s.key));
        for (String t : targets.keySet())
            for (Scope s : Scope.values()) out.add(List.of("kotlin", "targets", t, s.key));
        return out;
    }

    /**
     * The targets a declared dependency is for: its own, or every target of the module (only the JVM for one of
     * {@code dev} or {@code test}: the others name theirs in their own settings).
     */
    public List<String> targetsOf(Dependency d) {
        if (d.target() != null) return List.of(d.target());
        List<String> out = new ArrayList<>();
        if (jvm()) out.add(KotlinTarget.JVM);
        if (d.scope() == Scope.RUNTIME)
            for (KotlinTarget t : otherTargets()) out.add(t.name());
        return out;
    }

    /**
     * Which dependency classes a flat bundle may drop when nothing reaches them: those that {@code include}
     * names, or all but those that {@code exclude} names, or all when neither is set. An entry with a colon
     * names a dependency ({@code group:artifact}, {@code group:*}), one without a Java package and its
     * subpackages.
     *
     * @param include what may be dropped; ignored when {@code exclude} is set
     * @param exclude what is always kept
     */
    public record Minify(List<String> include, List<String> exclude) {
        /**
         * Whether both lists are set, so {@code include} is ignored.
         */
        public boolean includeIgnored() {
            return !include.isEmpty() && !exclude.isEmpty();
        }
    }

    private Minify minify(Jsonc.Node n) {
        if (n == null || Boolean.FALSE.equals(n.value)) return null;
        if (Boolean.TRUE.equals(n.value)) return new Minify(List.of(), List.of());
        if (!n.isObject()) throw err(n, "minify must be true, false, or an object with \"include\" or \"exclude\"");
        for (Jsonc.Member m : n.members.values()) {
            if (!m.key.equals("include") && !m.key.equals("exclude"))
                throw JpmException.at(
                        file,
                        line(m.keyStart),
                        "unknown field \"" + m.key + "\" in minify; it has include, exclude"
                );
        }
        String message = " must be a list of dependencies (group:artifact, group:*) or packages (com.example.lib)";
        List<String> include = strings(n, "include", "minify.include" + message);
        List<String> exclude = strings(n, "exclude", "minify.exclude" + message);
        for (String e : concat(include, exclude)) {
            if (!e.matches("[^:\\s]+:[^:\\s]+") && !e.matches("[\\w$]+(\\.[\\w$]+)*"))
                throw err(
                        n,
                        "minify takes dependencies (group:artifact, group:*) or packages (com.example.lib), not \"" + e
                                + "\""
                );
        }
        return new Minify(include, exclude);
    }

    private static String inherit(String own, String fromRoot) {
        return own != null ? own : fromRoot;
    }

    private static List<String> concat(List<String> a, List<String> b) {
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return List.copyOf(out);
    }

    /**
     * Loads {@code project.jsonc} from a folder; fails when there is none.
     */
    public static Manifest load(Path dir) {
        return load(dir, null, Map.of());
    }

    /**
     * Loads a manifest as {@link #load(Path, Manifest)} does ({@code root} may be null), taking the text of a file in
     * {@code unsaved} from there instead of from disk: what an editor has not saved yet.
     */
    static Manifest load(Path dir, Manifest root, Map<Path, String> unsaved) {
        Path f = dir.resolve(FILE);
        String text = unsaved.get(f);
        if (text != null) return new Manifest(f, text, root);
        if (!Files.exists(f)) {
            throw notFound("No " + FILE + " found in " + dir.toAbsolutePath(), dir);
        }
        return new Manifest(f, Fs.read(f), root);
    }

    /**
     * The failure of a command that needs a manifest and has none: names the Maven or Gradle build that is there instead.
     */
    static JpmException notFound(String message, Path dir) {
        for (String build : List.of(
                "pom.xml",
                "build.gradle.kts",
                "build.gradle",
                "settings.gradle.kts",
                "settings.gradle"
        )) {
            if (Files.exists(dir.resolve(build)))
                return new JpmException(message)
                        .withHint("there is a " + build + ": `jpm import` makes a " + FILE + " from it");
        }
        return new JpmException(message).withHint("`jpm init` creates a project here");
    }

    /**
     * Parses manifest text; {@code file} is only used in messages.
     */
    public static Manifest parse(Path file, String source) {
        return new Manifest(file, source);
    }

    /**
     * A workspace module's manifest, with the settings it inherits from {@code root} (see {@link #INHERITED}).
     */
    public static Manifest parse(Path file, String source, Manifest root) {
        return new Manifest(file, source, root);
    }

    /**
     * Loads a workspace module's manifest, with the settings it inherits from {@code root}.
     */
    public static Manifest load(Path dir, Manifest root) {
        return load(dir, root, Map.of());
    }

    /**
     * The folder the manifest is in.
     */
    public Path dir() {
        return file.getParent();
    }

    /**
     * True when the manifest lists {@code "workspace"} modules.
     */
    public boolean isWorkspaceRoot() {
        return !workspace.isEmpty();
    }

    static final String EXTENSION_ID = "[a-z0-9][a-z0-9._-]*/[a-z0-9][a-z0-9._-]*";
    static final String COMMAND_NAME = "[a-z0-9][a-z0-9-]*( [a-z0-9][a-z0-9-]*)*";
    /**
     * Options jpm itself takes on every extension command and alias, which an extension may not declare.
     */
    public static final List<String> RESERVED_OPTIONS = List.of("--fail-fast", "--parallel", "--help");

    private ExtensionDescriptor descriptor(Jsonc.Node n) {
        fields(
                n,
                "extension",
                "id",
                "description",
                "commands",
                "after",
                "resolve",
                "checks",
                "native",
                "settings",
                "lsp",
                "scope"
        );
        Jsonc.Node idNode = n.get("id");
        if (idNode == null)
            throw err(
                    n,
                    "extension needs an \"id\", unique among extensions, such as "
                            + "\"java-package-manager/maven-publish\""
            );
        String id = idNode.value instanceof String text ? text : "";
        if (!id.matches(EXTENSION_ID))
            throw err(
                    idNode,
                    "extension.id must be \"<owner>/<name>\" in lowercase letters, digits, '.', '_' and '-', such as "
                            + "\"me/lint\""
            );
        List<ExtensionCommand> commands = new ArrayList<>();
        Set<String> aliases = new TreeSet<>();
        Jsonc.Node cs = n.get("commands");
        if (cs != null) {
            if (!cs.isObject()) throw err(cs, "extension.commands must be an object of command to its description");
            for (Jsonc.Member c : cs.members.values()) {
                if (!c.key.matches(COMMAND_NAME)) {
                    throw JpmException.at(
                            file,
                            line(c.keyStart),
                            "the command \"" + c.key + "\" must be lowercase letters, digits and -,"
                                    + " with one space before a subcommand (\"format check\")"
                    );
                }
                if (!c.value.isObject()) throw err(c.value, "extension.commands." + c.key + " must be an object");
                commands.add(command(c));
                aliases.addAll(commands.getLast().aliases());
            }
            for (ExtensionCommand c : commands) {
                if (aliases.contains(c.name()))
                    throw JpmException.at(
                            file,
                            c.line(),
                            "the command \"" + c.name() + "\" is also an alias; a command is never an alias"
                    );
            }
        }
        Map<String, List<String>> after = new LinkedHashMap<>();
        Jsonc.Node an = n.get("after");
        if (an != null) {
            if (!an.isObject())
                throw err(an, "extension.after must be an object of built-in command to what runs after it");
            for (Jsonc.Member a : an.members.values()) {
                if (!a.key.matches("(build|test|install|start)(:[A-Za-z0-9_-]+)?")) {
                    throw JpmException.at(
                            file,
                            line(a.keyStart),
                            "extension.after takes a built-in command as hooks name it"
                                    + " (build, test, install, start, or with a profile: build:release), not \"" + a.key
                                    + "\""
                    );
                }
                after.put(a.key, run(a.value, "extension.after." + a.key));
            }
        }
        Jsonc.Node rn = n.get("resolve");
        List<String> resolve = rn == null ? List.of() : run(rn, "extension.resolve");
        List<ExtensionCheck> checks = new ArrayList<>();
        Jsonc.Node ks = n.get("checks");
        if (ks != null) {
            if (!ks.isObject()) throw err(ks, "extension.checks must be an object of check id to its description");
            for (Jsonc.Member k : ks.members.values()) {
                if (!k.key.matches("[a-z][a-z0-9-]*"))
                    throw JpmException.at(
                            file,
                            line(k.keyStart),
                            "a check id is lowercase letters, digits and -, not \"" + k.key + "\""
                    );
                if (!k.value.isObject()) throw err(k.value, "the check " + k.key + " must be an object");
                fields(k.value, "the check " + k.key, "description", "run");
                Jsonc.Node r = k.value.get("run");
                List<String> run;
                if (r != null) {
                    run = run(r, "extension.checks." + k.key + ".run");
                } else if (!commands.isEmpty()) {
                    List<String> all = new ArrayList<>(commands.getFirst().run());
                    all.add("check");
                    all.add(k.key);
                    run = List.copyOf(all);
                } else {
                    throw err(
                            k.value,
                            "the check " + k.key + " needs a \"run\", since the extension has no command to run it with"
                    );
                }
                checks.add(new ExtensionCheck(k.key, text(k.value, "description"), run));
            }
        }
        return new ExtensionDescriptor(
                id,
                text(n, "description"),
                List.copyOf(commands),
                Collections.unmodifiableMap(after),
                resolve,
                List.copyOf(checks),
                bool(n, "native"),
                settings(n.get("settings")),
                lsp(n.get("lsp")),
                extensionScope(n),
                file,
                line(n.start)
        );
    }

    private ExtensionScope extensionScope(Jsonc.Node n) {
        String s = text(n, "scope");
        if (s == null) return ExtensionScope.ANY;
        for (ExtensionScope scope : ExtensionScope.values())
            if (scope.name().toLowerCase(Locale.ROOT).equals(s)) return scope;
        throw err(
                n.get("scope"),
                "extension.scope must be \"project\" (only in a project that declares it), \"global\" (only with `jpm "
                        + "add -g`"
                        + " and `jpm x`) or \"any\", not \"" + s + "\""
        );
    }

    private ExtensionLsp lsp(Jsonc.Node n) {
        if (n == null) return null;
        String what = "extension.lsp";
        if (!n.isObject())
            throw err(
                    n,
                    what + " must be an object such as { \"run\": [\"java:me.lint.Lsp\"], \"files\": [\"*.java\"], "
                            + "\"features\": [\"diagnostics\"] }"
            );
        fields(n, what, "run", "files", "languages", "features");
        Jsonc.Node r = n.get("run");
        if (r == null)
            throw err(n, what + " needs a \"run\": what starts the language server, in the form of a command's");
        List<String> files =
                strings(n, "files", what + ".files must be a list of globs, such as \"*.java\" or \"config/**.yml\"");
        for (String glob : files) {
            try {
                if (glob.isBlank() || glob.startsWith("/") || glob.contains("\\"))
                    throw new PatternSyntaxException("not relative", glob, -1);
                FileSystems.getDefault().getPathMatcher("glob:" + glob);
            } catch (PatternSyntaxException e) {
                throw err(
                        n.get("files"),
                        what + ".files takes globs of file names (\"*.java\") or of paths in the project"
                                + " (\"config/**.yml\"), not \"" + glob + "\""
                );
            }
        }
        List<String> languages =
                strings(n, "languages", what + ".languages must be a list of LSP language ids, such as \"java\"");
        if (files.isEmpty() && languages.isEmpty())
            throw err(n, what + " needs \"files\" or \"languages\": the files the language server is for");
        List<String> features = strings(
                n,
                "features",
                what + ".features must be a list of " + String.join(", ", ExtensionLsp.FEATURES)
        );
        for (String f : features) {
            if (!ExtensionLsp.FEATURES.contains(f))
                throw err(
                        n.get("features"),
                        what + ".features takes " + String.join(", ", ExtensionLsp.FEATURES) + ", not \"" + f + "\""
                );
        }
        if (features.isEmpty())
            throw err(
                    n,
                    what + " needs \"features\": what the language server does, of "
                            + String.join(", ", ExtensionLsp.FEATURES)
            );
        return new ExtensionLsp(run(r, what + ".run"), files, languages, features);
    }

    private static final String SETTINGS_EXAMPLE = "{ \"file\": \"lint.jsonc\", \"schema\": \"lint.schema.json\" }";

    private ExtensionSettings settings(Jsonc.Node n) {
        if (n == null) return null;
        if (!n.isObject()) throw err(n, "extension.settings must be an object such as " + SETTINGS_EXAMPLE);
        fields(n, "extension.settings", "file", "schema", "affectsBuild");
        Jsonc.Node f = n.get("file");
        if (f == null)
            throw err(
                    n,
                    "extension.settings needs a \"file\", the name of the file the extension reads, such as "
                            + "\"lint.jsonc\""
            );
        String name = f.value instanceof String text ? text : "";
        if (!name.matches("[A-Za-z0-9._-]+") || name.equals(".") || name.equals("..")) {
            throw err(
                    f,
                    "extension.settings.file must be a file name (letters, digits, '.', '_' and '-'), such as "
                            + "\"lint.jsonc\";"
                            + " it is read in a project or module folder, so it is not a path"
            );
        }
        if (name.equals(FILE) || name.equals(LOCK))
            throw err(f, "extension.settings.file cannot be " + name + ", which is jpm's own");
        Jsonc.Node s = n.get("schema");
        if (s == null) {
            throw err(
                    n,
                    "extension.settings needs a \"schema\": the file's JSON Schema, as a path in the extension"
                            + " (\"lint.schema.json\") or an https:// URL"
            );
        }
        return new ExtensionSettings(name, schemaRef(s), bool(n, "affectsBuild"));
    }

    private String schemaRef(Jsonc.Node s) {
        String what = "extension.settings.schema";
        String ref = s.value instanceof String text ? text : "";
        if (ref.startsWith("https://")) {
            String host;
            try {
                host = new URI(ref).getHost();
            } catch (URISyntaxException e) {
                host = null;
            }
            if (host == null || host.isEmpty()) throw err(s, what + " is not a valid URL: " + ref);
            return ref;
        }
        if (ref.contains("://")) throw err(s, what + " must be a path in the extension or an https:// URL, not " + ref);
        if (ref.isBlank() || ref.contains("\\") || ref.startsWith("/") || ref.matches("[A-Za-z]:.*")) {
            throw err(
                    s,
                    what + " must be a path relative to the extension's project.jsonc, with / between folders"
                            + " (\"lint.schema.json\", \"schema/lint.json\"), or an https:// URL"
            );
        }
        List<String> parts = new ArrayList<>();
        for (String part : ref.split("/", -1)) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) throw err(s, what + " must stay inside the extension, without \"..\": " + ref);
            parts.add(part);
        }
        if (parts.isEmpty()) throw err(s, what + " must name a file of the extension, not " + ref);
        return String.join("/", parts);
    }

    private ExtensionCommand command(Jsonc.Member c) {
        Jsonc.Node v = c.value;
        String what = "the command \"" + c.key + "\"";
        fields(v, what, "description", "run", "requires", "aliases", "parallel", "breaks", "arguments", "options");
        Jsonc.Node rn = v.get("run");
        if (rn == null) throw err(v, what + " needs a \"run\", such as [\"java:com.example.Main\"]");
        List<String> run = run(rn, "extension.commands." + c.key + ".run");
        List<String> requires = strings(
                v,
                "requires",
                what + ".requires must be a list of built-in commands, such as [\"build --bundle\"]"
        );
        for (String r : requires) {
            if (r.isBlank()) throw err(v.get("requires"), what + ".requires has an empty command");
        }
        List<String> aliases = strings(v, "aliases", what + ".aliases must be a list of names");
        for (String a : aliases) {
            if (!a.matches(COMMAND_NAME))
                throw err(v.get("aliases"), "the alias \"" + a + "\" must be lowercase letters, digits and -");
            if (a.equals(c.key)) throw err(v.get("aliases"), what + " cannot be its own alias");
        }
        Jsonc.Node pn = v.get("parallel");
        if (pn != null && !(pn.value instanceof Boolean)) throw err(pn, what + ".parallel must be true or false");
        List<String> breaks = breaks(v, what);
        List<ExtensionArgument> arguments = new ArrayList<>();
        Jsonc.Node as = v.get("arguments");
        if (as != null) {
            if (as.items == null) throw err(as, what + ".arguments must be a list of {\"name\": ...}");
            for (Jsonc.Node a : as.items) {
                if (!a.isObject()) throw err(a, "an argument of " + what + " must be an object with a \"name\"");
                fields(a, "an argument of " + what, "name", "argument", "description", "repeatable", "required");
                String name = text(a, "name");
                if (name == null || name.isBlank()) throw err(a, "an argument of " + what + " needs a \"name\"");
                if (!arguments.isEmpty() && arguments.getLast().repeatable())
                    throw err(
                            a,
                            "the argument " + name + " follows a repeatable one; only the last argument can repeat"
                    );
                boolean required = bool(a, "required");
                if (required && !arguments.isEmpty() && !arguments.getLast().required())
                    throw err(a, "the argument " + name + " is required but follows an optional one");
                arguments.add(new ExtensionArgument(
                        name,
                        text(a, "argument"),
                        text(a, "description"),
                        bool(a, "repeatable"),
                        required
                ));
            }
        }
        List<ExtensionOption> options = new ArrayList<>();
        Jsonc.Node os = v.get("options");
        if (os != null) {
            if (!os.isObject()) throw err(os, "options must be an object of option to its description");
            for (Jsonc.Member o : os.members.values()) {
                if (!o.key.matches("--?[A-Za-z0-9][A-Za-z0-9-]*"))
                    throw JpmException.at(
                            file,
                            line(o.keyStart),
                            "the option \"" + o.key + "\" must start with -, such as --dry-run"
                    );
                if (RESERVED_OPTIONS.contains(o.key)) {
                    throw JpmException.at(
                            file,
                            line(o.keyStart),
                            "the option " + o.key + " is jpm's own; an extension cannot declare it"
                    );
                }
                if (!o.value.isObject()) throw err(o.value, "the option " + o.key + " must be an object");
                fields(o.value, "the option " + o.key, "argument", "repeatable", "description", "breaks", "short");
                options.add(new ExtensionOption(
                        o.key,
                        text(o.value, "argument"),
                        bool(o.value, "repeatable"),
                        text(o.value, "description"),
                        breaks(o.value, "the option " + o.key),
                        shortForm(o, options)
                ));
            }
        }
        return new ExtensionCommand(
                c.key,
                text(v, "description"),
                run,
                requires,
                aliases,
                pn != null && (Boolean) pn.value,
                breaks,
                List.copyOf(arguments),
                List.copyOf(options),
                line(c.keyStart)
        );
    }

    private String shortForm(Jsonc.Member o, List<ExtensionOption> before) {
        String what = "the option " + o.key;
        for (ExtensionOption b : before) {
            if (o.key.equals(b.shortName()))
                throw JpmException.at(file, line(o.keyStart), what + " is the short form of " + b.name() + " already");
        }
        Jsonc.Node n = o.value.get("short");
        if (n == null) return null;
        if (!(n.value instanceof String s) || !s.matches("-[A-Za-z0-9]"))
            throw err(n, what + ".short must be - and one letter or digit, such as \"-m\"");
        if (!o.key.startsWith("--")) throw err(n, what + " is short already; only a --long option has a \"short\"");
        if (s.equals("-h")) throw err(n, what + " cannot have the short form -h, which is jpm's help");
        for (ExtensionOption b : before) {
            if (s.equals(b.shortName()) || s.equals(b.name()))
                throw err(n, what + " has the short form " + s + ", which " + b.name() + " has already");
        }
        return s;
    }

    private void fields(Jsonc.Node n, String what, String... known) {
        List<String> all = List.of(known);
        for (Jsonc.Member m : n.members.values()) {
            if (!all.contains(m.key)) {
                throw JpmException.at(
                        file,
                        line(m.keyStart),
                        "unknown field \"" + m.key + "\" in " + what + "; it has " + String.join(", ", all)
                );
            }
        }
    }

    private List<String> run(Jsonc.Node r, String what) {
        if (!(r.value instanceof List<?> l) || l.isEmpty() || l.stream().anyMatch(x -> !(x instanceof String))) {
            throw err(
                    r,
                    what + " must be a list of strings: what jpm runs, such as [\"java:com.example.Main\"] or "
                            + "[\"release:tool-{os}-{arch}\"]"
            );
        }
        String first = (String) l.getFirst();
        if (first.isBlank() || first.startsWith("java:") && !first.substring(5).matches("[\\w$]+(\\.[\\w$]+)*"))
            throw err(
                    r,
                    what + " starts with \"" + first
                            + "\"; java: takes a fully qualified class name, such as java:com.example.Main"
            );
        if (first.startsWith(RELEASE_RUN)
                && !first.substring(RELEASE_RUN.length())
                        .matches("([A-Za-z0-9_-]|\\{os}|\\{arch})([A-Za-z0-9._+-]|\\{os}|\\{arch})*"))
            throw err(
                    r,
                    what + " starts with \"" + first + "\"; release: takes the name of a file in the extension's "
                            + "release, such as release:tool-{os}-{arch}"
            );
        return l.stream().map(String::valueOf).toList();
    }

    private List<String> strings(Jsonc.Node obj, String key, String message) {
        Jsonc.Node v = obj.get(key);
        if (v == null) return List.of();
        if (!(v.value instanceof List<?> l) || l.stream().anyMatch(x -> !(x instanceof String))) throw err(v, message);
        return l.stream().map(String::valueOf).toList();
    }

    private List<String> breaks(Jsonc.Node obj, String what) {
        List<String> out = strings(obj, "breaks", what + ".breaks must be a list of extension ids");
        for (String id : out) {
            if (!id.matches(EXTENSION_ID))
                throw err(
                        obj.get("breaks"),
                        what + ".breaks takes extension ids such as \"me/lint\", not \"" + id + "\""
                );
        }
        return out;
    }

    private boolean bool(Jsonc.Node obj, String key) {
        Jsonc.Node v = obj.get(key);
        if (v == null) return false;
        if (!(v.value instanceof Boolean b)) throw err(v, key + " must be true or false");
        return b;
    }

    private String text(Jsonc.Node obj, String key) {
        Jsonc.Node v = obj.get(key);
        if (v == null) return null;
        if (!(v.value instanceof String s)) throw err(v, key + " must be a string");
        return s;
    }

    /**
     * The 1-based line of an offset in the manifest's text.
     */
    public int line(int offset) {
        return reader.line(offset);
    }

    /**
     * The 1-based line of a top-level field, or of an entry in it (a list's text, an object's key); the field's when it
     * has no such entry, and 0 when the manifest has no such field, for example because it inherits it.
     *
     * @param entry the entry, or null for the field itself
     */
    public int lineOf(String field, String entry) {
        Jsonc.Member m = root.members.get(field);
        if (m == null) return 0;
        if (entry != null && m.value.members != null && m.value.members.get(entry) != null)
            return line(m.value.members.get(entry).keyStart);
        if (entry != null && m.value.items != null) {
            for (Jsonc.Node n : m.value.items)
                if (entry.equals(n.value)) return line(n.start);
        }
        return line(m.keyStart);
    }

    /**
     * A failure at a top-level field, or at an entry in it: see {@link #lineOf}.
     */
    public JpmException error(String field, String entry, String message) {
        return JpmException.at(file, lineOf(field, entry), message);
    }

    /**
     * The failure of a command that starts a program in a module without a {@code "main"}.
     *
     * @param consequence what cannot be done, such as {@code so it cannot be bundled}, or null
     */
    public JpmException noMain(String consequence) {
        return JpmException.at(file, 0, name + " has no \"main\"" + (consequence == null ? "" : ", " + consequence))
                .withHint("add the class to start, such as \"main\": \"com.example.App\"");
    }

    /**
     * The first jpm version a project can pin: earlier ones reject the {@code "jpm"} field.
     */
    public static final String FIRST_PINNABLE = "0.20.0";

    /**
     * The first jpm version that reads a range in {@code "jpm"}: a range never takes an earlier one.
     */
    public static final String FIRST_WITH_RANGES = "0.37.0";

    /**
     * Whether {@code version} is a jpm version a project can pin ({@link #FIRST_PINNABLE} or later).
     */
    public static boolean pinnable(String version) {
        try {
            return Version.of(version).compareTo(Version.of(FIRST_PINNABLE)) >= 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String jpmVersion(Manifest parent) {
        Jsonc.Node n = root.get("jpm");
        if (n == null) return null;
        if (parent != null) throw err(n, "pin jpm's version in the workspace root's " + FILE + ", not in a module's");
        VersionSpec spec = null;
        if (n.value instanceof String v) {
            try {
                spec = VersionSpecs.parse(v);
            } catch (IllegalArgumentException e) {
                throw err(n, "jpm: " + e.getMessage());
            }
        }
        if (spec == null
                || spec.isExact() && !spec.exactVersion().toString().matches("\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.-]+)?"))
            throw err(
                    n,
                    "jpm must be a released version, such as \"" + FIRST_WITH_RANGES
                            + "\", or a range, such as \"~" + FIRST_WITH_RANGES + "\" or \"latest\""
            );
        if (spec.isExact() && !pinnable(spec.exactVersion().toString())) {
            throw err(
                    n,
                    "jpm " + spec.exactVersion() + " cannot be pinned: only jpm " + FIRST_PINNABLE
                            + " and later know the \"jpm\" field"
            );
        }
        return (String) n.value;
    }

    private Integer testJobs(Manifest parent) {
        Jsonc.Node n = root.get("testJobs");
        if (n == null) return null;
        if (parent != null) throw err(n, "set testJobs in the workspace root's " + FILE + ", not in a module's");
        if (!(n.value instanceof BigDecimal jobs)
                || jobs.stripTrailingZeros().scale() > 0
                || jobs.signum() <= 0
                || jobs.compareTo(BigDecimal.valueOf(1000)) > 0)
            throw err(n, "testJobs must be a number of JVMs, 1 or more");
        return jobs.intValue();
    }

    private Duration releaseAge(Manifest parent) {
        Jsonc.Node n = root.get("minimumReleaseAge");
        if (n == null) return null;
        if (parent != null)
            throw err(n, "set minimumReleaseAge in the workspace root's " + FILE + ", not in a module's");
        Duration d = n.isString() ? parseAge((String) n.value) : null;
        if (d == null)
            throw err(n, "minimumReleaseAge must be a number and a unit, such as \"7 days\", \"12h\" or \"2 weeks\"");
        return d;
    }

    /**
     * A duration such as {@code 7 days}, {@code 7d}, {@code 12 hours} or {@code 2w}, or null when it is not one.
     */
    public static Duration parseAge(String text) {
        Matcher m = Pattern.compile("(\\d{1,6})\\s*(m|min|mins|minutes?|h|hours?|d|days?|w|weeks?)")
                .matcher(text.strip().toLowerCase(Locale.ROOT));
        if (!m.matches()) return null;
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2).charAt(0)) {
            case 'm' -> Duration.ofMinutes(n);
            case 'h' -> Duration.ofHours(n);
            case 'd' -> Duration.ofDays(n);
            default -> Duration.ofDays(7 * n);
        };
    }

    private Map<String, List<String>> trustedKeys(Manifest parent) {
        Jsonc.Node n = root.get("trustedKeys");
        if (n == null) return Map.of();
        if (parent != null) throw err(n, "set trustedKeys in the workspace root's " + FILE + ", not in a module's");
        String shape = "trustedKeys must be an object of OpenPGP key fingerprint to the packages the key signs, such as"
                + " {\"7A1E 4B8C ... 9F02\": \"com.example\"} or [\"com.example\", \"org.other:lib\"]";
        if (!n.isObject()) throw err(n, shape);
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Jsonc.Member e : n.members.values()) {
            String fpr = dev.jpm.signing.Signatures.fingerprint(e.key);
            if (!fpr.matches("[0-9A-F]{40}")) {
                throw JpmException.at(
                        file,
                        line(e.keyStart),
                        "trustedKeys: \"" + e.key + "\" is not a key fingerprint (40 hexadecimal digits)"
                )
                        .withHint("`gpg --fingerprint <key>` shows it; a short key id is not enough to trust a key by");
            }
            List<String> patterns = new ArrayList<>();
            if (e.value.isString()) patterns.add((String) e.value.value);
            else if (e.value.isArray() && e.value.items.stream().allMatch(Jsonc.Node::isString)) {
                for (Jsonc.Node x : e.value.items) patterns.add((String) x.value);
            } else throw err(e.value, shape);
            if (patterns.isEmpty() || patterns.stream().anyMatch(String::isBlank)) throw err(e.value, shape);
            out.put(fpr, List.copyOf(patterns));
        }
        return out;
    }

    private Map<String, String> releaseAgeExceptions(Manifest parent) {
        Jsonc.Node n = root.get("releaseAgeExceptions");
        if (n == null) return Map.of();
        if (parent != null)
            throw err(n, "set releaseAgeExceptions in the workspace root's " + FILE + ", not in a module's");
        if (!n.isObject())
            throw err(
                    n,
                    "releaseAgeExceptions must be an object of package to the version that may be younger, such as"
                            + " {\"com.example:lib\": \"1.4.2\"}"
            );
        Map<String, String> out = new LinkedHashMap<>();
        for (Jsonc.Member e : n.members.values()) {
            DepKey key;
            try {
                key = DepKey.declared(e.key);
            } catch (JpmException ex) {
                throw ex.in(file, line(e.keyStart));
            }
            if (!key.isMaven() && !key.isGit())
                throw JpmException.at(
                        file,
                        line(e.keyStart),
                        e.key + " has no releases to wait for: name a Maven or Git package"
                );
            if (!e.value.isString() || ((String) e.value.value).isBlank()) {
                throw err(
                        e.value,
                        "releaseAgeExceptions." + e.key
                                + " must be the one version that may be younger, such as \"1.4.2\""
                );
            }
            out.put(key.toString(), ((String) e.value.value).strip());
        }
        return out;
    }

    /**
     * An error at the line of a value in the manifest.
     */
    public JpmException err(Jsonc.Node n, String msg) {
        return reader.err(n, msg);
    }

    /**
     * The target whose folders {@link #sourceDirs(Path)} and the others name: the JVM, or the first one of a module that
     * is not built for it.
     */
    private String mainTarget() {
        return jvm() ? KotlinTarget.JVM : targets.keySet().iterator().next();
    }

    /**
     * The source folders of a target: those every target shares, then its own.
     */
    public List<Path> sourceDirs(Path moduleDir, String target) {
        List<Path> out = new ArrayList<>(
                sources.isEmpty()
                        ? List.of(moduleDir.resolve(layout.shared("Main")))
                        : sources.stream().map(moduleDir::resolve).toList()
        );
        for (String t : KotlinTarget.andFamily(target)) out.addAll(layout.ownSources(moduleDir, t, "Main"));
        return out;
    }

    /**
     * The resource folders of a target: its own, whose files win, then those every target shares.
     */
    public List<Path> resourceDirs(Path moduleDir, String target) {
        List<Path> out = ownResources(moduleDir, target, "Main");
        if (resources.isEmpty()) out.add(layout.sharedResources(moduleDir, "Main"));
        else
            for (String r : resources) out.add(moduleDir.resolve(r));
        return out;
    }

    private List<Path> ownResources(Path moduleDir, String target, String kind) {
        List<Path> out = new ArrayList<>();
        for (String t : KotlinTarget.andFamily(target).reversed()) out.add(layout.ownResources(moduleDir, t, kind));
        return out;
    }

    /**
     * The test resource folders of a target: its own, whose files win, then those every target shares.
     */
    public List<Path> testResourceDirs(Path moduleDir, String target) {
        List<Path> out = ownResources(moduleDir, target, "Test");
        out.add(layout.sharedResources(moduleDir, "Test"));
        return out;
    }

    /**
     * The test source folders of a target: those every target shares, then its own.
     */
    public List<Path> testSourceDirs(Path moduleDir, String target) {
        List<Path> out = new ArrayList<>(List.of(moduleDir.resolve(layout.shared("Test"))));
        for (String t : KotlinTarget.andFamily(target)) out.addAll(layout.ownSources(moduleDir, t, "Test"));
        return out;
    }

    /**
     * The module's test resource folders: the layout's one, and before it the JVM's own for a module that lists its targets.
     */
    public List<Path> testResourceDirs(Path moduleDir) {
        if (targets.isEmpty()) return List.of(layout.testResources(moduleDir));
        return testResourceDirs(moduleDir, mainTarget());
    }

    /**
     * The module's source folders: {@code "sources"}, or the layout's one; with the JVM's own for a module that lists its
     * targets.
     */
    public List<Path> sourceDirs(Path moduleDir) {
        if (!targets.isEmpty()) return sourceDirs(moduleDir, mainTarget());
        if (!sources.isEmpty()) return sources.stream().map(moduleDir::resolve).toList();
        List<Path> out = new ArrayList<>(List.of(layout.sources(moduleDir)));
        if (layout == Layout.MAVEN) {
            if (kotlin != null) out.add(moduleDir.resolve("src/main/kotlin"));
            if (groovy != null) out.add(moduleDir.resolve("src/main/groovy"));
            if (scala != null) out.add(moduleDir.resolve("src/main/scala"));
        }
        return List.copyOf(out);
    }

    /**
     * The module's test source folders: the layout's, and {@code src/test/kotlin}, {@code groovy} or {@code scala} for those languages in the Maven layout.
     */
    public List<Path> testSourceDirs(Path moduleDir) {
        if (!targets.isEmpty()) return testSourceDirs(moduleDir, mainTarget());
        List<Path> out = new ArrayList<>(List.of(layout.tests(moduleDir)));
        if (layout == Layout.MAVEN) {
            if (kotlin != null) out.add(moduleDir.resolve("src/test/kotlin"));
            if (groovy != null) out.add(moduleDir.resolve("src/test/groovy"));
            if (scala != null) out.add(moduleDir.resolve("src/test/scala"));
        }
        return List.copyOf(out);
    }

    /**
     * The module's resource folders: {@code "resources"}, or the layout's one.
     */
    public List<Path> resourceDirs(Path moduleDir) {
        if (!targets.isEmpty()) return resourceDirs(moduleDir, mainTarget());
        if (resources.isEmpty()) return List.of(layout.resources(moduleDir));
        return resources.stream().map(moduleDir::resolve).toList();
    }

    /**
     * Major Java version requested ("graalvm-21" gives 21), or null for "any".
     */
    public Integer javaMajor() {
        if (java == null) return null;
        String digits = java.replaceAll(".*?(\\d+).*", "$1");
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            throw error("java", null, "invalid java version \"" + java + "\"")
                    .withHint("name a version, such as \"21\" or \"temurin-21\"");
        }
    }

    /**
     * Bytecode target, defaults to the java version.
     */
    public Integer targetMajor() {
        if (target != null) {
            try {
                return Integer.parseInt(target.replaceFirst("^1\\.", ""));
            } catch (NumberFormatException e) {
                throw error("target", null, "invalid target \"" + target + "\"")
                        .withHint("name a Java version, such as \"17\"");
            }
        }
        return javaMajor();
    }

    /**
     * The dependencies of one section.
     */
    public List<Dependency> deps(Scope s) {
        return dependencies.stream().filter(d -> d.scope == s).toList();
    }
}
