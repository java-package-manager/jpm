package dev.jpm.lsp;

import dev.jpm.Manifest;
import dev.jpm.lsp.impl.Server;
import dev.jpm.resolve.InstalledExtension;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * jpm's language server ({@code jpm lsp}): it serves {@code project.jsonc} itself and passes other files on to the
 * language servers of the installed extensions, each a process of its own that speaks LSP too.
 */
public final class LanguageServer {
    private LanguageServer() {
    }

    /**
     * What the server needs of the jpm it runs in.
     *
     * @param version   jpm's version
     * @param schema    gives the JSON Schema of {@code project.jsonc}
     * @param providers gives the extensions' language servers for a folder, the project's extensions first
     * @param java      describes the project around a folder to Eclipse's Java language server
     */
    public record Host(
            String version,
            Supplier<String> schema,
            Function<Path, List<Provider>> providers,
            JavaProjects java
    ) {
    }

    /**
     * Writes the files Eclipse's Java language server reads, for editors that ask for it when they connect
     * ({@code "eclipseFiles": true} in their {@code initializationOptions}).
     */
    @FunctionalInterface
    public interface JavaProjects {
        /**
         * Brings the files up to date. It is called on one thread, and may wait and fail.
         *
         * @param folder  the editor's folder
         * @param sources whether to download the dependencies' sources too
         * @return true when there are modules that had no files before
         */
        boolean write(Path folder, boolean sources);

        /**
         * Compiles the modules with Kotlin, Groovy or Scala sources, whose classes Eclipse's Java language server cannot
         * compile itself. It is called on the same thread as {@link #write}.
         *
         * @param folder the editor's folder
         * @return the folders whose classes changed
         */
        default List<Path> compile(Path folder) {
            return List.of();
        }
    }

    /**
     * An extension's language server.
     *
     * @param id     the extension's id
     * @param root   the folder it runs in; it gets the files below it
     * @param lsp    what it declares
     * @param launch how to start it; called each time it is started, on a thread that may wait
     */
    public record Provider(
            String id,
            Path root,
            Manifest.ExtensionLsp lsp,
            Supplier<InstalledExtension.Launch> launch
    ) {
    }

    /**
     * How long the server waits for others.
     *
     * @param load     for the extensions' manifests, when the editor connects
     * @param start    for an extension to answer {@code initialize}, once its process runs
     * @param request  for an extension to answer any other request
     * @param restarts how often an extension that ends unexpectedly is started again
     */
    public record Limits(Duration load, Duration start, Duration request, int restarts) {
        /**
         * What {@code jpm lsp} uses.
         */
        public static Limits standard() {
            return new Limits(Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofSeconds(15), 3);
        }
    }

    /**
     * Serves one editor until it says {@code exit}, closes {@code in} or ends.
     *
     * @param cwd the folder to serve when the editor names none
     * @return the exit code: 0 after {@code shutdown}, otherwise 1
     */
    public static int run(InputStream in, OutputStream out, Path cwd, Host host, Limits limits) {
        return new Server(in, out, cwd, host, limits).run();
    }
}
