package dev.jpm.build.impl;

import dev.jpm.Manifest.KotlinTarget;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.Env;
import dev.jpm.build.TestRunner;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class KotlinTests {
    private static final String RUNNER = "/dev/jpm/kotlin-tests.mjs";
    private static final Pattern MESSAGE = Pattern.compile("##teamcity\\[(\\w+)((?:\\|.|[^|\\]])*+)]");
    private static final Pattern FIELD = Pattern.compile("(\\w+)='((?:\\|.|[^|'])*+)'");

    record Case(String suite, String name, String failure, String details, boolean ignored, long millis) {
    }

    private final List<Case> cases = new ArrayList<>();
    private final Deque<String> suites = new ArrayDeque<>();
    private String shown;
    private String failure, details;

    KotlinTests() {
    }

    List<Case> cases() {
        return cases;
    }

    public static String cannotRun(String target) {
        if (KotlinTargets.unbuildable(target)) return "only macOS can build them";
        if (!KotlinTarget.isNative(target)) return Exec.which("node") == null ? "there is no Node.js on PATH" : null;
        return target.equals(KotlinNative.host()) ? null : "only " + target + " can run them";
    }

    public static int run(Project.Module m, String target, Path program, TestRunner.Selection selection, Path reports) {
        List<String> command = new ArrayList<>();
        if (KotlinTarget.isNative(target)) {
            command.add(program.toString());
            command.add("--ktest_logger=TEAMCITY");
            if (!selection.filters().isEmpty()) command.add("--ktest_filter=" + nativeFilter(selection.filters()));
        } else {
            boolean wasi = target.equals(KotlinTarget.WASM_WASI);
            String name = program.getFileName().toString();
            Path code = wasi ? program.resolveSibling(name.substring(0, name.lastIndexOf('.')) + ".wasm") : program;
            command.addAll(List.of(
                    Exec.which("node").toString(),
                    "--no-warnings",
                    runner(m, target).toString(),
                    target,
                    code.toString()
            ));
            command.addAll(selection.filters());
        }
        Log.step("Testing", m.name() + " for " + target);
        KotlinTests tests = new KotlinTests();
        int exit = tests.execute(m.dir, command, Env.forChild(m.dir, Env.Mode.DEVELOPMENT));
        tests.cases.removeIf(c -> c.ignored() && !selects(selection.filters(), c));
        if (reports != null) Fs.write(reports.resolve("TEST-" + target + ".xml"), tests.xml(m.name() + " " + target));
        long failed = tests.cases.stream().filter(c -> c.failure() != null).count();
        long ignored = tests.cases.stream().filter(Case::ignored).count();
        if (tests.cases.isEmpty() && exit == 0) {
            if (!selection.filters().isEmpty()) return TestRunner.NO_MATCH;
            Log.info(m.name() + ": no tests for " + target);
            return 0;
        }
        Log.info("  " + tests.cases.size() + (tests.cases.size() == 1 ? " test" : " tests") + " for " + target
                + ": " + (tests.cases.size() - failed - ignored) + " passed, " + failed
                + " failed" + (ignored == 0 ? "" : ", " + ignored + " ignored"));
        if (failed > 0 || exit == 0) return failed > 0 ? 1 : 0;
        Log.warn(m.name() + ": the tests for " + target + " ended early (exit " + exit + ")");
        return exit;
    }

    static boolean selects(List<String> filters, Case c) {
        return filters.isEmpty()
                || filters.stream().anyMatch(f -> {
                    String name = f.contains("#") ? c.suite() + "#" + c.name() : c.suite();
                    return Pattern.matches("\\Q" + f.replace("*", "\\E.*\\Q") + "\\E", name);
                });
    }

    static String nativeFilter(List<String> filters) {
        List<String> out = new ArrayList<>();
        for (String f : filters) out.add(f.contains("#") ? f.replace('#', '.') : f + ".*");
        return String.join(":", out);
    }

    private static Path runner(Project.Module m, String target) {
        Path file = KotlinTargets.cache(m, target).resolve("tests").resolve("kotlin-tests.mjs");
        try (InputStream in = KotlinTests.class.getResourceAsStream(RUNNER)) {
            if (in == null) throw new IllegalStateException("jpm was built without " + RUNNER);
            Fs.writeIfChanged(file, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw JpmException.io("Could not write " + file, e);
        }
        return file;
    }

    private int execute(Path dir, List<String> command, Map<String, String> env) {
        Log.debug("$ " + String.join(" ", command));
        ProcessBuilder pb = new ProcessBuilder(command)
                .directory(dir.toFile())
                .redirectInput(ProcessBuilder.Redirect.INHERIT)
                .redirectErrorStream(true);
        pb.environment().remove("JPM_AS");
        pb.environment().putAll(env);
        try {
            Process p = pb.start();
            Runtime.getRuntime().addShutdownHook(new Thread(p::destroy));
            try (BufferedReader in =
                    new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) read(line);
            }
            return p.waitFor();
        } catch (IOException e) {
            throw JpmException.io("Could not run " + command.getFirst(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        }
    }

    void read(String line) {
        int from = 0;
        Matcher m = MESSAGE.matcher(line);
        while (m.find()) {
            if (m.start() > from) Log.info("    " + line.substring(from, m.start()));
            from = m.end();
            Map<String, String> fields = new HashMap<>();
            Matcher f = FIELD.matcher(m.group(2));
            while (f.find()) fields.put(f.group(1), unescape(f.group(2)));
            event(m.group(1), fields);
        }
        if (from == 0 || from < line.length()) Log.info("    " + line.substring(from));
    }

    private void event(String kind, Map<String, String> fields) {
        String name = fields.getOrDefault("name", "");
        switch (kind) {
            case "testSuiteStarted" -> suites.addLast(name);
            case "testSuiteFinished" -> suites.pollLast();
            case "testStarted" -> failure = details = null;
            case "testFailed" -> {
                failure = fields.getOrDefault("message", "");
                details = fields.getOrDefault("details", "");
            }
            case "testIgnored" -> add(new Case(suite(), name, null, null, true, 0));
            case "testFinished" -> {
                String duration = fields.getOrDefault("duration", "0");
                add(new Case(
                        suite(),
                        name,
                        failure,
                        details,
                        false,
                        duration.matches("\\d{1,15}") ? Long.parseLong(duration) : 0
                ));
                failure = details = null;
            }
            default -> Log.trace("test runner: " + kind);
        }
    }

    private String suite() {
        return String.join(".", suites.stream().filter(s -> !s.isEmpty()).toList());
    }

    private void add(Case c) {
        cases.add(c);
        if (!c.suite().equals(shown)) Log.info("  " + c.suite());
        shown = c.suite();
        if (c.ignored()) {
            Log.info("    ignored  " + c.name());
        } else if (c.failure() == null) {
            Log.info("    passed   " + c.name());
        } else {
            Log.info("    failed   " + c.name() + ": " + c.failure());
            c.details().strip().lines()
                    .filter(l -> !l.isBlank() && !l.endsWith(c.failure()))
                    .limit(15)
                    .forEach(l -> Log.info(Log.dim("      " + l.strip())));
        }
    }

    static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '|' || i + 1 == s.length()) {
                out.append(c);
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
                case 'n', 'l', 'x', 'p' -> out.append('\n');
                case 'r' -> out.append('\r');
                default -> out.append(e);
            }
        }
        return out.toString();
    }

    String xml(String name) {
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"")
                .append(escape(name))
                .append("\" tests=\"")
                .append(cases.size())
                .append("\" skipped=\"")
                .append(cases.stream().filter(Case::ignored).count())
                .append("\" failures=\"")
                .append(cases.stream().filter(c -> c.failure() != null).count())
                .append("\" errors=\"0\">\n");
        for (Case c : cases) {
            sb.append("<testcase name=\"")
                    .append(escape(c.name()))
                    .append("\" classname=\"")
                    .append(escape(c.suite()))
                    .append("\" time=\"")
                    .append(c.millis() / 1000)
                    .append('.')
                    .append(Long.toString(1000 + c.millis() % 1000), 1, 4)
                    .append("\">\n");
            if (c.ignored()) sb.append("<skipped/>\n");
            if (c.failure() != null)
                sb.append("<failure message=\"")
                        .append(escape(c.failure()))
                        .append("\" type=\"AssertionError\"><![CDATA[")
                        .append(c.details().replace("]]>", "]]]]><![CDATA[>"))
                        .append("]]></failure>\n");
            sb.append("</testcase>\n");
        }
        return sb.append("</testsuite>\n").toString();
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("\n", "&#10;");
    }
}
