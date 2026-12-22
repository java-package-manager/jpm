package dev.jpm.build.impl;

import dev.jpm.Manifest;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class Fragments {
    static final String MULTIPLATFORM = "-Xmulti-platform";
    private static final String COMMON = "common";

    private Fragments() {}

    public static Manifest.Kotlin ofMain(Manifest m, Path dir, String target, List<Path> roots) {
        return of(m, target, roots, m.layout.ownSources(dir, target, "Main"), m.resourceDirs(dir, target));
    }

    public static Manifest.Kotlin ofTests(Manifest m, Path dir, String target, List<Path> roots) {
        return of(m, target, roots, m.layout.ownSources(dir, target, "Test"), m.testResourceDirs(dir));
    }

    private static Manifest.Kotlin of(
            Manifest m, String target, List<Path> roots, List<Path> own, List<Path> excludes) {
        Manifest.KotlinTarget t = m.targets.get(target);
        if (t == null) return m.kotlin;
        List<String> args = new ArrayList<>(m.kotlin.args()), fragments = new ArrayList<>();
        args.addAll(t.args());
        for (Path file : KotlinCompiler.sources(roots, excludes)) {
            if (file.toString().contains(",")) {
                throw new JpmException(
                        "Kotlin cannot compile " + file + " for more than one target: it has a comma in its path")
                        .withHint("rename the file or the folder");
            }
            fragments.add((own.stream().anyMatch(file::startsWith) ? target : COMMON) + ":" + file);
        }
        if (!fragments.isEmpty()) {
            args.add(MULTIPLATFORM);
            args.add("-Xfragments=" + COMMON + "," + target);
            args.add("-Xfragment-refines=" + target + ":" + COMMON);
            args.add("-Xfragment-sources=" + String.join(",", fragments));
        }
        return new Manifest.Kotlin(m.kotlin.version(), m.kotlin.plugins(), args);
    }
}
