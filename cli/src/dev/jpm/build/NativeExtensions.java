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
 * Native binaries of extensions' main classes, downloaded from the extension's release (ADR 0028) or built with
 * native-image when an extension is installed, and kept in {@code ~/.jpm/native} by extension and version (or commit),
 * then by the downloaded binary's SHA-256, or by GraalVM, operating system, architecture, main class and the
 * extension's {@code "nativeArgs"} (ADR 0024). Every failure leaves the extension on the JVM: these methods never throw
 * for a failed build or download, only for a download that does not match its release's {@code SHA256SUMS}.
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
     * The environment variable that turns downloads of extensions' binaries from their releases off with {@code 0}:
     * they are built from source then, as without a release binary, and {@link #program} fails.
     */
    String DOWNLOADS = "JPM_EXTENSION_BINARIES";

    /**
     * A binary an extension's release may publish for one of its classes on this platform.
     *
     * @param url   where the release's assets are, such as
     *              {@code https://github.com/<owner>/<repo>/releases/download/<tag>}
     * @param asset the binary's name among them, such as {@code jpm-format-linux-x64}
     */
    record Release(String url, String asset) {
    }

    /**
     * The binary for {@code mainClass} from the extension's release: the one downloaded before for this version, or
     * one downloaded now and checked against the release's {@code SHA256SUMS}. Empty when native builds or downloads
     * are off ({@link #SWITCH}, {@link #DOWNLOADS}), when jpm is offline and none was downloaded, when the release
     * has no {@code SHA256SUMS} or it lists no such asset, and when the download fails (with a warning): then the
     * class is built from source as before.
     *
     * @param extension the extension's id
     * @param version   its version, or the commit of a Git extension
     * @param mainClass the fully qualified class a {@code java:} run names
     * @param release   where the release's binary for the class is
     * @throws dev.jpm.util.JpmException when the downloaded binary does not match the release's {@code SHA256SUMS}:
     *                                   it is deleted, never run, and nothing is built in its place
     */
    Optional<Path> download(String extension, String version, String mainClass, Release release);

    /**
     * The program a {@code release:<asset>} run names (ADR 0035): the one downloaded before for this version, or one
     * downloaded now and checked against the release's {@code SHA256SUMS}. Nothing can take its place, so it fails when
     * there is none. {@link #SWITCH} does not apply, since there is no JVM to run it on instead.
     *
     * @param extension the extension's id
     * @param version   the commit of the extension
     * @param release   where the program is; null when the extension has no release
     * @throws dev.jpm.util.JpmException when it cannot be had, saying why; its cause is a
     *                                   {@link dev.jpm.util.Releases.ChecksumMismatch} when it did not match, and it
     *                                   is deleted then
     */
    Path program(String extension, String version, Release release);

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
    Optional<Path> build(
            String extension,
            String version,
            List<Path> classpath,
            String mainClass,
            JavaSpec java,
            List<String> options
    );

    /**
     * Whether native builds are on: {@link #build} and {@link #find} return nothing when they are off.
     */
    boolean enabled();

    /**
     * The cached binary for {@code mainClass} of an extension on this platform, without building or downloading
     * anything or looking for a GraalVM: what a call runs. A binary downloaded from the extension's release wins over
     * one built, unless downloads are off. Empty when native builds are off or none was built or downloaded.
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
        return of(
                Fs.home().resolve(FOLDER),
                enabled(System.getenv(SWITCH)),
                enabled(System.getenv(DOWNLOADS)),
                new GraalNativeImage()
        );
    }

    /**
     * Native builds kept in {@code root}, made by {@code image}, with downloads from releases; when not
     * {@code enabled}, nothing is built, downloaded or found.
     */
    static NativeExtensions of(Path root, boolean enabled, NativeImage image) {
        return of(root, enabled, true, image);
    }

    /**
     * Native builds kept in {@code root}, made by {@code image}; when not {@code enabled}, nothing is built,
     * downloaded or found, and without {@code downloads} nothing is downloaded and no downloaded binary is found.
     */
    static NativeExtensions of(Path root, boolean enabled, boolean downloads, NativeImage image) {
        return new NativeExtensionCache(root, enabled, downloads, image);
    }

    /**
     * Whether a value of {@link #SWITCH} or {@link #DOWNLOADS} leaves them on: anything but {@code 0}, unset included.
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
