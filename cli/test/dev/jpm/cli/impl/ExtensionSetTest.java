package dev.jpm.cli.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.testing.Logs;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dispatch of extension commands and aliases from their manifests (ADR 0023): conflicts, the actions on an alias and the
 * ones left out, requires combined, calls checked before anything runs, and the memory that warns once.
 */
class ExtensionSetTest {
    private static final Path CWD = Path.of("").toAbsolutePath();

    private static InstalledExtension ext(String id, String commands) {
        String name = id.substring(id.indexOf('/') + 1);
        Manifest m = Manifest.parse(
                Path.of(name, "project.jsonc"),
                "{ \"name\": \"" + name + "\", \"version\": \"1.0.0\", \"extension\": {"
                        + " \"id\": \"" + id + "\", \"commands\": " + commands + " } }"
        );
        return new InstalledExtension(
                m.extension,
                "project",
                DepKey.parse("github:" + id),
                "1.0.0",
                null,
                null,
                null,
                null,
                0
        );
    }

    private static ExtensionSet set(InstalledExtension... all) {
        return new ExtensionSet(CWD, null, List.of(all));
    }

    private static final InstalledExtension MAVEN = ext("jpm/maven-publish", """
            { "maven-publish": { "run": ["java:m.Main"], "requires": ["build"], "aliases": ["publish"], "parallel": true,
              "arguments": [{ "name": "repository" }],
              "options": { "--module": { "argument": "module", "repeatable": true }, "--dry-run": {}, "--local": {} } } }
            """);
    private static final InstalledExtension MC = ext("jpm/mc-publish", """
            { "mc-publish": { "run": ["java:mc.Main"], "requires": ["build --bundle"], "aliases": ["publish"], "parallel": true,
              "options": { "--module": { "argument": "module", "repeatable": true }, "--dry-run": {}, "--store": { "argument": "name" } } } }
            """);

    @Test
    void anAliasRunsEveryExtensionOnItInOrder() {
        ExtensionSet s = set(MAVEN, MC);
        ExtensionSet.Alias publish = s.alias("publish");
        assertEquals(
                List.of("jpm/maven-publish", "jpm/mc-publish"),
                publish.actions().stream().map(ExtensionSet.Action::id).toList()
        );
        assertTrue(publish.excluded().isEmpty());
        assertEquals("maven-publish", s.command("maven-publish").command().name());
        assertNull(s.command("publish"), "an alias is not a command");
        assertEquals(Set.of("maven-publish", "mc-publish", "publish"), s.names());
        assertTrue(s.problems().isEmpty(), s.problems().toString());
    }

    @Test
    void requiresAreCombinedAndRunOnce() {
        ExtensionSet s = set(MAVEN, MC);
        assertEquals(
                List.of("build --bundle"),
                s.combine(s.alias("publish").actions())
                        .stream()
                        .map(ExtensionSet.Required::line)
                        .toList()
        );
        InstalledExtension release = ext(
                "me/release",
                "{ \"rel\": { \"run\": [\"x\"], \"requires\": [\"build --profile a\"], \"aliases\": [\"ship\"] } }"
        );
        InstalledExtension other = ext(
                "me/other",
                "{ \"oth\": { \"run\": [\"x\"], \"requires\": [\"build --profile b\", \"test\"], \"aliases\": "
                        + "[\"ship\"] } }"
        );
        ExtensionSet clash = set(release, other);
        JpmException e = assertThrows(JpmException.class, () -> clash.combine(clash.alias("ship").actions()));
        assertTrue(
                e.getMessage()
                        .contains("me/release requires `jpm build --profile a` and me/other `jpm build --profile b`"),
                e.getMessage()
        );
        assertEquals(1, clash.problems().size(), "an error in the manifests, reported by add and install");
        InstalledExtension notBuiltIn = ext("me/bad", "{ \"bad\": { \"run\": [\"x\"], \"requires\": [\"lint\"] } }");
        assertTrue(set(notBuiltIn).problems().getFirst().getMessage().contains("lint is not a built-in jpm command"));
        InstalledExtension positional =
                ext("me/bad", "{ \"bad\": { \"run\": [\"x\"], \"requires\": [\"build api\"] } }");
        assertTrue(set(positional).problems().getFirst().getMessage().contains("takes options only"));
    }

    @Test
    void conflictsNameBothExtensions() {
        InstalledExtension lintA = ext("a/lint", "{ \"lint\": { \"run\": [\"x\"] } }");
        InstalledExtension lintB = ext("b/lint", "{ \"lint\": { \"run\": [\"y\"] } }");
        String twice = set(lintA, lintB).problems().getFirst().getMessage();
        assertTrue(twice.contains("`jpm lint` is a command of both a/lint and b/lint"), twice);
        String builtIn = set(ext("a/build", "{ \"build\": { \"run\": [\"x\"] } }"))
                .problems()
                .getFirst()
                .getMessage();
        assertTrue(builtIn.contains("\"build\" is a built-in jpm command"), builtIn);
        String sub = set(ext("a/build", "{ \"build extra\": { \"run\": [\"x\"] } }"))
                .problems()
                .getFirst()
                .getMessage();
        assertTrue(sub.contains("is a built-in jpm command"), sub);
        String alias = set(ext("a/x", "{ \"x\": { \"run\": [\"x\"], \"aliases\": [\"install\"] } }"))
                .problems()
                .getFirst()
                .getMessage();
        assertTrue(alias.contains("the alias \"install\" is a built-in jpm command"), alias);
        String commandIsAlias = set(MAVEN, ext("a/publish", "{ \"publish\": { \"run\": [\"x\"] } }"))
                .problems()
                .getFirst()
                .getMessage();
        assertTrue(
                commandIsAlias.contains("`jpm publish` is a command of a/publish and an alias of jpm/maven-publish"),
                commandIsAlias
        );
    }

    @Test
    void globalExtensionsAreNamedAsJpmXRunsThem(@TempDir Path dir) {
        ExtensionSet x = new ExtensionSet(CWD, null, List.of(MAVEN, MC), ExtensionSet.GLOBAL);
        assertTrue(ExtensionCommand.help(x.program, x.command("maven-publish"))
                .startsWith("Usage: jpm x maven-publish [options]"));
        assertTrue(ExtensionCommand.help(x.program, x.alias("publish"))
                .contains("`jpm x maven-publish` (jpm/maven-publish), `jpm x mc-publish` (jpm/mc-publish)"));
        assertTrue(x.adds("publish") && x.adds("mc-publish") && !x.adds("mc"));
        assertEquals(List.of(MC), x.providers("mc-publish"));
        JpmException clash =
                new ExtensionSet(
                        CWD,
                        null,
                        List.of(MAVEN, ext("a/other", "{ \"maven-publish\": { \"run\": [\"x\"] } }")),
                        ExtensionSet.GLOBAL
                )
                        .problems()
                        .getFirst();
        assertTrue(
                clash.getMessage().contains("`jpm x maven-publish` is a command of both jpm/maven-publish and a/other"),
                clash.getMessage()
        );
        assertEquals("remove one of them (`jpm remove -g`)", clash.hint());
    }

    @Test
    void theMainCommandOfAnExtension() {
        for (InstalledExtension e : List.of(
                ext("me/jpm-lint", "{ \"other\": { \"run\": [\"x\"] }, \"lint\": { \"run\": [\"x\"] } }"),
                ext("me/tool", "{ \"lint check\": { \"run\": [\"x\"] }, \"lint fix\": { \"run\": [\"x\"] } }")
        ))
            assertEquals("lint", XCommand.mainCommand(set(e), e));
        InstalledExtension two = ext("me/tool", "{ \"a\": { \"run\": [\"x\"] }, \"b\": { \"run\": [\"x\"] } }");
        assertThrows(JpmException.class, () -> XCommand.mainCommand(set(two), two));
    }

    @Test
    void anExtensionThatBreaksAnotherIsLeftOutOfTheirAlias() {
        InstalledExtension breaking = ext(
                "me/strict",
                "{ \"strict\": { \"run\": [\"x\"], \"aliases\": [\"publish\"], \"breaks\": [\"jpm/mc-publish\"] } }"
        );
        ExtensionSet.Alias a = set(MAVEN, breaking, MC).alias("publish");
        assertEquals(
                List.of("jpm/maven-publish", "jpm/mc-publish"),
                a.actions().stream().map(ExtensionSet.Action::id).toList()
        );
        assertEquals("me/strict", a.excluded().getFirst().action().id());
        assertFalse(a.excluded().getFirst().unintended());
        InstalledExtension byOption = ext(
                "me/opt",
                "{ \"opt\": { \"run\": [\"x\"], \"aliases\": [\"publish\"],"
                        + " \"options\": { \"--fast\": { \"breaks\": [\"jpm/maven-publish\"] } } } }"
        );
        assertEquals(
                List.of("me/opt"),
                set(MAVEN, byOption)
                        .alias("publish")
                        .excluded()
                        .stream()
                        .map(x -> x.action().id())
                        .toList()
        );
        assertTrue(set(byOption).alias("publish").excluded().isEmpty(), "alone on the alias it breaks nothing");
    }

    @Test
    void anUndeclaredClashLeavesOutTheOneAddedLater() {
        InstalledExtension local = ext(
                "me/local",
                "{ \"local\": { \"run\": [\"x\"], \"aliases\": [\"publish\"],"
                        + " \"options\": { \"--local\": { \"argument\": \"dir\" } } } }"
        );
        ExtensionSet.Alias a = set(MAVEN, local).alias("publish");
        assertEquals(List.of("jpm/maven-publish"), a.actions().stream().map(ExtensionSet.Action::id).toList());
        ExtensionSet.Excluded x = a.excluded().getFirst();
        assertEquals("me/local", x.action().id());
        assertTrue(x.unintended());
        assertEquals("jpm/maven-publish", x.other());
        assertEquals(
                List.of("me/local"),
                set(local, MAVEN)
                        .alias("publish")
                        .actions()
                        .stream()
                        .map(ExtensionSet.Action::id)
                        .toList(),
                "the one added first stays"
        );
    }

    @Test
    void theWarningComesOnceForEachSet(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\" }");
        Project p = Project.load(dir);
        InstalledExtension local = ext(
                "me/local",
                "{ \"local\": { \"run\": [\"x\"], \"aliases\": [\"publish\"],"
                        + " \"options\": { \"--local\": { \"argument\": \"dir\" } } } }"
        );
        ExtensionSet.Alias a = set(MAVEN, local).alias("publish");
        String first = Logs.capture(() -> AliasMemory.warn(dir, p, ExtensionSet.PROJECT, a));
        assertTrue(
                first.contains("me/local is left out of `jpm publish`: its option --local takes a value and "
                        + "jpm/maven-publish's does not"),
                first
        );
        assertTrue(
                first.contains("probably unintended") && first.contains("\"breaks\": [\"jpm/maven-publish\"]"),
                first
        );
        assertEquals(
                "",
                Logs.capture(() -> AliasMemory.warn(dir, p, ExtensionSet.PROJECT, a)),
                "the same set again: no warning"
        );
        assertTrue(Fs.read(dir.resolve(".cache/aliases.json")).contains("jpm/maven-publish"));
        AliasMemory.warn(dir, p, ExtensionSet.PROJECT, set(MAVEN, MC).alias("publish"));
        assertTrue(
                Logs.capture(() -> AliasMemory.warn(dir, p, ExtensionSet.PROJECT, a)).contains("left out"),
                "the set changed back: warned again"
        );
    }

    @Test
    void callsAreCheckedBeforeAnythingRuns() {
        Manifest.ExtensionCommand c = MAVEN.descriptor().command("maven-publish");
        assertEquals(
                List.of("--module", "a", "--module=b", "central", "--dry-run"),
                Calls.validate(
                        ExtensionSet.PROJECT,
                        c,
                        new ArrayList<>(List.of("--module", "a", "--module=b", "central", "--dry-run"))
                )
        );
        assertEquals(
                2,
                assertThrows(JpmException.class, () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("--nope")))
                        .exitCode()
        );
        assertTrue(
                assertThrows(JpmException.class, () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("--module")))
                        .getMessage()
                        .contains("needs a value")
        );
        assertTrue(
                assertThrows(JpmException.class, () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("a", "b")))
                        .getMessage()
                        .contains("takes at most 1 argument")
        );
        assertTrue(
                assertThrows(
                        JpmException.class,
                        () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("--dry-run", "--dry-run"))
                )
                        .getMessage()
                        .contains("only once")
        );
        assertTrue(
                assertThrows(JpmException.class, () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("--dry-run=1")))
                        .getMessage()
                        .contains("takes no value")
        );
        assertEquals(
                List.of("--", "a", "b"),
                Calls.validate(ExtensionSet.PROJECT, c, List.of("--", "a", "b")),
                "after -- everything is passed on"
        );
    }

    @Test
    void eachActionOnAnAliasGetsOnlyItsOwnOptions() {
        ExtensionSet.Alias a = set(MAVEN, MC).alias("publish");
        Map<ExtensionSet.Action, List<String>> passed = Calls.validateAlias(
                ExtensionSet.PROJECT,
                a,
                List.of("--module", "x", "--store", "modrinth", "--local", "--dry-run")
        );
        assertEquals(List.of("--module", "x", "--local", "--dry-run"), passed.get(a.actions().getFirst()));
        assertEquals(List.of("--module", "x", "--store", "modrinth", "--dry-run"), passed.get(a.actions().get(1)));
        JpmException positional = assertThrows(
                JpmException.class,
                () -> Calls.validateAlias(ExtensionSet.PROJECT, a, List.of("central"))
        );
        assertEquals(2, positional.exitCode());
        assertTrue(positional.getMessage().contains("takes options only"), positional.getMessage());
        assertEquals(
                2,
                assertThrows(JpmException.class, () -> Calls.validateAlias(ExtensionSet.PROJECT, a, List.of("--other")))
                        .exitCode()
        );
    }

    private static final InstalledExtension SHORT_MAVEN = ext("jpm/maven-publish", """
            { "maven-publish": { "run": ["java:m.Main"], "aliases": ["publish"],
              "options": { "--module": { "argument": "module", "repeatable": true, "short": "-m" }, "--dry-run": { "short": "-n" } } } }
            """);
    private static final InstalledExtension SHORT_MC = ext("jpm/mc-publish", """
            { "mc-publish": { "run": ["java:mc.Main"], "aliases": ["publish"],
              "options": { "--module": { "argument": "module", "repeatable": true }, "--dry-run": { "short": "-n" },
                "--store": { "argument": "name", "short": "-s" } } } }
            """);

    @Test
    void aShortFormReachesTheExtensionAsItsLongForm() {
        Manifest.ExtensionCommand c = SHORT_MAVEN.descriptor().command("maven-publish");
        assertEquals(
                List.of("--module", "a", "--module=b", "--dry-run", "--module", "c"),
                Calls.validate(ExtensionSet.PROJECT, c, List.of("-m", "a", "-m=b", "-n", "--module", "c"))
        );
        assertTrue(
                assertThrows(
                        JpmException.class,
                        () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("-n", "--dry-run"))
                )
                        .getMessage()
                        .contains("takes --dry-run only once")
        );
        assertTrue(
                assertThrows(JpmException.class, () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("-m")))
                        .getMessage()
                        .contains("--module of jpm maven-publish needs a value")
        );
        assertTrue(
                assertThrows(JpmException.class, () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("-n=1")))
                        .getMessage()
                        .contains("takes no value")
        );
        assertTrue(
                assertThrows(JpmException.class, () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("-mn")))
                        .getMessage()
                        .contains("Unknown option -mn"),
                "no bundling of short forms"
        );
        assertTrue(
                assertThrows(JpmException.class, () -> Calls.validate(ExtensionSet.PROJECT, c, List.of("-x")))
                        .getMessage()
                        .contains("Unknown option -x")
        );
        assertEquals(
                List.of("--", "-m"),
                Calls.validate(ExtensionSet.PROJECT, c, List.of("--", "-m")),
                "after -- nothing is rewritten"
        );
        String help = ExtensionCommand.help(ExtensionSet.PROJECT, set(SHORT_MAVEN).command("maven-publish"));
        assertTrue(help.contains("  -m, --module <module>...") && help.contains("  -n, --dry-run"), help);
    }

    @Test
    void anAliasTakesAShortFormThatEveryActionMeansTheSameBy() {
        ExtensionSet.Alias a = set(SHORT_MAVEN, SHORT_MC).alias("publish");
        assertTrue(a.excluded().isEmpty(), a.excluded().toString());
        Map<ExtensionSet.Action, List<String>> passed =
                Calls.validateAlias(ExtensionSet.PROJECT, a, List.of("-m", "x", "-n", "-s", "modrinth"));
        assertEquals(List.of("--module", "x", "--dry-run"), passed.get(a.actions().getFirst()));
        assertEquals(
                List.of("--module", "x", "--dry-run", "--store", "modrinth"),
                passed.get(a.actions().get(1)),
                "-m reaches mc-publish as --module, although only maven-publish declared it"
        );
        String help = ExtensionCommand.help(ExtensionSet.PROJECT, a);
        assertTrue(
                help.contains("  -m, --module <module>...")
                        && help.contains("  -s, --store <name>")
                        && help.contains("      --fail-fast"),
                help
        );
    }

    @Test
    void aShortFormClashLeavesOutTheOneAddedLater() {
        InstalledExtension notes = ext(
                "me/notes",
                "{ \"notes\": { \"run\": [\"x\"], \"aliases\": [\"publish\"],"
                        + " \"options\": { \"--notes\": { \"argument\": \"file\", \"short\": \"-m\" } } } }"
        );
        ExtensionSet.Alias a = set(SHORT_MAVEN, notes).alias("publish");
        assertEquals(List.of("jpm/maven-publish"), a.actions().stream().map(ExtensionSet.Action::id).toList());
        ExtensionSet.Excluded x = a.excluded().getFirst();
        assertEquals("me/notes", x.action().id());
        assertTrue(x.unintended());
        assertEquals("its -m means --notes and jpm/maven-publish's means --module", x.reason());
        assertEquals(
                List.of("me/notes"),
                set(notes, SHORT_MAVEN)
                        .alias("publish")
                        .actions()
                        .stream()
                        .map(ExtensionSet.Action::id)
                        .toList(),
                "the one added first stays"
        );
        InstalledExtension single = ext(
                "me/single",
                "{ \"single\": { \"run\": [\"x\"], \"aliases\": [\"publish\"]," + " \"options\": { \"-n\": {} } } }"
        );
        assertEquals(
                "its option -n is jpm/maven-publish's short form of --dry-run",
                set(SHORT_MAVEN, single).alias("publish").excluded().getFirst().reason(),
                "an option named like another's short form clashes too"
        );
        InstalledExtension breaking = ext(
                "me/notes",
                "{ \"notes\": { \"run\": [\"x\"], \"aliases\": [\"publish\"],"
                        + " \"options\": { \"--notes\": { \"short\": \"-m\", \"breaks\": [\"jpm/maven-publish\"] } } } "
                        + "}"
        );
        assertFalse(
                set(SHORT_MAVEN, breaking).alias("publish").excluded().getFirst().unintended(),
                "declared: no report to the author"
        );
    }

    @Test
    void aSubcommandWinsOverAnArgument() {
        Set<String> names = Set.of("format", "format check", "format test");
        List<String> rest = new ArrayList<>(List.of("test", "src"));
        assertEquals("format test", ExtensionCommand.longest(names, "format", rest));
        assertEquals(List.of("src"), rest);
        List<String> path = new ArrayList<>(List.of("./test"));
        assertEquals("format", ExtensionCommand.longest(names, "format", path));
        assertEquals(List.of("./test"), path);
        List<String> option = new ArrayList<>(List.of("--check", "test"));
        assertEquals("format", ExtensionCommand.longest(names, "format", option));
        assertNull(ExtensionCommand.longest(Set.of("changeset add"), "changeset", new ArrayList<>()));
    }

    @Test
    void helpListsWhatAnAliasRuns() {
        ExtensionSet s = set(MAVEN, MC);
        String help = ExtensionCommand.help(ExtensionSet.PROJECT, s.alias("publish"));
        assertTrue(
                help.contains("Runs, in this order: `jpm maven-publish` (jpm/maven-publish), `jpm mc-publish` "
                        + "(jpm/mc-publish)"),
                help
        );
        assertTrue(
                help.contains("--store <name>") && help.contains("--fail-fast") && help.contains("--parallel"),
                help
        );
        String one = ExtensionCommand.help(ExtensionSet.PROJECT, s.command("maven-publish"));
        assertTrue(one.startsWith("Usage: jpm maven-publish [options] [<repository>]"), one);
        assertTrue(one.contains("also runs as `jpm publish`") && one.contains("Runs first: `jpm build`"), one);
    }
}
