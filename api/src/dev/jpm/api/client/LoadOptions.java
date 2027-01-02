package dev.jpm.api.client;

/**
 * Options for {@link JpmClient#load}.
 *
 * @param frozen  fail instead of writing {@code project.lock} when it is out of date
 * @param sources download the sources jars of Maven dependencies
 * @param compile compile the modules that a named module is compiled with, for clients that read their classes; a jpm with
 *                protocol 1.9 or older always does
 * @since 0.12.0
 */
public record LoadOptions(boolean frozen, boolean sources, boolean compile) {
    /**
     * Loading that compiles what a named module is compiled with.
     *
     * @param frozen  fail instead of writing {@code project.lock} when it is out of date
     * @param sources download the sources jars of Maven dependencies
     * @since 0.12.0
     */
    public LoadOptions(boolean frozen, boolean sources) {
        this(frozen, sources, true);
    }

    /**
     * Loading as {@code jpm install} does, without downloading sources.
     *
     * @return the options
     * @since 0.12.0
     */
    public static LoadOptions defaults() {
        return new LoadOptions(false, false);
    }

    /**
     * Loading with the sources jars.
     *
     * @return the options
     * @since 0.12.0
     */
    public static LoadOptions withSources() {
        return new LoadOptions(false, true);
    }

    /**
     * Loading with the sources jars and without compiling, for an IDE, which compiles the modules itself.
     *
     * @return the options
     * @since 0.42.0
     */
    public static LoadOptions forEditor() {
        return new LoadOptions(false, true, false);
    }
}
