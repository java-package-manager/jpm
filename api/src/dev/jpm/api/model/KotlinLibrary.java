package dev.jpm.api.model;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * What a Kotlin Multiplatform module is published as.
 *
 * @param targets   the library for each target
 * @param fragments the code that several targets share, those a fragment refines before it
 * @since 0.37.0
 */
public record KotlinLibrary(List<Target> targets, List<Fragment> fragments) {
    /**
     * A module's library for one target.
     *
     * @param name         the target, such as {@code jvm} or {@code linuxX64}
     * @param konan        for a target of Kotlin/Native, its name there, such as {@code linux_x64}; otherwise null
     * @param klib         the compiled library; null for the JVM, whose library is the module's jar, and for a target without sources
     * @param sources      the source sets it is compiled from, the most shared first
     * @param dependencies what consumers need with it: the runtime dependencies of the module and of the target
     * @param bindings     for a target of Kotlin/Native, the module's bindings to C libraries, which consumers need with
     *                     {@code klib}, by the names of their {@code .def} files (since protocol 1.10; empty from an older jpm)
     * @since 0.37.0
     */
    public record Target(
            String name,
            String konan,
            Path klib,
            List<Sources> sources,
            List<Dependency> dependencies,
            Map<String, Path> bindings
    ) {
        /**
         * A target without bindings.
         *
         * @param name         the target
         * @param konan        its name in Kotlin/Native, or null
         * @param klib         the compiled library, or null
         * @param sources      the source sets it is compiled from
         * @param dependencies what consumers need with it
         * @since 0.37.0
         */
        public Target(String name, String konan, Path klib, List<Sources> sources, List<Dependency> dependencies) {
            this(name, konan, klib, sources, dependencies, Map.of());
        }
    }

    /**
     * Code that several targets share.
     *
     * @param name         the source set, such as {@code commonMain}
     * @param refines      the names of the fragments it is built on
     * @param targets      the targets that have it
     * @param klib         a folder with its declarations as a klib, which consumers compile their own shared code against; null
     *                     when it has no sources
     * @param sources      its source folders
     * @param dependencies what it needs that the fragments it refines do not name
     * @since 0.37.0
     */
    public record Fragment(
            String name,
            List<String> refines,
            List<String> targets,
            Path klib,
            List<Path> sources,
            List<Dependency> dependencies
    ) {
    }

    /**
     * A source set.
     *
     * @param name    such as {@code commonMain}
     * @param folders its folders, some of which may not exist
     * @since 0.37.0
     */
    public record Sources(String name, List<Path> folders) {
    }
}
