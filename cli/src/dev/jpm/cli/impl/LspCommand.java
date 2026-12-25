package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.cli.Main;
import dev.jpm.lsp.LanguageServer;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.util.JpmException;
import sun.misc.Signal;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class LspCommand extends Command {
    LspCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "lsp";
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(
                Group.MAINTENANCE,
                "lsp",
                "Run the language server on stdin and stdout, for editors",
                "Run the language server (LSP on stdin and stdout) for editors: problems, completion and documentation "
                        + "in `project.jsonc`,"
                        + " and what the project's extensions that declare `\"lsp\"` add for their files, such as "
                        + "formatting and lint"
        ));
    }

    @Override
    int run(List<String> args) {
        args.remove("--stdio");
        noMoreFlags(args);
        if (!args.isEmpty()) throw new JpmException("Usage: jpm lsp", 2);
        surviveBrokenPipes();
        return LanguageServer.run(
                System.in,
                Log.claimStdout(),
                cwd,
                new LanguageServer.Host(Main.VERSION, ManifestSchema::text, LspCommand::providers),
                LanguageServer.Limits.standard()
        );
    }

    @SuppressWarnings("restriction")
    private static void surviveBrokenPipes() {
        try {
            Signal.handle(new Signal("PIPE"), signal -> {
            });
        } catch (IllegalArgumentException e) {
            Log.debug("no SIGPIPE here: " + e.getMessage());
        }
    }

    private static List<LanguageServer.Provider> providers(Path folder) {
        ExtensionSet set = ExtensionSet.locked(folder);
        Project p = set.project;
        Path root = p == null ? folder : p.dir;
        if (p != null) {
            for (Manifest.ExtensionDecl d : p.root.declaredExtensions) {
                if (set.all.stream().noneMatch(e -> e.key().equals(d.key())))
                    Log.warn("the extension " + d.key()
                            + " is not installed: run `jpm install`, then restart the language server");
            }
        }
        List<LanguageServer.Provider> out = new ArrayList<>();
        for (InstalledExtension e : set.all) {
            Manifest.ExtensionLsp lsp = e.descriptor().lsp();
            if (lsp != null)
                out.add(new LanguageServer.Provider(
                        e.id(),
                        root,
                        lsp,
                        () -> ExtensionCommand.prepared(root, p, e, lsp.run())
                ));
        }
        return out;
    }
}
