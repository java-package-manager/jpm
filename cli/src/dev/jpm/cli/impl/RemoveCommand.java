package dev.jpm.cli.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.json.JsoncEdit;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.util.Strings;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

final class RemoveCommand extends Command {
    RemoveCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "remove";
    }

    @Override
    List<String> aliases() {
        return List.of("rm");
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(
                Group.PROJECT,
                "remove <dep>",
                "Remove dependencies or extensions (-g removes a global extension)",
                "Remove dependencies, or a declared extension by name or key (`-g` removes a global extension)"
        ));
    }

    @Override
    List<String> flags() {
        return List.of("-g", "--global");
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        return Completer.dependencies(cwd);
    }

    @Override
    int run(List<String> args) {
        boolean global = flag(args, "-g", "--global");
        noMoreFlags(args);
        if (args.isEmpty()) throw new JpmException("Usage: jpm remove <dependency>");
        if (global) return GlobalExtensions.remove(args);
        Project p = Project.find(cwd);
        List<String> deps = new ArrayList<>();
        String rootSrc = Fs.read(p.root.file);
        for (String a : args) {
            Manifest.ExtensionDecl ext = p.root.declaredExtensions.stream()
                    .filter(d -> d.name().equals(a) || d.key().toString().equals(a) || ("jpm-" + d.name()).equals(a))
                    .findFirst()
                    .orElse(null);
            if (ext == null) {
                deps.add(a);
                continue;
            }
            rootSrc = JsoncEdit.remove(rootSrc, List.of("extensions"), ext.key().toString());
            Log.step("Removing", "extension " + ext.key());
        }
        Jsonc.Node left = Jsonc.parseNode(rootSrc).get("extensions");
        if (left != null
                && left.isObject()
                && left.members.isEmpty()
                && rootSrc.substring(left.start + 1, left.end - 1).isBlank()) {
            rootSrc = JsoncEdit.remove(rootSrc, List.of(), "extensions");
        }
        if (deps.isEmpty()) {
            Fs.write(p.root.file, rootSrc);
            Project fresh = Project.find(cwd);
            Install.run(fresh, new MavenRepo(fresh.repositories()), new Install.Options(false, false, Set.of(), false));
            return 0;
        }
        Project.Module m = single(p, "remove");
        if (!m.manifest.file.equals(p.root.file)) Fs.write(p.root.file, rootSrc);
        String src = m.manifest.file.equals(p.root.file) ? rootSrc : Fs.read(m.manifest.file);
        for (String a : deps) {
            DepKey key = DepArgs.parse(a).key();
            boolean found = false;
            for (List<String> section : m.manifest.dependencySections()) {
                String next = JsoncEdit.remove(src, section, key.toString());
                if (!next.equals(src)) {
                    found = true;
                    src = next;
                }
            }
            if (!found) {
                String near = Strings.closest(
                        key.toString(),
                        m.manifest.dependencies.stream().map(d -> d.key().toString()).toList()
                );
                throw JpmException.at(m.manifest.file, 0, key + " is not a dependency of " + m.name())
                        .withHint(near == null ? null : "did you mean " + near + "?");
            }
            Log.step("Removing", key.toString());
        }
        Fs.write(m.manifest.file, src);
        Project fresh = Project.find(cwd);
        Install.run(fresh, new MavenRepo(fresh.repositories()), new Install.Options(false, false, Set.of(), false));
        return 0;
    }
}
