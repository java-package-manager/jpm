package dev.jpm.cli.impl;

import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Env;
import dev.jpm.build.Scripts;
import dev.jpm.util.Fs;

import java.nio.file.Path;
import java.util.List;

final class BuildCommand extends Command {
    BuildCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "build";
    }

    @Override
    List<Usage> usages() {
        return List.of(
                new Usage(
                        Group.BUILD,
                        "build",
                        "Compile and package into dist/ (--release, --profile <name>, --filter <pattern>)",
                        "Build into `dist/` (`--release`, `--profile <name>`); in a workspace, every module, the one "
                                + "you are in, or the"
                                + " modules named; " + WorkspaceFilter.USAGE
                ),
                new Usage(
                        Group.TOOLCHAIN,
                        "build --bundle",
                        "Also build a runnable jar-in-jar bundle with isolated modules",
                        "Also build `dist/<name>-<version>-bundle.jar` with the runtime dependencies: a runnable "
                                + "jar-in-jar with isolated modules for a module with a `main`, one flat jar (like a "
                                + "shadow jar) for one without, such as a Paper or Velocity plugin; `--flat` makes it "
                                + "flat either way. `\"package\": \"bundle\"` makes it the default"
                ),
                new Usage(
                        Group.TOOLCHAIN,
                        "build --native",
                        "Also build a native executable with GraalVM",
                        "Also build a native executable of `main` with GraalVM into `dist/`"
                )
        );
    }

    @Override
    List<String> flags() {
        return List.of("--release", "--native", "--bundle", "--flat", "--frozen", "--profile", "--filter");
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        return Completer.modules(cwd);
    }

    @Override
    int run(List<String> args) {
        boolean release = flag(args, "--release");
        boolean nativeImage = flag(args, "--native");
        boolean bundleFlag = flag(args, "--bundle");
        boolean flat = flag(args, "--flat");
        boolean frozen = flag(args, "--frozen");
        String profile = option(args, "--profile");
        if (release && profile == null) profile = "release";
        List<String> filters = WorkspaceFilter.options(args);
        noMoreFlags(args);
        Ctx c = open(frozen);
        Builder b = c.builder(Env.Mode.PRODUCTION);
        List<Project.Module> mods = targets(c.project(), args, filters);
        boolean all = mods.size() == c.project().modules.size() && c.project().root.isWorkspaceRoot();
        Project.Module rootMod = c.project().rootModule();
        if (all) Scripts.hooks(b, rootMod, c.project().root, "pre", "build", profile, Env.Mode.PRODUCTION);
        List<String> before = mods.stream().map(b::jarKey).toList();
        boolean only = !nativeImage
                && !bundleFlag
                && !flat
                && mods.stream().noneMatch(m -> m.manifest.packaging.equals("bundle"));
        try (Log.Progress progress = Log.progress("Building", "modules", mods.size())) {
            int compiled = 0;
            for (int i = 0; i < mods.size(); i++) {
                Project.Module m = mods.get(i);
                progress.item(m.name());
                Builder mb = b.forModule(m);
                boolean jvm = m.manifest.jvm();
                if (mods.size() == 1 && (bundleFlag || flat || nativeImage))
                    TargetSupport.requireJvmOutput(m, nativeImage ? "--native" : flat ? "--flat" : "--bundle");
                Scripts.hooks(mb, m, m.manifest, "pre", "build", profile, Env.Mode.PRODUCTION);
                if (i >= compiled) {
                    compiled = Scripts.untilHook(mods, i, "build", profile);
                    b.compileMain(mods.subList(i, compiled));
                }
                if (jvm) mb.jar(m);
                if (jvm && (bundleFlag || flat || m.manifest.packaging.equals("bundle"))) {
                    if (flat || m.manifest.mains.isEmpty()) mb.flatBundle(m);
                    else mb.bundle(m);
                }
                if (jvm && nativeImage) {
                    if (!m.manifest.mains.isEmpty()) mb.nativeImage(m, null);
                    else if (mods.size() == 1) throw m.manifest.noMain("so there is nothing to build natively");
                }
                mb.buildTargets(m, frozen);
                Scripts.hooks(mb, m, m.manifest, "post", "build", profile, Env.Mode.PRODUCTION);
                progress.advance();
            }
        }
        if (all) Scripts.hooks(b, rootMod, c.project().root, "post", "build", profile, Env.Mode.PRODUCTION);
        if (only
                && !before.isEmpty()
                && !before.contains(null)
                && before.equals(mods.stream().map(b::jarKey).toList()))
            Log.step(
                    "Unchanged",
                    mods.size() == 1
                            ? Fs.slash(mods.getFirst().dir.relativize(b.jarPath(mods.getFirst())))
                            : mods.size() + " jars"
            );
        recommendCleaning(c.project(), c.graph());
        AfterRuns.run(cwd, c.project(), c.graph(), "build", profile);
        return 0;
    }
}
