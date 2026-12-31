package dev.jpm.cli.impl;

import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Env;
import dev.jpm.build.Scripts;
import dev.jpm.build.TestRunner;
import dev.jpm.cli.Main;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class TestCommand extends Command {
    TestCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "test";
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(
                Group.BUILD,
                "test [filter...]",
                "Run tests on the JUnit Platform (--tag, --exclude-tag select by JUnit tag)",
                "Run tests on the JUnit Platform: a class, `Class#method` or a pattern selects tests, `--tag` and "
                        + "`--exclude-tag` select by JUnit tag;"
                        + " `--reports <dir>` writes JUnit XML reports for CI (one folder per module in a workspace); "
                        + "in a workspace, " + WorkspaceFilter.USAGE
        ));
    }

    @Override
    List<String> flags() {
        return List.of("--frozen", "--module", "--tag", "--exclude-tag", "--filter", "--reports", "--watch", "--trace");
    }

    @Override
    List<String> valueOptions() {
        return List.of("--module", "--filter", "--tag", "--exclude-tag", "--reports");
    }

    @Override
    Completer.Values completeOption(String option) {
        return option.equals("--tag") || option.equals("--exclude-tag")
                ? Completer.Values.NONE
                : super.completeOption(option);
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        return Completer.Values.NONE;
    }

    @Override
    @SuppressWarnings("BusyWait")
    int run(List<String> args) {
        boolean frozen = flag(args, "--frozen");
        boolean watch = flag(args, "--watch");
        boolean trace = flag(args, "--trace");
        String module = option(args, "--module");
        List<String> tags = new ArrayList<>();
        for (String t; (t = option(args, "--tag")) != null; ) tags.add(t);
        List<String> excludedTags = new ArrayList<>();
        for (String t; (t = option(args, "--exclude-tag")) != null; ) excludedTags.add(t);
        List<String> filters = WorkspaceFilter.options(args);
        String reports = option(args, "--reports");
        noMoreFlags(args);
        if (watch && frozen) throw new JpmException("--watch and --frozen do not go together: --frozen is for CI", 2);
        if (watch && trace) throw new JpmException("--watch and --trace do not go together: trace one run", 2);
        TestRunner.Selection selection = new TestRunner.Selection(args, tags, excludedTags, trace);
        if (!watch) return once(frozen, module, filters, reports, selection);
        String snapshot = null;
        while (true) {
            String now = Watch.snapshot(Project.find(cwd), true);
            if (!now.equals(snapshot)) {
                if (snapshot != null) Log.step("Rerunning", "files changed");
                snapshot = now;
                try {
                    int code = once(false, module, filters, reports, selection);
                    Log.info(Log.dim(
                            (code == 0 ? "tests passed" : "tests failed") + "; watching for changes (Ctrl+C to stop)"
                    ));
                } catch (JpmException e) {
                    Main.report(e);
                    Log.info(Log.dim("waiting for changes (Ctrl+C to stop)"));
                }
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                return 130;
            }
        }
    }

    private int once(
            boolean frozen,
            String module,
            List<String> filters,
            String reports,
            TestRunner.Selection selection
    ) {
        List<String> args = selection.filters();
        Ctx c = open(frozen);
        Builder b = c.builder(Env.Mode.DEVELOPMENT);
        List<Project.Module> mods = targets(c.project(), module != null ? List.of(module) : List.of(), filters);
        int worst = 0;
        List<String> failed = new ArrayList<>();
        boolean matched = false;
        Function<Project.Module, Path> dirs = m -> reports == null
                ? null
                : mods.size() == 1 ? cwd.resolve(reports) : cwd.resolve(reports).resolve(m.name());
        try (Log.Progress progress = Log.progress("Testing", "modules", mods.size())) {
            int jobs = selection.trace() ? 1 : TestRunner.jobs(c.project().root, System.getenv("JPM_TEST_JOBS"));
            Map<Project.Module, Integer> codes = new HashMap<>();
            int tested = 0;
            for (int i = 0; i < mods.size(); i++) {
                Project.Module m = mods.get(i);
                progress.item(m.name());
                Builder mb = b.forModule(m);
                Scripts.hooks(mb, m, m.manifest, "pre", "test", null, Env.Mode.DEVELOPMENT);
                if (i >= tested) {
                    tested = Scripts.untilHook(mods, i, "test", null);
                    codes.putAll(jvmTests(b, mods.subList(i, tested), selection, dirs, jobs));
                }
                Path dir = dirs.apply(m);
                List<String> notRun = new ArrayList<>();
                int code = codes.getOrDefault(m, TestRunner.NO_MATCH);
                code = TargetSupport.combine(code, TargetSupport.test(mb, m, selection, dir, notRun));
                if (mods.size() == 1 && code == TestRunner.NO_MATCH && !notRun.isEmpty())
                    throw new JpmException(String.join("\n", notRun));
                notRun.forEach(Log::warn);
                if (code == TestRunner.NO_MATCH) {
                    if (args.isEmpty() && notRun.isEmpty() && selection.tags().isEmpty())
                        Log.info(m.name() + ": no tests");
                    progress.advance();
                    continue;
                }
                if (selection.trace()) {
                    Log.step(
                            "Traced",
                            m.name()
                                    + ": what the tests use merged into " + m.dir.relativize(Builder.nativeConfigDir(m))
                                    + "; `jpm build --native` uses it"
                    );
                }
                matched = true;
                if (code != 0) {
                    worst = code;
                    failed.add(m.name());
                } else Scripts.hooks(mb, m, m.manifest, "post", "test", null, Env.Mode.DEVELOPMENT);
                progress.advance();
            }
        }
        if (mods.size() > 1 && !failed.isEmpty()) {
            Log.info("Tests failed in " + String.join(", ", failed) + ". Run them again with `jpm test "
                    + (failed.size() == 1
                            ? "--module " + failed.getFirst()
                            : "--filter " + String.join(" --filter ", failed)) + "`.");
        }
        recommendCleaning(c.project(), c.graph());
        if (!matched && !args.isEmpty()) {
            throw new JpmException("No test class " + String.join(", ", args)
                    + " in " + (mods.size() == 1 ? mods.getFirst().name() : "any module"))
                    .withHint("name a class of the module's tests, such as com.example.FooTest, or a pattern such as "
                            + "'com.example.*'");
        }
        if (worst == 0) AfterRuns.run(cwd, c.project(), c.graph(), "test", null);
        return worst;
    }

    private static Map<Project.Module, Integer> jvmTests(
            Builder b,
            List<Project.Module> modules,
            TestRunner.Selection selection,
            Function<Project.Module, Path> reports,
            int jobs
    ) {
        b.compileMain(modules.stream().filter(Builder::hasTests).toList());
        List<Project.Module> jvm = modules.stream().filter(m -> m.manifest.jvm()).toList();
        List<Integer> codes = TestRunner.run(
                jvm.stream()
                        .map(m -> TestRunner.prepare(b.forModule(m), m, selection, reports.apply(m)))
                        .toList(),
                jobs
        );
        Map<Project.Module, Integer> out = new HashMap<>();
        for (int i = 0; i < jvm.size(); i++) out.put(jvm.get(i), codes.get(i));
        return out;
    }
}
