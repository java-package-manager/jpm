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
 */
public record Extension(String id, String key, String version, String source, String description,
                        List<Command> commands, List<String> after, List<Check> checks) {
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
     */
    public record Command(String name, String description, List<String> aliases, List<Argument> arguments,
                          List<Option> options, List<String> requires, boolean parallel) {
    }

    /**
     * An argument of a command, without a flag.
     *
     * @param name        its name in help
     * @param argument    its kind: {@code module}, {@code file}, {@code dir} or another word; or null
     * @param description what it is, or null
     * @param repeatable  whether it may be given more than once
     * @param required    whether it must be given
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
     */
    public record Option(String name, String argument, boolean repeatable, String description, String shortName) {
        /**
         * An option without a short form, as protocol 1.3 described it.
         *
         * @param name        such as {@code --dry-run}
         * @param argument    the kind of its value, or null for a flag
         * @param repeatable  whether it may be given more than once
         * @param description what it does, or null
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
     */
    public record Check(String id, String description) {
    }
}
