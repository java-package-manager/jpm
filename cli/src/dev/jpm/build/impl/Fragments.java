package dev.jpm.build.impl;

import dev.jpm.Manifest;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class Fragments {
    static final String MULTIPLATFORM = "-Xmulti-platform";
    private static final String COMMON = "common";

    private Fragments() {
    }

    public static Manifest.Kotlin ofMain(Manifest m, Path dir, String target, List<Path> roots) {
        return of(m, target, roots, dir, "Main", m.resourceDirs(dir, target));
    }

    public static Manifest.Kotlin ofTests(Manifest m, Path dir, String target, List<Path> roots) {
        return of(m, target, roots, dir, "Test", m.testResourceDirs(dir, target));
    }

    private static Manifest.Kotlin of(
            Manifest m,
            String target,
            List<Path> roots,
            Path dir,
            String kind,
            List<Path> excludes
    ) {
        Manifest.KotlinTarget t = m.targets.get(target);
        if (t == null) return m.kotlin;
        List<String> args = new ArrayList<>(m.kotlin.args()), fragments = new ArrayList<>();
        args.addAll(t.args());
        String family = Manifest.KotlinTarget.family(target);
        List<String> own = family == null ? List.of(target) : List.of(family, target);
        for (Path file : KotlinCompiler.sources(roots, excludes)) {
            if (file.toString().contains(",")) {
                throw new JpmException(
                        "Kotlin cannot compile " + file + " for more than one target: it has a comma in its path"
                )
                        .withHint("rename the file or the folder");
            }
            String fragment = COMMON;
            for (String f : own)
                if (m.layout.ownSources(dir, f, kind).stream().anyMatch(file::startsWith)) fragment = f;
            fragments.add(fragment + ":" + file);
        }
        if (!fragments.isEmpty()) {
            args.add(MULTIPLATFORM);
            List<String> refines = new ArrayList<>();
            for (int i = 0; i < own.size(); i++) refines.add(own.get(i) + ":" + (i == 0 ? COMMON : own.get(i - 1)));
            args.add("-Xfragments=" + COMMON + "," + String.join(",", own));
            args.add("-Xfragment-refines=" + String.join(",", refines));
            args.add("-Xfragment-sources=" + String.join(",", fragments));
        }
        return new Manifest.Kotlin(m.kotlin.version(), m.kotlin.plugins(), args);
    }
}
