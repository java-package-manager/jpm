package dev.jpm.api.model;

import java.nio.file.Path;
import java.util.List;

/**
 * How a named module is compiled: its dependencies split into module path and class path.
 *
 * @param name       the module's name, from {@code module-info.java}
 * @param modulePath the module path
 * @param classPath  the class path
 * @param options    the javac options for both, as jpm compiles the module with them
 * @param automatic  the names of the jars on the module path that have no {@code module-info.class}; they read the
 *                   class path too (since protocol 1.9; empty from an older jpm)
 * @since 0.12.0
 */
public record ModuleSplit(
        String name,
        List<Path> modulePath,
        List<Path> classPath,
        List<String> options,
        List<String> automatic
) {
    /**
     * A split as protocol 1.8 and older describe it, without {@code automatic}.
     *
     * @param name       the module's name
     * @param modulePath the module path
     * @param classPath  the class path
     * @param options    the javac options for both
     * @since 0.12.0
     */
    public ModuleSplit(String name, List<Path> modulePath, List<Path> classPath, List<String> options) {
        this(name, modulePath, classPath, options, List.of());
    }
}
