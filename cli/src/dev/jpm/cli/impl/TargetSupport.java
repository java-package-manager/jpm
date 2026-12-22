package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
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
        String program = "dist/" + m.manifest.artifactName + "-js/" + m.manifest.artifactName + ".mjs";
        throw new JpmException(
                "`jpm " + command + "` runs programs on the JVM, but " + m.name() + " is only built for " + others(m))
                .withHint("run `jpm build`, then `node " + program + "`, or load that file in a web page");
    }

    static void requireJvmOutput(Project.Module m, String option) {
        if (m.manifest.jvm()) return;
        throw new JpmException(
                "`jpm build " + option + "` packages JVM programs, but " + m.name() + " is only built for " + others(m))
                .withHint("`jpm build` alone builds it into dist/");
    }

    static boolean untestable(Project.Module m, boolean alone) {
        if (m.manifest.jvm()) return false;
        String tests = tests(m);
        if (tests == null) return false;
        String message = m.name() + " has tests in " + tests + ", but jpm cannot run tests on " + others(m) + " yet";
        if (!alone) {
            Log.warn(message + ", so they were not run");
            return true;
        }
        throw new JpmException(message).withHint("with \"jvm\": {} in kotlin.targets, the tests in "
                + m.manifest.layout.shared("Test") + " run on the JVM");
    }

    static void warnAboutTests(Project.Module m) {
        String skipped = skippedTests(m);
        if (skipped != null) Log.warn(skipped);
    }

    static String skippedTests(Project.Module m) {
        if (!m.manifest.jvm() || m.manifest.otherTargets().isEmpty()) return null;
        for (Manifest.KotlinTarget t : m.manifest.otherTargets()) {
            for (Path own : m.manifest.layout.ownSources(m.dir, t.name(), "Test")) {
                if (!Fs.files(own, ".kt").isEmpty())
                    return "the tests in " + Fs.slash(m.dir.relativize(own))
                            + " were not run: jpm cannot run tests on " + t.name() + " yet";
            }
        }
        return Fs.files(m.dir.resolve(m.manifest.layout.shared("Test")), ".kt").isEmpty()
                ? null
                : m.name() + "'s tests ran on the JVM only: jpm cannot run them on " + others(m) + " yet";
    }

    private static String tests(Project.Module m) {
        for (Manifest.KotlinTarget t : m.manifest.otherTargets()) {
            for (Path dir : m.manifest.testSourceDirs(m.dir, t.name()))
                if (!Fs.files(dir, ".kt").isEmpty()) return Fs.slash(m.dir.relativize(dir));
        }
        return null;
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
