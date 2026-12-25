package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.build.Builder;
import dev.jpm.build.TestRunner;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class TargetSupport {
    private static final String MAVEN_PUBLISH = "java-package-manager/maven-publish";
    private static final Version PUBLISHES_TARGETS = Version.of("0.10.0");

    private TargetSupport() {
    }

    static String others(Project.Module m) {
        return String.join(" and ", m.manifest.otherTargets().stream().map(Manifest.KotlinTarget::name).toList());
    }

    static void requireJvm(Project.Module m, String command) {
        if (m.manifest.jvm()) return;
        throw new JpmException(
                "`jpm " + command + "` runs programs on the JVM, but " + m.name() + " is only built for " + others(m)
        )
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
                "`jpm build " + option + "` packages JVM programs, but " + m.name() + " is only built for " + others(m)
        )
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
        String old = actions.stream()
                .filter(a -> a.extension().id().equals(MAVEN_PUBLISH))
                .map(a -> a.extension().pkg().version)
                .filter(v -> Version.of(v).compareTo(PUBLISHES_TARGETS) < 0)
                .findFirst()
                .orElse(null);
        if (project == null || old == null) return;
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
                    "maven-publish " + old + " cannot publish " + m.name()
                            + ": it publishes only a module's JVM jar, and this one is built for " + others(m)
                            + (m.manifest.jvm() ? " too" : "")
            )
                    .withHint("maven-publish 0.10 publishes every target: `jpm update --latest github:" + MAVEN_PUBLISH
                            + "`");
        }
    }
}
