package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.api.log.Log;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.resolve.KnownExtensions;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class XCommand extends Command {
    private static final String USAGE = """
            Usage: jpm x <command> [arguments]
                   jpm x <extension>[@version] [command] [arguments]
                   jpmx ... (the same)

            Runs an extension that the project does not declare, in a project or anywhere else.

              jpm x format check                  A command of an extension installed with `jpm add -g`;
                                                  a known extension that is not installed runs once
              jpm x format@0.20.0 check           That version, once: nothing is installed or added
              jpm x github:owner/repo ...         Any extension, once

            In a project, `jpm <command>` runs the version the project declares.
            """;

    XCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "x";
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(
                Group.BUILD,
                "x <command>",
                "Run a global extension's command, or any extension once (the same as jpmx)",
                "Run a command of an extension installed with `jpm add -g`, in a project or anywhere else; `jpm x "
                        + "format@0.20.0` and"
                        + " `jpm x github:owner/repo` run an extension once, without installing it or adding it to the "
                        + "project."
                        + " `jpmx` is the same (see [Extensions](extensions.md#running-without-a-project))"
        ));
    }

    @Override
    int run(List<String> args) {
        while (!args.isEmpty() && args.getFirst().startsWith("-")) {
            String option = args.removeFirst();
            switch (option) {
                case "--offline" -> System.setProperty("jpm.offline", "true");
                case "-h", "--help" -> {
                    Log.print(USAGE);
                    return 0;
                }
                default -> throw new JpmException("Unknown option " + option, 2)
                        .withHint("options of the command go after it: `jpm x <command> " + option + "`");
            }
        }
        if (args.isEmpty())
            throw new JpmException("Usage: jpm x <command | extension> [arguments]", 2)
                    .withHint("`jpm x --help` has examples");
        String what = args.removeFirst();
        if (dependency(what)) return once(what, null, args);
        ExtensionSet global = ExtensionSet.global(cwd, ExtensionCommand.project(cwd), true);
        if (global.adds(what)) return ExtensionCommand.call(global, what, args);
        if (KnownExtensions.named(what).isPresent()) return once(what, what, args);
        throw new JpmException("No global extension adds \"" + what + "\"", ExtensionCommand.UNKNOWN).withHint(
                "install one that does with `jpm add -g <dependency>`, or run it once with `jpm x <dependency>`, such "
                        + "as `jpm x github:owner/repo`"
        );
    }

    private static boolean dependency(String what) {
        return what.contains(":") || what.contains("@") || what.contains("#");
    }

    private int once(String what, String known, List<String> args) {
        String expanded = KnownExtensions.expand(what);
        if (!expanded.contains(":"))
            throw new JpmException("Unknown extension \"" + what + "\"", ExtensionCommand.UNKNOWN)
                    .withHint("name it by its Git key, such as `jpm x github:owner/repo`");
        DepArgs.DepArg d = DepArgs.parse(expanded);
        if (!d.key().isGit())
            throw new JpmException(d.key() + " is not an extension: extensions come from Git", 2)
                    .withHint("name it by its Git key, such as `jpm x github:owner/repo`");
        InstalledExtension e = GlobalExtensions.once(d.key(), d.spec());
        ExtensionSet set = new ExtensionSet(
                cwd,
                ExtensionCommand.project(cwd),
                List.of(e),
                ExtensionSet.GLOBAL + (known == null ? what + " " : "")
        );
        if (!args.isEmpty() && set.adds(args.getFirst())) {
            String cmd = args.removeFirst();
            return ExtensionCommand.call(set, cmd, args);
        }
        return ExtensionCommand.call(set, mainCommand(set, e), args);
    }

    static String mainCommand(ExtensionSet set, InstalledExtension e) {
        List<String> words = e.descriptor().commands().stream()
                .map(Manifest.ExtensionCommand::name)
                .map(n -> n.split(" ")[0])
                .distinct()
                .toList();
        if (words.isEmpty()) throw new JpmException(e.id() + " adds no commands, so there is nothing to run", 2);
        String name = e.descriptor().shortName();
        for (String own : List.of(name, name.replaceFirst("^jpm-", "")))
            if (words.contains(own)) return own;
        if (words.size() == 1) return words.getFirst();
        throw new JpmException(
                e.id() + " has several commands: "
                        + String.join(", ", words.stream().map(w -> "`" + set.program + w + "`").toList()),
                2
        )
                .withHint("name the one to run");
    }

    @Override
    Completer.Values complete(List<String> rest, String current) {
        ExtensionSet global = new ExtensionSet(
                cwd,
                Completer.project(cwd),
                Completer.quietly(() -> InstalledExtension.global(false), List.of()),
                ExtensionSet.GLOBAL
        );
        if (!rest.isEmpty())
            return dependency(rest.getFirst()) ? Completer.Values.FILES : Completer.extension(global, rest, current);
        if (current.startsWith("-")) return Completer.Values.words(List.of("--help", "--offline"));
        List<Completer.Candidate> out = new ArrayList<>(Completer.commands(global));
        for (KnownExtensions.Known k : KnownExtensions.ALL) out.add(new Completer.Candidate(k.name(), k.description()));
        return Completer.Values.of(out);
    }
}
