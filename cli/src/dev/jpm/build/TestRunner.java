package dev.jpm.build;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.impl.KotlinTests;
import dev.jpm.build.impl.TestProgress;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.resolve.Resolver;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runs tests on the JUnit Platform. JUnit 5 is added automatically when no test framework is declared;
 * any other platform engine on the test classpath works too.
 */
public final class TestRunner {
    private TestRunner() {
    }

    /**
     * Which tests to run.
     *
     * @param filters      class names, {@code Class#method} or class name patterns with {@code *}; empty runs all tests
     * @param tags         JUnit tag expressions a test must match, all tests when empty
     * @param excludedTags JUnit tag expressions of tests to leave out
     */
    public record Selection(List<String> filters, List<String> tags, List<String> excludedTags, boolean trace) {
        /**
         * A selection that does not trace.
         */
        public Selection(List<String> filters, List<String> tags, List<String> excludedTags) {
            this(filters, tags, excludedTags, false);
        }
    }

    /**
     * The tracing agent's filter for a module's tests: what the test framework does and what is done to the test classes
     * stays out of the module's configuration, which is for the application.
     */
    static String traceFilter(Path testClasses) {
        List<String> rules = new ArrayList<>(List.of("{ \"includeClasses\": \"**\" }"));
        for (String pkg : List.of(
                "org.junit.**",
                "org.opentest4j.**",
                "org.apiguardian.**",
                "org.jspecify.**",
                "jdk.internal.**"
        )) {
            rules.add("{ \"excludeClasses\": \"" + pkg + "\" }");
        }
        for (Path f : Fs.files(testClasses, ".class")) {
            String name = Fs.slash(testClasses.relativize(f)).replace('/', '.');
            rules.add("{ \"excludeClasses\": \"" + name.substring(0, name.length() - ".class".length()) + "\" }");
        }
        return "{\n  \"rules\": [\n    " + String.join(",\n    ", rules) + "\n  ]\n}\n";
    }

    /**
     * A module's tests, compiled.
     *
     * @param tests   whether it has any
     * @param command what runs them, or null when there is nothing to run
     * @param code    the result when there is nothing to run
     */
    public record Prepared(
            Project.Module module,
            boolean tests,
            List<String> command,
            Map<String, String> env,
            boolean progress,
            int code
    ) {
        private static Prepared none(Project.Module m, boolean tests, int code) {
            return new Prepared(m, tests, null, Map.of(), false, code);
        }

        private Path events() {
            return progress ? module.cacheDir().resolve("test-progress.events") : null;
        }
    }

    private static final int MOST_JOBS = 8;

    /**
     * How many modules' tests run at the same time: {@code JPM_TEST_JOBS}, else {@code "testJobs"}, else half the
     * processors, up to 8.
     *
     * @param env the value of {@code JPM_TEST_JOBS}, or null
     */
    public static int jobs(Manifest root, String env) {
        if (env != null && !env.isBlank()) {
            if (env.strip().matches("[1-9]\\d{0,3}")) return Integer.parseInt(env.strip());
            throw new JpmException("JPM_TEST_JOBS must be a number of modules, 1 or more, not \"" + env + "\"", 2);
        }
        if (root.testJobs != null) return root.testJobs;
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, MOST_JOBS);
    }

    /**
     * Runs the tests of modules, {@code jobs} at a time, and returns the exit code of each, {@link #NO_MATCH} for one that has none
     * of the test classes the filters name. The output comes one module after another, in their order.
     */
    public static List<Integer> run(List<Prepared> modules, int jobs) {
        List<Prepared> some = modules.stream().filter(p -> p.command != null).toList();
        List<Integer> codes = new ArrayList<>();
        if (jobs == 1 || some.size() < 2) {
            for (Prepared p : modules) codes.add(p.command == null ? none(p) : run(p));
            return codes;
        }
        List<Path> events = some.stream()
                .map(Prepared::events)
                .filter(Objects::nonNull)
                .toList();
        List<Exec.Command> commands = some.stream()
                .map(p -> new Exec.Command(p.module.dir, TestProgress.relayed(p.command, p.events()), p.env))
                .toList();
        try (TestProgress ignored = events.isEmpty() ? null : TestProgress.of(events);
                Exec.Relay relay = Exec.relay(commands, jobs)) {
            for (Prepared p : modules) {
                if (p.command == null) {
                    codes.add(none(p));
                    continue;
                }
                Log.step("Testing", p.module.name());
                codes.add(relay.next());
            }
        }
        return codes;
    }

    private static int none(Prepared p) {
        if (!p.tests) Log.info(p.module.name() + ": no tests");
        return p.code;
    }

    private static int run(Prepared p) {
        Log.step("Testing", p.module.name());
        if (!p.progress) return Exec.inherit(p.module.dir, p.command, p.env);
        return TestProgress.run(p.module.dir, p.command, p.env, p.events());
    }

    /**
     * Compiles a module's tests, for {@link #run(List, int)}, which writes JUnit XML reports into {@code reports} when
     * it is not null.
     */
    public static Prepared prepare(Builder b, Project.Module m, Selection selection, Path reports) {
        boolean tests;
        try (Log.Progress ignored = Log.working("Compiling", m.name() + " and its tests")) {
            tests = b.compileTests(m);
        }
        if (!tests) {
            return Prepared.none(m, false, selection.filters().isEmpty() ? 0 : NO_MATCH);
        }
        List<String> filters = selection.filters().stream().filter(f -> selects(m, f)).toList();
        if (!selection.filters().isEmpty() && filters.isEmpty()) return Prepared.none(m, true, NO_MATCH);
        List<Path> cp = b.testRuntimeClasspath(m);
        String platform = platformVersion(b.graph, m);
        if (platform == null) {
            throw new JpmException(m.name() + ": the test classpath has no JUnit Platform engine")
                    .withHint("add a test framework: `jpm add --test " + ResolveInputs.JUNIT_JUPITER + "`");
        }
        List<Path> launcher = b.resolveTool(
                List.of(new Resolver.Root(
                        "jpm test runner",
                        DepKey.maven("org.junit.platform", "junit-platform-console"),
                        platform
                )),
                null,
                Graph.Walk.RUNTIME
        );
        List<Path> full = new ArrayList<>(launcher);
        full.addAll(cp);
        Jdk jdk = selection.trace() ? b.graalvm(m.manifest) : b.jdk(m.manifest);
        List<String> cmd = new ArrayList<>();
        cmd.add(jdk.java());
        if (selection.trace()) {
            Path dir = Builder.nativeConfigDir(m);
            boolean earlier = Files.exists(dir.resolve("reflect-config.json"))
                    || Files.exists(dir.resolve("reachability-metadata.json"));
            Fs.mkdirs(dir);
            Path filter = b.project.dir.resolve(".cache").resolve("trace").resolve(m.name() + "-test-filter.json");
            Fs.write(filter, traceFilter(Builder.testClassesDir(m)));
            cmd.add("-agentlib:native-image-agent=config-" + (earlier ? "merge" : "output") + "-dir=" + dir
                    + ",caller-filter-file=" + filter + ",access-filter-file=" + filter);
        }
        if (m.manifest.dependencies.stream().anyMatch(d -> d.key().isGradle())) cmd.addAll(GRADLE_JVM_ARGS);
        cmd.addAll(m.manifest.testJvmArgs);
        cmd.addAll(extraJvmArgs(System.getenv("JPM_TEST_JVM_ARGS")));
        Path listener = Log.interactive() && !selection.trace() ? TestProgress.listener(jdk, launcher) : null;
        if (listener != null) full.add(listener);
        cmd.add("-cp");
        cmd.add(Compiler.join(Compiler.distinct(full)));
        cmd.add("org.junit.platform.console.ConsoleLauncher");
        if (Version.of(platform).compareTo(Version.of("1.10")) >= 0) cmd.add("execute");
        cmd.add("--disable-banner");
        cmd.add("--details=tree");
        if (reports != null) {
            Fs.deleteTree(reports);
            Fs.mkdirs(reports);
            cmd.add("--reports-dir=" + reports);
        }
        if (filters.isEmpty()) {
            cmd.add("--scan-class-path=" + Builder.testClassesDir(m));
        } else {
            cmd.addAll(selectors(filters, Builder.testClassesDir(m)));
        }
        for (String t : selection.tags()) cmd.add("--include-tag=" + t);
        for (String t : selection.excludedTags()) cmd.add("--exclude-tag=" + t);
        return new Prepared(m, true, cmd, Env.forChild(b.project.dir, Env.Mode.DEVELOPMENT), listener != null, 0);
    }

    /**
     * The launcher's options for class names, methods and patterns. The launcher scans for patterns and takes no class or
     * method besides, so next to a pattern a class is a pattern too, and a method is refused.
     */
    static List<String> selectors(List<String> filters, Path testClasses) {
        List<String> out = new ArrayList<>();
        boolean scan = filters.stream().anyMatch(f -> f.contains("*"));
        if (scan) out.add("--scan-class-path=" + testClasses);
        for (String f : filters) {
            if (f.contains("#") && scan) {
                throw new JpmException("A test method (" + f + ") and a pattern cannot run together", 255)
                        .withHint("run them one after the other, or name the method's class");
            }
            if (f.contains("#")) out.add("--select-method=" + f);
            else if (scan)
                out.add("--include-classname=" + f.replace(".", "\\.").replace("$", "\\$").replace("*", ".*"));
            else out.add("--select-class=" + f);
        }
        return out;
    }

    /**
     * Why this machine cannot run the tests of a Kotlin target other than the JVM, or null when it can.
     */
    public static String cannotRun(String target) {
        return KotlinTests.cannotRun(target);
    }

    /**
     * Runs the tests of a module for a Kotlin target other than the JVM, on Node.js or as a program of their own.
     *
     * @param program what {@link Builder#targetTests} built
     * @param reports the folder for a JUnit XML report, or null
     * @return 0 when they passed, {@link #NO_MATCH} when the filters select none
     */
    public static int run(Project.Module m, String target, Path program, Selection selection, Path reports) {
        return KotlinTests.run(m, target, program, selection, reports);
    }

    /**
     * What {@link #run} returns when the module has none of the test classes the filters name.
     */
    public static final int NO_MATCH = -1;

    /**
     * Whether a filter can select tests of this module: a pattern always can; a class, or a method of one,
     * only when the module's compiled tests have that class.
     */
    static boolean selects(Project.Module m, String filter) {
        if (filter.contains("*")) return true;
        String cls = filter.contains("#") ? filter.substring(0, filter.indexOf('#')) : filter;
        return Files.exists(Builder.testClassesDir(m).resolve(cls.replace('.', '/') + ".class"));
    }

    /**
     * JVM options from {@code JPM_TEST_JVM_ARGS}, separated by spaces, for example a coverage agent.
     */
    static List<String> extraJvmArgs(String value) {
        if (value == null || value.isBlank()) return List.of();
        return List.of(value.strip().split("\\s+"));
    }

    /**
     * What Gradle opens in the JDK for its daemon and workers (JpmsConfiguration in Gradle's sources).
     */
    static final List<String> GRADLE_JVM_ARGS = List.of(
            "--add-opens=java.base/java.util=ALL-UNNAMED",
            "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
            "--add-opens=java.prefs/java.util.prefs=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
            "--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
            "--add-opens=java.base/java.nio.charset=ALL-UNNAMED",
            "--add-opens=java.base/java.net=ALL-UNNAMED",
            "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
            "--add-opens=java.xml/javax.xml.namespace=ALL-UNNAMED",
            "--add-opens=java.base/java.time=ALL-UNNAMED"
    );

    private static String platformVersion(Graph g, Project.Module m) {
        List<Graph.Edge> roots = new ArrayList<>(ResolveInputs.rootEdges(m, Manifest.Scope.TEST));
        roots.addAll(ResolveInputs.rootEdges(m, Manifest.Scope.RUNTIME));
        for (String id : g.closure(roots, Graph.Walk.ALL)) {
            if (id.equals("org.junit.platform:junit-platform-engine")) return g.get(id).version;
        }
        return null;
    }
}
