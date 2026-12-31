package dev.jpm.build;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.impl.KotlinTests;
import dev.jpm.build.impl.TestProgress;
import dev.jpm.build.impl.TestReports;
import dev.jpm.build.impl.TestSplit;
import dev.jpm.build.impl.TestSummary;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.resolve.Resolver;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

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
     * A module's tests, compiled, for {@link #run(List, int)}.
     */
    public static final class Prepared {
        private final Project.Module module;
        private final boolean tests;
        private final int code;
        private List<String> command;
        private List<String> selectors = List.of();
        private Map<String, String> env = Map.of();
        private Path testClasses;
        private Path reports;
        private Path times;
        private boolean progress;
        private boolean split;
        private boolean debugged;

        private Prepared(Project.Module module, boolean tests, int code) {
            this.module = module;
            this.tests = tests;
            this.code = code;
        }

        private Path events(int part) {
            return progress ? module.cacheDir().resolve("test-progress-" + part + ".events") : null;
        }

        private Path results(int part) {
            return module.cacheDir().resolve("test-results").resolve(ProcessHandle.current().pid() + "-" + part);
        }

        private Map<String, Long> known() {
            return command != null && split && !debugged ? TestSplit.times(times, testClasses) : Map.of();
        }

        private List<String> command(int part, List<List<String>> moved) {
            List<String> cmd = new ArrayList<>(command);
            Fs.deleteTree(results(part));
            Fs.mkdirs(results(part));
            cmd.add("--reports-dir=" + results(part));
            if (part > 0) {
                for (String c : moved.get(part - 1)) cmd.add("--select-class=" + c);
                return cmd;
            }
            cmd.addAll(selectors);
            for (List<String> other : moved)
                for (String c : other) cmd.add("--exclude-classname=" + c.replace(".", "\\.").replace("$", "\\$"));
            return cmd;
        }

        private void finish(int parts) {
            List<Path> results = IntStream.range(0, parts).mapToObj(this::results).toList();
            if (reports != null) TestReports.collect(results, reports);
            if (times != null) {
                Map<String, Long> took = TestReports.times(results);
                if (took != null) TestSplit.save(times, took);
            }
            results.forEach(Fs::deleteTree);
        }
    }

    private static final int MOST_JOBS = 8;

    /**
     * How many JVMs run tests at the same time: {@code "testJobs"}, else half the processors, up to 8.
     */
    public static int jobs(Manifest root) {
        if (root.testJobs != null) return root.testJobs;
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, MOST_JOBS);
    }

    /**
     * Runs the tests of modules in up to {@code jobs} JVMs at a time, and returns the exit code of each module,
     * {@link #NO_MATCH} for one that has none of the test classes the filters name. A module whose tests took much longer
     * than the others' the last time gets several JVMs. The output comes one module after another, in their order.
     */
    public static List<Integer> run(List<Prepared> modules, int jobs) {
        List<Integer> codes = new ArrayList<>();
        List<Prepared> some = modules.stream().filter(p -> p.command != null).toList();
        boolean alone = jobs == 1 || some.stream().anyMatch(p -> p.debugged);
        List<List<List<String>>> moved = alone
                ? some.stream().map(p -> List.<List<String>>of()).toList()
                : TestSplit.plan(some.stream().map(Prepared::known).toList(), jobs);
        if (alone || some.size() + moved.stream().mapToInt(List::size).sum() < 2) {
            for (Prepared p : modules) codes.add(p.command == null ? none(p) : run(p));
            return codes;
        }
        List<Path> events = new ArrayList<>();
        List<Exec.Command> commands = new ArrayList<>();
        for (int i = 0; i < some.size(); i++) {
            Prepared p = some.get(i);
            for (int part = 0; part <= moved.get(i).size(); part++) {
                Path file = p.events(part);
                if (file != null) events.add(file);
                commands.add(
                        new Exec.Command(p.module.dir, TestProgress.relayed(p.command(part, moved.get(i)), file), p.env)
                );
            }
        }
        try (TestProgress ignored = events.isEmpty() ? null : TestProgress.of(events);
                Exec.Relay relay = Exec.relay(commands, jobs)) {
            int next = 0;
            for (Prepared p : modules)
                codes.add(p.command == null ? none(p) : relay(p, relay, moved.get(next++).size() + 1));
        }
        return codes;
    }

    private static int relay(Prepared p, Exec.Relay relay, int parts) {
        Log.step("Testing", p.module.name() + (parts == 1 ? "" : Log.dim(" (in " + parts + " JVMs)")));
        int code = 0;
        if (parts == 1) code = relay.next();
        else {
            TestSummary summary = new TestSummary();
            for (int part = 0; part < parts; part++) {
                int now = relay.next(summary::accept);
                summary.endPart();
                if (code == 0) code = now;
            }
            byte[] text = summary.text().getBytes(StandardCharsets.UTF_8);
            Log.child(text, text.length, false);
        }
        p.finish(parts);
        return code;
    }

    private static int none(Prepared p) {
        if (!p.tests) Log.info(p.module.name() + ": no tests");
        return p.code;
    }

    private static int run(Prepared p) {
        Log.step("Testing", p.module.name());
        List<String> cmd = p.command(0, List.of());
        int code = p.progress
                ? TestProgress.run(p.module.dir, cmd, p.env, p.events(0))
                : Exec.inherit(p.module.dir, cmd, p.env);
        p.finish(1);
        return code;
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
            return new Prepared(m, false, selection.filters().isEmpty() ? 0 : NO_MATCH);
        }
        List<String> filters = selection.filters().stream().filter(f -> selects(m, f)).toList();
        if (!selection.filters().isEmpty() && filters.isEmpty()) return new Prepared(m, true, NO_MATCH);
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
        }
        for (String t : selection.tags()) cmd.add("--include-tag=" + t);
        for (String t : selection.excludedTags()) cmd.add("--exclude-tag=" + t);
        Prepared p = new Prepared(m, true, 0);
        p.command = cmd;
        p.testClasses = Builder.testClassesDir(m);
        p.selectors =
                filters.isEmpty() ? List.of("--scan-class-path=" + p.testClasses) : selectors(filters, p.testClasses);
        p.env = Env.forChild(b.project.dir, Env.Mode.DEVELOPMENT);
        p.reports = reports;
        TestReports.deleteLeftovers(m.cacheDir().resolve("test-results"));
        p.progress = listener != null;
        p.debugged = cmd.stream().anyMatch(a -> a.contains("jdwp"));
        p.split = m.manifest.splitTests && filters.isEmpty() && !selection.trace();
        if (p.split) p.times = b.project.dir.resolve(".cache").resolve("test-times").resolve(m.name() + ".txt");
        return p;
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
