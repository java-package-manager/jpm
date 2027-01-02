package dev.jpm.api.model;

import java.util.List;

/**
 * An extension, as its manifest describes it ({@code "extension"} in its project.jsonc): what {@code extensions/list}
 * returns, without running it.
 *
 * @param id          its unique id, such as {@code java-package-manager/maven-publish}
 * @param key         its dependency key, such as {@code github:java-package-manager/maven-publish}
 * @param version     the installed or locked version, or null
 * @param source      {@code project} (declared in the root project.jsonc) or {@code global} ({@code jpm add -g})
 * @param description what it does, or null
 * @param commands    its commands
 * @param after       the built-in commands it runs after, as hooks name them ({@code test}, {@code build:release})
 * @param checks      the checks it adds to {@code jpm check}
 * @param settings    the settings file it reads and that file's JSON Schema, or null when it declares none (since
 *                    protocol 1.5)
 * @since 0.12.0
 */
public record Extension(
        String id,
        String key,
        String version,
        String source,
        String description,
        List<Command> commands,
        List<String> after,
        List<Check> checks,
        Settings settings
) {
    /**
     * An extension without settings, as protocol 1.4 described it.
     *
     * @param id          its unique id
     * @param key         its dependency key
     * @param version     the installed or locked version, or null
     * @param source      {@code project} or {@code global}
     * @param description what it does, or null
     * @param commands    its commands
     * @param after       the built-in commands it runs after
     * @param checks      the checks it adds to {@code jpm check}
     * @since 0.23.0
     */
    public Extension(
            String id,
            String key,
            String version,
            String source,
            String description,
            List<Command> commands,
            List<String> after,
            List<Check> checks
    ) {
        this(id, key, version, source, description, commands, after, checks, null);
    }

    /**
     * The settings file an extension reads in a project or module folder, and its JSON Schema (since protocol 1.5):
     * an editor maps every file named {@code file} in the project's folders to {@code schema}, without a
     * {@code "$schema"} line in the file.
     *
     * @param file   the file's name, such as {@code jpm-format.jsonc}; never a path
     * @param schema the schema: an absolute path of a file in the installed extension, or an {@code https://} URL
     * @since 0.26.0
     */
    public record Settings(String file, String schema) {
        /**
         * Whether {@code schema} is an {@code https://} URL rather than a local file.
         *
         * @return true for a URL
         * @since 0.26.0
         */
        public boolean schemaIsUrl() {
            return schema.startsWith("https://");
        }
    }

    /**
     * A command an extension adds.
     *
     * @param name        what follows {@code jpm}: {@code maven-publish}, or {@code format check} for a subcommand
     * @param description what it does, or null
     * @param aliases     other names it runs under, which other extensions may share ({@code publish})
     * @param arguments   its arguments without a flag, in order
     * @param options     its options
     * @param requires    built-in commands that run before it, such as {@code build --bundle}
     * @param parallel    whether it may run at the same time as other actions on an alias
     * @since 0.12.0
     */
    public record Command(
            String name,
            String description,
            List<String> aliases,
            List<Argument> arguments,
            List<Option> options,
            List<String> requires,
            boolean parallel
    ) {
    }

    /**
     * An argument of a command, without a flag.
     *
     * @param name        its name in help
     * @param argument    its kind: {@code module}, {@code file}, {@code dir} or another word; or null
     * @param description what it is, or null
     * @param repeatable  whether it may be given more than once
     * @param required    whether it must be given
     * @since 0.23.0
     */
    public record Argument(String name, String argument, String description, boolean repeatable, boolean required) {
    }

    /**
     * An option of a command.
     *
     * @param name        such as {@code --dry-run}
     * @param argument    the kind of its value ({@code module}, {@code file}, {@code dir} or another word), or null for a flag
     * @param repeatable  whether it may be given more than once
     * @param description what it does, or null
     * @param shortName   its short form, such as {@code -m}, or null (since protocol 1.4); jpm passes the long form on
     * @since 0.12.0
     */
    public record Option(String name, String argument, boolean repeatable, String description, String shortName) {
        /**
         * An option without a short form, as protocol 1.3 described it.
         *
         * @param name        such as {@code --dry-run}
         * @param argument    the kind of its value, or null for a flag
         * @param repeatable  whether it may be given more than once
         * @param description what it does, or null
         * @since 0.23.0
         */
        public Option(String name, String argument, boolean repeatable, String description) {
            this(name, argument, repeatable, description, null);
        }
    }

    /**
     * A check the extension adds to {@code jpm check}.
     *
     * @param id          its id, such as {@code pom}
     * @param description what it checks, or null
     * @since 0.12.0
     */
    public record Check(String id, String description) {
    }
}
