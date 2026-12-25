package dev.jpm.resolve;

import java.util.List;
import java.util.Optional;

/**
 * The registry of known extensions: the ones jpm's authors publish, by their main command. {@code jpm add <name>}
 * takes a name from it for the extension's dependency, and an unknown {@code jpm <name>} names the dependency that
 * provides it. docs/extensions.md lists them (generated, see {@code DocsTest}).
 */
public final class KnownExtensions {
    private KnownExtensions() {
    }

    /**
     * One known extension.
     *
     * @param name        its main command, as in {@code jpm <name>}
     * @param dependency  what {@code jpm add} declares, such as {@code github:java-package-manager/maven-publish}
     * @param description what it does
     * @param aliases     the aliases its main command is on, such as {@code publish}
     */
    public record Known(String name, String dependency, String description, List<String> aliases) {
    }

    /**
     * Every known extension, by name.
     */
    public static final List<Known> ALL = List.of(
            new Known(
                    "changeset",
                    "github:java-package-manager/jpm-changeset",
                    "Record changes as changeset files, then bump versions, write changelogs and publish",
                    List.of()
            ),
            new Known(
                    "format",
                    "github:java-package-manager/jpm-format",
                    "Format and lint Java code: an IntelliJ-style formatter, IntelliJ's inspections and custom rules",
                    List.of()
            ),
            new Known(
                    "maven-publish",
                    "github:java-package-manager/maven-publish",
                    "Publish jpm modules to Maven repositories and Maven Central",
                    List.of("publish")
            ),
            new Known(
                    "mc-publish",
                    "github:java-package-manager/mc-publish",
                    "Publish Minecraft plugins and mods to Modrinth, Hangar, CurseForge and GitHub",
                    List.of("publish")
            )
    );

    /**
     * The known extension that adds {@code jpm <name>}.
     */
    public static Optional<Known> named(String name) {
        return ALL.stream().filter(k -> k.name().equals(name)).findFirst();
    }

    /**
     * The known extensions whose main command is on the alias {@code name}.
     */
    public static List<Known> onAlias(String name) {
        return ALL.stream().filter(k -> k.aliases().contains(name)).toList();
    }

    /**
     * What {@code jpm add} declares for {@code arg}: a known extension's dependency for its name (with a version
     * after {@code @} or a branch after {@code #} kept), anything else unchanged.
     */
    public static String expand(String arg) {
        int end = 0;
        while (end < arg.length() && arg.charAt(end) != '@' && arg.charAt(end) != '#') end++;
        String rest = arg.substring(end);
        return named(arg.substring(0, end)).map(k -> k.dependency() + rest).orElse(arg);
    }
}
