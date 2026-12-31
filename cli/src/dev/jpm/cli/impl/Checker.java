package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Env;
import dev.jpm.build.Modules;
import dev.jpm.build.TestRunner;
import dev.jpm.check.CheckResult;
import dev.jpm.check.Problem;
import dev.jpm.check.ProjectChecks;
import dev.jpm.check.Reports;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

final class Checker {
    record Options(boolean tests, Set<String> only, List<String> excludedTags, boolean frozen) {
    }

    static final List<String> OWN = List.of(
            "manifest",
            "dependencies",
            "release-age",
            "repositories",
            "paths",
            "license",
            "compile",
            "unused-dependencies",
            "module-requires",
            "duplicate-classes"
    );

    private final Path cwd;
    private final Options o;
    private final List<CheckResult> results = new ArrayList<>();
    private final Set<String> known = new LinkedHashSet<>();
    private boolean listedExtensions;
    private Path root;

    Checker(Path cwd, Options o) {
        this.cwd = cwd;
        this.o = o;
    }

    List<CheckResult> run() {
        List<CheckResult> out = checks();
        known.addAll(OWN);
        known.add("tests");
        List<String> unknown = o.only().stream().filter(id -> !known.contains(id)).toList();
        if (!unknown.isEmpty() && listedExtensions) {
            throw new JpmException("No check named " + String.join(", ", unknown), 2)
                    .withHint("the checks are " + String.join(", ", known));
        }
        return out;
    }

    private List<CheckResult> checks() {
        Project p = step("manifest", "project.jsonc loads", () -> Project.find(cwd));
        if (p == null) return skipRest("the project does not load");
        root = p.dir;
        MavenRepo repo = new MavenRepo(p.repositories());
        Graph g = step(
                "dependencies",
                "dependencies resolve",
                () -> Install.run(p, repo, new Install.Options(o.frozen(), false, Set.of(), true))
        );
        if (p.root.minimumReleaseAge != null || !p.root.releaseAgeExceptions.isEmpty()) {
            list(
                    "release-age",
                    "locked versions are at least the minimum release age old",
                    g == null ? null : () -> ProjectChecks.releaseAge(p, g, repo)
            );
        } else {
            known.add("release-age");
        }
        list(
                "repositories",
                "every listed repository serves a locked package",
                g == null ? null : () -> ProjectChecks.repositories(p, g, repo)
        );
        list("paths", "files and folders the manifests name exist", () -> ProjectChecks.paths(p));
        list("license", "the license is an SPDX id and agrees with the license file", () -> ProjectChecks.license(p));
        if (g == null) return skipRest("the dependencies do not resolve");
        Builder b = new Builder(p, g, repo, Env.Mode.DEVELOPMENT);
        List<Project.Module> compiled = new ArrayList<>(),
                jvm = p.modules.stream().filter(m -> m.manifest.jvm()).toList();
        list("compile", "the sources compile", () -> {
            List<Problem> out = new ArrayList<>();
            for (Project.Module m : p.buildOrder()) {
                try {
                    Builder mb = b.forModule(m);
                    if (m.manifest.jvm()) {
                        mb.compileMain(m);
                        mb.compileTests(m);
                    }
                    mb.compileTargets(m);
                    if (m.manifest.jvm()) compiled.add(m);
                } catch (JpmException e) {
                    out.add(problem("compile", e));
                }
            }
            return out;
        });
        boolean any = !compiled.isEmpty() || jvm.isEmpty();
        list(
                "unused-dependencies",
                "every declared dependency is used",
                any
                        ? () -> {
                            List<Problem> out = new ArrayList<>();
                            for (Project.Module m : compiled)
                                out.addAll(ProjectChecks.unusedDependencies(b.forModule(m), m));
                            return out;
                        }
                        : null
        );
        if (p.modules.stream().anyMatch(m -> Modules.moduleInfo(m.srcDirs()) != null)) {
            list(
                    "module-requires",
                    "modules require the dependencies they use",
                    any
                            ? () -> {
                                List<Problem> out = new ArrayList<>();
                                for (Project.Module m : compiled)
                                    out.addAll(ProjectChecks.moduleRequires(b.forModule(m), m));
                                return out;
                            }
                            : null
            );
        } else {
            known.add("module-requires");
        }
        list(
                "duplicate-classes",
                "no class is on a runtime classpath twice",
                any
                        ? () -> {
                            List<Problem> out = new ArrayList<>();
                            for (Project.Module m : compiled)
                                out.addAll(ProjectChecks.duplicateClasses(b.forModule(m), m));
                            return out;
                        }
                        : null
        );
        extensionChecks(p, g);
        listedExtensions = true;
        if (o.tests()) {
            list("tests", "the tests pass", compiled.size() == jvm.size() ? () -> tests(p, b) : null);
        }
        return results;
    }

    private void extensionChecks(Project p, Graph g) {
        List<InstalledExtension> all;
        try {
            all = InstalledExtension.ofProject(p, g);
        } catch (JpmException e) {
            list("extensions", "the extensions' manifests load", () -> List.of(problem("extensions", e)));
            return;
        }
        for (InstalledExtension e : all) {
            String name = e.descriptor().shortName();
            for (Manifest.ExtensionCheck c : e.descriptor().checks()) {
                String id = name + ":" + c.id();
                String title = c.description() != null ? c.description() : e.id() + " " + c.id();
                list(id, title, () -> extensionCheck(p, e, c, id));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private List<Problem> extensionCheck(Project p, InstalledExtension e, Manifest.ExtensionCheck c, String id) {
        Path file = p.dir.resolve(".cache").resolve("check").resolve(id.replace(':', '-') + ".json");
        Fs.mkdirs(file.getParent());
        try {
            Files.deleteIfExists(file);
        } catch (IOException ex) {
            throw JpmException.io("Could not remove " + file, ex);
        }
        int exit = ExtensionCommand.launch(p.dir, p, e, c.run(), Map.of("JPM_CHECK_PROBLEMS", file.toString()));
        List<Problem> out = new ArrayList<>();
        if (Files.isRegularFile(file)) {
            Object parsed;
            try {
                parsed = Jsonc.parse(Fs.read(file));
            } catch (Jsonc.ParseException ex) {
                parsed = null;
                out.add(
                        Problem.error(id, e.id() + " wrote problems that are not JSON: " + ex.getMessage(), file, null)
                );
            }
            if (parsed instanceof List<?> list) {
                for (Object x : list) {
                    if (!(x instanceof Map<?, ?> m)) continue;
                    Map<String, Object> pm = (Map<String, Object>) m;
                    Problem.Severity sev =
                            "warning".equals(pm.get("severity")) ? Problem.Severity.WARNING : Problem.Severity.ERROR;
                    Path f = pm.get("file") instanceof String s ? p.dir.resolve(s) : null;
                    Integer line = pm.get("line") instanceof Number n ? n.intValue() : null;
                    Problem pr = new Problem(
                            sev,
                            String.valueOf(pm.get("message")),
                            f,
                            line,
                            pm.get("hint") instanceof String h ? h : null,
                            id
                    );
                    out.add(pr);
                }
            }
        }
        if (exit != 0 && out.stream().noneMatch(x -> x.severity() == Problem.Severity.ERROR)) {
            out.add(Problem.error(
                    id,
                    e.id() + " " + String.join(" ", c.run()) + " failed (exit " + exit + ")",
                    null,
                    null
            ));
        }
        return out;
    }

    private List<Problem> tests(Project p, Builder b) {
        List<Problem> out = new ArrayList<>();
        Path results = p.dir.resolve(".cache").resolve("check").resolve("tests");
        TestRunner.Selection all = new TestRunner.Selection(List.of(), List.of(), o.excludedTags());
        List<Project.Module> jvm = p.modules.stream().filter(m -> m.manifest.jvm()).toList();
        List<Integer> codes = TestRunner.run(
                jvm.stream()
                        .map(m -> TestRunner.prepare(b.forModule(m), m, all, results.resolve(m.name())))
                        .toList(),
                TestRunner.jobs(p.root, System.getenv("JPM_TEST_JOBS"))
        );
        for (Project.Module m : p.modules) {
            Path reports = results.resolve(m.name());
            Builder mb = b.forModule(m);
            List<String> notRun = new ArrayList<>();
            int code = m.manifest.jvm() ? codes.get(jvm.indexOf(m)) : TestRunner.NO_MATCH;
            try {
                code = TargetSupport.combine(code, TargetSupport.test(mb, m, all, reports, notRun));
            } catch (JpmException e) {
                out.add(problem("tests", e));
            }
            boolean none = code == TestRunner.NO_MATCH;
            for (String why : notRun)
                out.add(none ? Problem.error("tests", why, null, null) : Problem.warning("tests", why, null, null));
            if (code == 0 || code == TestRunner.NO_MATCH) continue;
            List<Problem> failed = ProjectChecks.testFailures(reports, m);
            out.addAll(
                    failed.isEmpty()
                            ? List.of(Problem.error(
                                    "tests",
                                    m.name() + ": the tests failed (exit " + code + ")",
                                    null,
                                    null
                            ))
                            : failed
            );
        }
        return out;
    }

    private <T> T step(String id, String title, Supplier<T> s) {
        if (skipped(id)) return run(s);
        Log.step("Checking", title + Log.dim(" (" + id + ")"));
        try {
            T value = s.get();
            add(new CheckResult(id, title, List.of(), null));
            return value;
        } catch (JpmException e) {
            add(new CheckResult(id, title, List.of(problem(id, e)), null));
            return null;
        }
    }

    private static <T> T run(Supplier<T> s) {
        try {
            return s.get();
        } catch (JpmException e) {
            return null;
        }
    }

    private void list(String id, String title, Supplier<List<Problem>> s) {
        if (skipped(id)) return;
        if (s == null) {
            add(new CheckResult(id, title, List.of(), "an earlier check failed"));
            return;
        }
        Log.step("Checking", title + Log.dim(" (" + id + ")"));
        List<Problem> problems;
        try {
            problems = s.get();
        } catch (JpmException e) {
            problems = List.of(problem(id, e));
        }
        add(new CheckResult(id, title, List.copyOf(problems), null));
    }

    private boolean skipped(String id) {
        known.add(id);
        return !o.only().isEmpty() && !o.only().contains(id);
    }

    private List<CheckResult> skipRest(String why) {
        Set<String> done = new LinkedHashSet<>();
        for (CheckResult r : results) done.add(r.id());
        List<String> rest = new ArrayList<>(OWN);
        if (o.tests()) rest.add("tests");
        for (String id : rest)
            if (!done.contains(id) && !skipped(id)) results.add(new CheckResult(id, id, List.of(), why));
        return results;
    }

    private void add(CheckResult r) {
        results.add(r);
        for (Problem p : r.problems()) {
            String text = Reports.lines(List.of(p), root).strip();
            String body = text.replaceFirst("(error|warning): ", "");
            int line = p.line() == null ? 0 : p.line();
            String msg = Log.annotating() && p.file() != null ? p.message() : body;
            if (p.severity() == Problem.Severity.ERROR) Log.error(msg, p.file(), line);
            else Log.warn(msg, p.file(), line);
            if (p.hint() != null) Log.info("  hint: " + p.hint());
        }
    }

    static Problem problem(String check, JpmException e) {
        Problem p = new Problem(
                Problem.Severity.ERROR,
                e.getMessage(),
                e.file(),
                e.line() > 0 ? e.line() : null,
                null,
                check
        );
        return e.hint() == null ? p : p.withHint(e.hint());
    }

    static int errors(List<CheckResult> rs) {
        return (int) rs.stream()
                .flatMap(r -> r.problems().stream())
                .filter(p -> p.severity() == Problem.Severity.ERROR)
                .count();
    }

    static int warnings(List<CheckResult> rs) {
        return (int) rs.stream()
                .flatMap(r -> r.problems().stream())
                .filter(p -> p.severity() == Problem.Severity.WARNING)
                .count();
    }

    Path root() {
        return root;
    }
}
