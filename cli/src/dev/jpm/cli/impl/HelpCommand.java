package dev.jpm.cli.impl;

import dev.jpm.api.log.Log;

import java.nio.file.Path;
import java.util.List;

final class HelpCommand extends Command {
    HelpCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "help";
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(Group.MAINTENANCE, "help", "Show this list of commands (also -h, --help)"));
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        if (!positional.isEmpty()) return Completer.Values.NONE;
        return Completer.Values.words(Commands.all(cwd).stream().map(Command::name).toList());
    }

    @Override
    int run(List<String> args) {
        Log.print(Commands.help());
        return 0;
    }
}
