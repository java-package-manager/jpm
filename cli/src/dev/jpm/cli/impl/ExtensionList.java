package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.InstalledExtension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ExtensionList {
    private ExtensionList() {
    }

    static List<Map<String, Object>> list(Project project) {
        if (project == null) return InstalledExtension.global(true).stream().map(ExtensionList::describe).toList();
        if (project.root.declaredExtensions.isEmpty()) return List.of();
        Graph g = Install.run(project, new MavenRepo(project.repositories()), Install.Options.normal());
        return InstalledExtension.ofProject(project, g)
                .stream()
                .map(ExtensionList::describe)
                .toList();
    }

    static Map<String, Object> describe(InstalledExtension e) {
        Manifest.ExtensionDescriptor d = e.descriptor();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", d.id());
        out.put("key", e.key().toString());
        if (e.pkg() != null && e.pkg().version != null) out.put("version", e.pkg().version);
        out.put("source", e.source());
        if (d.description() != null) out.put("description", d.description());
        List<Object> commands = new ArrayList<>();
        for (Manifest.ExtensionCommand c : d.commands()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("name", c.name());
            if (c.description() != null) cm.put("description", c.description());
            cm.put("aliases", c.aliases());
            List<Object> arguments = new ArrayList<>();
            for (Manifest.ExtensionArgument a : c.arguments()) {
                Map<String, Object> am = new LinkedHashMap<>();
                am.put("name", a.name());
                if (a.argument() != null) am.put("argument", a.argument());
                if (a.description() != null) am.put("description", a.description());
                am.put("repeatable", a.repeatable());
                am.put("required", a.required());
                arguments.add(am);
            }
            cm.put("arguments", arguments);
            List<Object> options = new ArrayList<>();
            for (Manifest.ExtensionOption o : c.options()) {
                Map<String, Object> om = new LinkedHashMap<>();
                om.put("name", o.name());
                if (o.shortName() != null) om.put("short", o.shortName());
                if (o.argument() != null) om.put("argument", o.argument());
                om.put("repeatable", o.repeatable());
                if (o.description() != null) om.put("description", o.description());
                options.add(om);
            }
            cm.put("options", options);
            cm.put("requires", c.requires());
            cm.put("parallel", c.parallel());
            commands.add(cm);
        }
        out.put("commands", commands);
        out.put("after", new ArrayList<>(d.after().keySet()));
        List<Object> checks = new ArrayList<>();
        for (Manifest.ExtensionCheck c : d.checks()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("id", c.id());
            if (c.description() != null) cm.put("description", c.description());
            checks.add(cm);
        }
        out.put("checks", checks);
        if (d.settings() != null) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("file", d.settings().file());
            sm.put("schema", e.settingsSchema());
            out.put("settings", sm);
        }
        return out;
    }
}
