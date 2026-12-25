package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.build.Builder;
import dev.jpm.build.TestRunner;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class TargetSupport {
    private static final String MAVEN_PUBLISH = "java-package-manager/maven-publish";

    private TargetSupport() {}

    static String others(Project.Module m) {
        return String.join(" and ", m.manifest.otherTargets().stream().map(Manifest.KotlinTarget::name).toList());
    }

    static void requireJvm(Project.Module m, String command) {
        if (m.manifest.jvm()) return;
        throw new JpmException(
                "`jpm " + command + "` runs programs on the JVM, but " + m.name() + " is only built for " + others(m))
                .withHint(hint(m));
    }

    private static String hint(Project.Module m) {
        Manifest.KotlinTarget t = m.manifest.otherTargets().getFirst();
        String program = "dist/" + m.manifest.artifactName + "-" + t.name() + "/" + m.manifest.artifactName;
        if (!Manifest.KotlinTarget.isNative(t.name()))
            return "run `jpm build`, then `node " + program + ".mjs`"
                    + (t.name().equals(Manifest.KotlinTarget.WASM_WASI) ? "" : ", or load that file in a web page");
        if (t.main() == null) return "it is a library there; kotlin.targets." + t.name() + ".main makes it a program";
        return "run `jpm build`, then `" + program + "`";
    }

    static void requireJvmOutput(Project.Module m, String option) {
        if (m.manifest.jvm()) return;
        throw new JpmException(
                "`jpm build " + option + "` packages JVM programs, but " + m.name() + " is only built for " + others(m))
                .withHint("`jpm build` alone builds it into dist/");
    }

    static int test(Builder b, Project.Module m, TestRunner.Selection selection, Path reports, List<String> notRun) {
        if (reports != null && !m.manifest.jvm()) Fs.deleteTree(reports);
        int code = TestRunner.NO_MATCH;
        if (!selection.tags().isEmpty() || selection.trace()) return code;
        for (Manifest.KotlinTarget t : m.manifest.otherTargets()) {
            if (!ResolveInputs.hasTests(m, t.name())) continue;
            String reason = TestRunner.cannotRun(t.name());
            if (reason != null) {
                notRun.add(m.name() + "'s tests were not run for " + t.name() + ": " + reason);
                continue;
            }
            int now = TestRunner.run(m, t.name(), b.targetTests(m, t.name()), selection, reports);
            if (now > 0 || code == TestRunner.NO_MATCH) code = now;
        }
        return code;
    }

    static int combine(int jvm, int others) {
        if (jvm == TestRunner.NO_MATCH) return others;
        return jvm != 0 || others == TestRunner.NO_MATCH ? jvm : others;
    }

    static void requirePublishable(Project project, List<ExtensionSet.Action> actions, List<String> args) {
        if (project == null || actions.stream().noneMatch(a -> a.extension().id().equals(MAVEN_PUBLISH))) return;
        List<String> named = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("--help") || a.equals("-h")) return;
            if ((a.equals("--module") || a.equals("-m")) && i + 1 < args.size()) named.add(args.get(i + 1));
            else if (a.startsWith("--module=")) named.add(a.substring("--module=".length()));
        }
        for (Project.Module m : project.modules) {
            if (m.manifest.group == null
                    || m.manifest.otherTargets().isEmpty()
                    || !named.isEmpty() && !named.contains(m.name()))
                continue;
            throw JpmException.at(
                    m.manifest.file,
                    m.manifest.otherTargets().getFirst().line(),
                    "jpm cannot publish " + m.name()
                            + " to a Maven repository yet: only a module's JVM jar can be published, and it is built "
                            + "for " + others(m) + (m.manifest.jvm() ? " too" : ""))
                    .withHint(
                            project.modules.size() == 1
                                    ? "a library for more than one target needs a publication for each of them"
                                    : "publish the other modules by name, with --module <name>");
        }
    }
}
