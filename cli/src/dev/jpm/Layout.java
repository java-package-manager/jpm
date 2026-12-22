package dev.jpm;

import java.nio.file.Path;
import java.util.List;

/**
 * Where a module keeps its files. The jpm layout is {@code src/} with resources in {@code src/assets/}, and
 * {@code test/} with {@code test/assets/}; {@code "layout": "maven"} uses {@code src/main/java}, {@code src/main/resources},
 * {@code src/test/java} and {@code src/test/resources}, so imported Maven and Gradle projects build in place.
 */
public record Layout(String name, String sources, String resources, String tests, String testResources) {
    public static final Layout JPM = new Layout("jpm", "src", "src/assets", "test", "test/assets");
    public static final Layout MAVEN =
            new Layout("maven", "src/main/java", "src/main/resources", "src/test/java", "src/test/resources");

    /**
     * The layout for a {@code "layout"} value: {@code jpm} (also for null), {@code maven} or {@code gradle}; null for anything else.
     */
    public static Layout named(String name) {
        if (name == null || name.equals("jpm")) return JPM;
        if (name.equals("maven") || name.equals("gradle")) return MAVEN;
        return null;
    }

    /**
     * The folder of the code that every target of a multiplatform module shares, relative to the module: the layout's
     * one, or {@code src/commonMain/kotlin} as Gradle has it in the Maven layout.
     *
     * @param kind {@code Main} or {@code Test}
     */
    public String shared(String kind) {
        if (this == MAVEN) return "src/common" + kind + "/kotlin";
        return kind.equals("Main") ? sources : tests;
    }

    /**
     * The folder of the resources that every target shares.
     */
    public Path sharedResources(Path dir, String kind) {
        if (this == MAVEN) return dir.resolve("src/common" + kind + "/resources");
        return dir.resolve(kind.equals("Main") ? resources : testResources);
    }

    /**
     * The folders of one target's own code: {@code src-js} and {@code test-js}, or {@code src/jsMain/kotlin} and
     * {@code src/jsTest/kotlin} in the Maven layout, where the JVM has a {@code java} folder next to it.
     */
    public List<Path> ownSources(Path dir, String target, String kind) {
        if (this != MAVEN) return List.of(dir.resolve((kind.equals("Main") ? sources : tests) + "-" + target));
        Path set = dir.resolve("src").resolve(target + kind);
        return target.equals("jvm")
                ? List.of(set.resolve("kotlin"), set.resolve("java"))
                : List.of(set.resolve("kotlin"));
    }

    /**
     * The folder of one target's own resources: {@code assets} in its source folder, or {@code src/jsMain/resources} in
     * the Maven layout.
     */
    public Path ownResources(Path dir, String target, String kind) {
        if (this == MAVEN) return dir.resolve("src").resolve(target + kind).resolve("resources");
        return ownSources(dir, target, kind).getFirst().resolve("assets");
    }

    /**
     * The source folder of the module in {@code dir}.
     */
    public Path sources(Path dir) {
        return dir.resolve(sources);
    }

    /**
     * The resource folder of the module in {@code dir}.
     */
    public Path resources(Path dir) {
        return dir.resolve(resources);
    }

    /**
     * The test source folder of the module in {@code dir}.
     */
    public Path tests(Path dir) {
        return dir.resolve(tests);
    }

    /**
     * The test resource folder of the module in {@code dir}.
     */
    public Path testResources(Path dir) {
        return dir.resolve(testResources);
    }
}
