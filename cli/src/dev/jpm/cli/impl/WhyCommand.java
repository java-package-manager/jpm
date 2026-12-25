package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class WhyCommand extends Command {
    WhyCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "why";
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(Group.PROJECT, "why <dep>", "Show why a dependency is in the graph"));
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        return positional.isEmpty() ? Completer.lockedPackages(cwd) : Completer.Values.NONE;
    }

    private record Tree(Graph graph, Map<String, Collection<Graph.Edge>> roots) {
    }

    @Override
    int run(List<String> args) {
        noMoreFlags(args);
        if (args.size() != 1) throw new JpmException("Usage: jpm why <dependency>");
        Ctx c = open(false);
        String id = DepArgs.parse(args.getFirst()).key().toString();
        Set<String> versions = new LinkedHashSet<>();
        List<String> lines = new ArrayList<>();
        Graph.Pkg target = null;
        List<Tree> trees = new ArrayList<>();
        for (Project.Module m : c.project().modules) {
            Map<String, Collection<Graph.Edge>> jvm = new LinkedHashMap<>();
            for (Manifest.Scope s : Manifest.Scope.values()) {
                List<Graph.Edge> e = ResolveInputs.rootEdges(m, s);
                if (!e.isEmpty()) jvm.put(m.name() + " (" + s.key + ")", e);
            }
            trees.add(new Tree(c.graph().forModule(m.name()), jvm));
            for (Manifest.KotlinTarget t : m.manifest.otherTargets()) {
                Map<String, Collection<Graph.Edge>> own = new LinkedHashMap<>();
                own.put(
                        m.name() + " (" + t.name() + " " + Manifest.Scope.RUNTIME.key + ")",
                        ResolveInputs.targetEdges(m, t.name())
                );
                own.put(
                        m.name() + " (" + t.name() + " " + Manifest.Scope.TEST.key + ")",
                        ResolveInputs.targetTestEdges(m, t.name())
                );
                trees.add(new Tree(c.graph().targets.get(t.name()), own));
            }
        }
        for (Tree tree : trees) {
            Graph g = tree.graph();
            Graph.Pkg here = g.get(id);
            if (here == null) continue;
            List<List<String>> paths = g.paths(tree.roots(), id);
            if (paths.isEmpty()) continue;
            if (target == null) target = here;
            versions.add(here.version);
            for (List<String> path : paths) {
                StringBuilder sb = new StringBuilder("  ").append(path.getFirst());
                for (int i = 1; i < path.size(); i++) {
                    Graph.Pkg p = g.get(path.get(i));
                    sb.append(" > ").append(path.get(i));
                    if (p != null && p.kind != Graph.Kind.LOCAL) sb.append(' ').append(p.version);
                }
                lines.add(sb.toString());
            }
        }
        if (target == null) target = c.graph().get(id);
        if (target == null) {
            Log.info(id + " is not in the dependency graph.");
            return 1;
        }
        if (versions.isEmpty()) versions.add(target.version);
        Log.out(Log.bold(id + " " + String.join(", ", versions))
                + (target.commit != null && versions.size() == 1 ? " (" + target.commit.substring(0, 7) + ")" : ""));
        for (String line : lines) Log.out(line);
        return 0;
    }
}
