package dev.jpm.api.model;

import java.nio.file.Path;
import java.util.List;

/**
 * A module's folders.
 *
 * @param sources          source folders
 * @param resources        resource folders
 * @param tests            test source folders
 * @param testResources    test resource folders
 * @param generatedSources folders of generated sources, such as the defines class; they may not exist yet
 * @param exclude          folders an IDE should not index ({@code .cache}, {@code dist})
 * @param otherClasses     folders jpm compiles the module's Kotlin, Groovy and Scala sources into, without the classes of
 *                         its Java sources; empty for a module of Java alone (since protocol 1.10; empty from an older jpm).
 *                         They do not exist until the module is built
 * @param otherTestClasses the same for its tests
 * @since 0.12.0
 */
public record Folders(
        List<Path> sources,
        List<Path> resources,
        List<Path> tests,
        List<Path> testResources,
        List<Path> generatedSources,
        List<Path> exclude,
        List<Path> otherClasses,
        List<Path> otherTestClasses
) {
    /**
     * The folders of a module of Java alone.
     *
     * @param sources          source folders
     * @param resources        resource folders
     * @param tests            test source folders
     * @param testResources    test resource folders
     * @param generatedSources folders of generated sources
     * @param exclude          folders an IDE should not index
     * @since 0.12.0
     */
    public Folders(
            List<Path> sources,
            List<Path> resources,
            List<Path> tests,
            List<Path> testResources,
            List<Path> generatedSources,
            List<Path> exclude
    ) {
        this(sources, resources, tests, testResources, generatedSources, exclude, List.of(), List.of());
    }
}
