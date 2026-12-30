package dev.jpm.build;

import dev.jpm.Manifest;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * What a Kotlin Multiplatform module is made of when it is published as a library.
 *
 * @param targets   what is compiled for each target
 * @param fragments the code that several targets share, those a fragment refines before it
 */
public record KotlinLibrary(List<Target> targets, List<Fragment> fragments) {
    /**
     * A module's code for one target.
     *
     * @param name         the target, such as {@code linuxX64}
     * @param klib         its compiled library; null for the JVM, whose library is the module's jar, and for a target without sources
     * @param bindings     its bindings to C libraries, which consumers need too, by the name of their definition
     * @param sources      the source sets it is compiled from, the most shared first
     * @param dependencies what consumers need with it
     */
    public record Target(
            String name,
            Path klib,
            Map<String, Path> bindings,
            List<Sources> sources,
            List<Manifest.Dependency> dependencies
    ) {
    }

    /**
     * Code that several targets share.
     *
     * @param name         the source set, such as {@code commonMain}
     * @param refines      the names of the fragments it is built on
     * @param targets      the targets that have it
     * @param klib         a folder with its declarations, which consumers compile their own shared code against; null when it
     *                     has no sources
     * @param sources      its source folders
     * @param dependencies what it needs that the fragments it refines do not name
     */
    public record Fragment(
            String name,
            List<String> refines,
            List<String> targets,
            Path klib,
            List<Path> sources,
            List<Manifest.Dependency> dependencies
    ) {
    }

    /**
     * The folders of a source set.
     */
    public record Sources(String name, List<Path> folders) {
    }
}
