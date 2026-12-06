package dev.jpm.build;

import dev.jpm.build.impl.GraalNativeImage;
import dev.jpm.build.impl.NativeExtensionCache;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Fs;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Native binaries of extensions' main classes, built with native-image when an extension is installed and kept in
 * {@code ~/.jpm/native} by extension, version (or commit), GraalVM, operating system, architecture, main class and
 * the extension's {@code "nativeArgs"} (ADR 0024). Every failure leaves the extension on the JVM: these methods never throw for a failed build.
 */
public interface NativeExtensions {
    /**
     * The folder of the cache under jpm's home, the name {@code jpm cache} shows.
     */
    String FOLDER = "native";

    /**
     * The environment variable that turns native builds of extensions off with {@code 0}.
     */
    String SWITCH = "JPM_NATIVE_EXTENSIONS";

    /**
     * The binary for {@code mainClass} of an extension: the cached one, or one built now with a GraalVM of the
     * extension's Java version (installed when missing). Empty when native builds are off ({@link #SWITCH}), or
     * when no GraalVM can be had or native-image fails: then with one warning naming the extension, and the failure
     * is remembered, so that it is not tried again for the same version, GraalVM and platform.
     *
     * @param extension the extension's id or dependency key
     * @param version   its version, or the commit of a Git extension
     * @param classpath its runtime classpath: its jar and its dependencies
     * @param mainClass the fully qualified class a {@code java:} run names
     * @param java      the extension's Java version
     * @param options   the extension's {@code "nativeArgs"}, passed to native-image as for {@code jpm build --native}
     */
    Optional<Path> build(String extension, String version, List<Path> classpath, String mainClass, JavaSpec java,
                         List<String> options);

    /**
     * Whether native builds are on: {@link #build} and {@link #find} return nothing when they are off.
     */
    boolean enabled();

    /**
     * The cached binary for {@code mainClass} of an extension on this platform, without building anything or
     * looking for a GraalVM: what a call runs. Empty when native builds are off or none was built.
     *
     * @param extension the extension's id or dependency key
     * @param version   its version, or the commit of a Git extension
     * @param mainClass the fully qualified class a {@code java:} run names
     * @param options   the extension's {@code "nativeArgs"}: a binary built with others is not found
     */
    Optional<Path> find(String extension, String version, String mainClass, List<String> options);

    /**
     * Builds with the GraalVMs of this machine into {@code ~/.jpm/native}, unless {@link #SWITCH} is {@code 0}.
     */
    static NativeExtensions standard() {
        return of(Fs.home().resolve(FOLDER), enabled(System.getenv(SWITCH)), new GraalNativeImage());
    }

    /**
     * Native builds kept in {@code root}, made by {@code image}; when not {@code enabled}, nothing is built or found.
     */
    static NativeExtensions of(Path root, boolean enabled, NativeImage image) {
        return new NativeExtensionCache(root, enabled, image);
    }

    /**
     * Whether a value of {@link #SWITCH} leaves native builds on: anything but {@code 0}, unset included.
     */
    static boolean enabled(String value) {
        return value == null || !value.strip().equals("0");
    }

    /**
     * Finds a GraalVM and runs native-image with it.
     */
    interface NativeImage {
        /**
         * The GraalVM for a Java version, installed when missing and {@code install} is set; null when none is
         * installed and {@code install} is not set.
         *
         * @throws dev.jpm.util.JpmException when no GraalVM can be had
         */
        Jdk graalvm(JavaSpec java, boolean install);

        /**
         * Builds {@code mainClass} from {@code classpath} into {@code out} ({@code .exe} appended on Windows), with
         * {@code options} as extra arguments to native-image, and returns native-image's exit code.
         */
        int run(Jdk graalvm, List<String> options, List<Path> classpath, String mainClass, Path out);
    }
}
