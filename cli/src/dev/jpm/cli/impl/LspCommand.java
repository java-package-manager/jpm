package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.client.Results;
import dev.jpm.api.log.Log;
import dev.jpm.build.Builder;
import dev.jpm.build.Env;
import dev.jpm.cli.Main;
import dev.jpm.eclipse.EclipseFiles;
import dev.jpm.lsp.LanguageServer;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.util.JpmException;
import sun.misc.Signal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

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
                        + "formatting and lint. For editors that ask for it, it keeps the files up to date from which "
                        + "Eclipse's Java language server knows the project (see [Editor support](editor-support.md))"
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
                new LanguageServer.Host(Main.VERSION, ManifestSchema::text, LspCommand::providers, new JavaProjects()),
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

    private record JavaProjects() implements LanguageServer.JavaProjects {
        @Override
        public boolean write(Path folder, boolean sources) {
            return describe(folder, sources);
        }

        @Override
        public List<Path> compile(Path folder) {
            return compileOthers(folder);
        }
    }

    private static boolean outside(Path folder) {
        return Stream.iterate(folder, Objects::nonNull, Path::getParent)
                .noneMatch(d -> Files.exists(d.resolve(Manifest.FILE)));
    }

    private static List<Path> compileOthers(Path folder) {
        if (outside(folder)) return List.of();
        Project p = Project.find(folder);
        List<Project.Module> modules = p.buildOrder().stream()
                .filter(m -> !otherClasses(m).isEmpty())
                .toList();
        if (modules.isEmpty()) return List.of();
        MavenRepo repo = new MavenRepo(p.repositories());
        Graph g = Install.run(p, repo, new Install.Options(false, false, Set.of(), true));
        Builder b = new Builder(p, g, repo, Env.Mode.DEVELOPMENT);
        List<Path> changed = new ArrayList<>();
        JpmException failure = null;
        for (Project.Module m : modules) {
            Map<Path, String> before = new HashMap<>();
            for (Path dir : otherClasses(m)) before.put(dir, Builder.treeKey(List.of(dir)));
            try {
                b.forModule(m).compileMain(m);
                b.forModule(m).compileTests(m);
            } catch (JpmException e) {
                if (failure == null) failure = e;
                Log.debug(m.name() + ": " + e.getMessage());
            }
            before.forEach((dir, key) -> {
                if (!Builder.treeKey(List.of(dir)).equals(key)) changed.add(dir);
            });
        }
        if (failure != null && changed.isEmpty()) throw failure;
        return changed;
    }

    private static List<Path> otherClasses(Project.Module m) {
        List<Path> out = new ArrayList<>(Builder.otherClassesDirs(m, false));
        out.addAll(Builder.otherClassesDirs(m, true));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static boolean describe(Path folder, boolean sources) {
        if (outside(folder)) return false;
        Project p = Project.find(folder);
        MavenRepo repo = new MavenRepo(p.repositories());
        Graph g = Install.run(p, repo, new Install.Options(false, false, Set.of(), true));
        ProjectModel model = new ProjectModel(p, repo, g);
        Map<String, List<Path>> processors = new HashMap<>();
        model.classpaths(List.of()).forEach((name, m) -> processors.put(
                name,
                Results.classpaths((Map<String, Object>) m)
                        .processor()
                        .stream()
                        .flatMap(d -> d.jars().stream())
                        .distinct()
                        .toList()
        ));
        EclipseFiles.Written written = EclipseFiles.write(Results.project(model.project(sources, false)), processors);
        for (Path dir : written.foreign())
            Log.warn(dir + " has a .project or .classpath that jpm did not write, which stays as it is");
        return !written.created().isEmpty();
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
