package dev.jpm.cli.impl;

import java.nio.file.Path;
import java.util.List;

final class UpgradeCommand extends Command {
    UpgradeCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "upgrade";
    }

    @Override
    List<String> aliases() {
        return List.of("self-update");
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(
                Group.MAINTENANCE,
                "upgrade [version]",
                "Upgrade jpm to the latest release (--check only reports, --canary also takes prereleases, such as "
                        + "0.13.0-beta.0)",
                "Upgrade jpm itself to the latest release (`--check` only reports, `--canary` also takes prereleases, "
                        + "such as `0.13.0-beta.0`)"
        ));
    }

    @Override
    List<String> flags() {
        return List.of("--check", "--canary");
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        return Completer.Values.NONE;
    }

    @Override
    int run(List<String> args) {
        return Upgrade.run(cwd, args);
    }
}
