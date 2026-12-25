package dev.jpm.cli.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.build.NativeExtensions;
import dev.jpm.cli.Main;
import dev.jpm.json.JsoncEdit;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.JpmVersion;
import dev.jpm.resolve.KnownExtensions;
import dev.jpm.resolve.ReleaseAge;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class UpdateCommand extends Command {
    UpdateCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "update";
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(
                Group.PROJECT,
                "update [dep...]",
                "Re-resolve within ranges (--latest goes past them; --check only reports; --extensions only the "
                        + "project's extensions; -g the global ones)",
                "Re-resolve within ranges; `--latest` rewrites the manifest past them, extensions and the project's "
                        + "jpm "
                        + "included, and keeps the syntax each version is written in. A "
                        + "dependency is named by its key, an extension also by its name (`jpm update publish`), the "
                        + "project's jpm as `jpm`. "
                        + "`--check` only reports: each dependency and extension with a newer version within its "
                        + "range, and a newer one outside it with the `--latest` command that moves to it. "
                        + "`--extensions` limits it, `--latest` and `--check` to the project's extensions, and updates "
                        + "their own packages too. `update -g [name…]` updates global extensions, `update -g --check` "
                        + "only reports what it would update"
        ));
    }

    @Override
    List<String> flags() {
        return List.of("--latest", "-g", "--global", "--check", "--extensions");
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        return Completer.dependencies(cwd);
    }

    @Override
    int run(List<String> args) {
        boolean latest = flag(args, "--latest");
        boolean global = flag(args, "-g", "--global");
        boolean check = flag(args, "--check");
        boolean extensionsOnly = flag(args, "--extensions");
        noMoreFlags(args);
        if (extensionsOnly && global)
            throw new JpmException(
                    "`--extensions` is for a project's extensions; `jpm update -g` already updates only the global "
                            + "ones."
            );
        if (extensionsOnly && !args.isEmpty())
            throw new JpmException(
                    "`--extensions` updates every extension of the project; to update some, name them instead: `jpm "
                            + "update " + String.join(" ", args) + "`."
            );
        if (check && latest)
            throw new JpmException(
                    "`--check` and `--latest` cannot be used together: `--check` reports newer releases outside the "
                            + "ranges too."
            );
        if (global) return check ? GlobalExtensions.check(args) : GlobalExtensions.update(cwd, args, latest);
        Project p = Project.find(cwd);
        Set<String> only = new LinkedHashSet<>();
        for (String a : args) only.add(keyOf(p, a));
        if (only.contains(JpmVersion.ID) && p.root.jpmVersion == null)
            throw new JpmException("This project names no jpm version to update")
                    .withHint("add \"jpm\": \"" + Main.VERSION + "\" to " + Manifest.FILE + " to run it with that one");
        boolean onlyJpm = only.equals(Set.of(JpmVersion.ID));
        boolean jpm = p.root.jpmVersion != null && !extensionsOnly && (only.isEmpty() || only.contains(JpmVersion.ID));
        if (extensionsOnly) {
            for (Manifest.ExtensionDecl d : p.root.declaredExtensions) only.add(d.key().toString());
            if (only.isEmpty()) {
                Log.info("This project declares no extensions; add one with `jpm add <dependency>`.");
                return 0;
            }
        }
        if (check)
            return check(
                    p,
                    only,
                    extensionsOnly,
                    jpm,
                    "jpm update" + (extensionsOnly ? " --extensions" : "")
                            + (args.isEmpty() ? "" : " " + String.join(" ", args))
            );
        MavenRepo repo = new MavenRepo(p.repositories());
        repo.setRefreshMetadata(true);
        List<String> ranges = new ArrayList<>();
        if (latest) {
            for (Project.Module m : extensionsOnly ? List.<Project.Module>of() : p.modules) {
                String src = Fs.read(m.manifest.file);
                for (Manifest.Dependency d : m.manifest.declaredDependencies()) {
                    if (d.key().isWorkspace() || (!only.isEmpty() && !only.contains(d.key().toString()))) continue;
                    if (pinned(d.key(), d.spec())) continue;
                    String spec = DepArgs.latestSpec(repo, d.key(), ReleaseAge.of(p.root, repo), d.spec());
                    if (!spec.equals(d.spec())) {
                        ranges.add(d.key() + " " + d.spec() + " -> " + spec
                                + Log.dim(" (" + p.dir.relativize(m.manifest.file) + ")"));
                        src = DepArgs.setSpec(src, d.section(), d.key().toString(), spec);
                    }
                }
                Fs.write(m.manifest.file, src);
            }
            String rootSrc = Fs.read(p.root.file);
            if (jpm) {
                String spec = JpmVersion.moved(p.root.jpmVersion, ReleaseAge.of(p.root, repo));
                if (!spec.equals(p.root.jpmVersion)) {
                    ranges.add("jpm " + p.root.jpmVersion + " -> " + spec
                            + Log.dim(" (" + p.dir.relativize(p.root.file) + ")"));
                    rootSrc = JsoncEdit.set(rootSrc, List.of(), "jpm", Jsonc.quote(spec));
                }
            }
            for (Manifest.ExtensionDecl d : p.root.declaredExtensions) {
                if (!only.isEmpty() && !only.contains(d.key().toString())) continue;
                if (pinned(d.key(), d.spec())) continue;
                String spec = DepArgs.latestSpec(repo, d.key(), ReleaseAge.of(p.root, repo), d.spec());
                if (!spec.equals(d.spec())) {
                    ranges.add(d.key() + " " + d.spec() + " -> " + spec
                            + Log.dim(" (" + p.dir.relativize(p.root.file) + ")"));
                    rootSrc = JsoncEdit.set(rootSrc, List.of("extensions"), d.key().toString(), Jsonc.quote(spec));
                }
            }
            Fs.write(p.root.file, rootSrc);
            p = Project.find(cwd);
        }
        if (onlyJpm && JpmVersion.exact(p.root.jpmVersion) != null) {
            if (ranges.isEmpty())
                Log.info(
                        latest
                                ? "Nothing changed: the project uses the newest jpm."
                                : "Nothing changed: the project names jpm " + p.root.jpmVersion
                                        + " exactly. `jpm update --latest jpm` moves it."
                );
            else summarize(ranges, List.of());
            return 0;
        }
        List<Install.Change> changes =
                Install.update(p, repo, new Install.Options(false, only.isEmpty(), only, false, extensionsOnly));
        summarize(ranges, changes);
        if (!p.root.declaredExtensions.isEmpty()) {
            ExtensionSet.buildNative(
                    p,
                    Install.run(p, new MavenRepo(p.repositories()), Install.Options.normal()),
                    NativeExtensions.standard()
            );
        }
        return 0;
    }

    private static void summarize(List<String> ranges, List<Install.Change> changes) {
        for (String r : ranges) Log.step("Changed", r);
        for (Install.Change c : changes) {
            String where = c.where() == null ? "" : Log.dim(" (" + c.where() + ")");
            if (c.before() == null) Log.step("Added", c.id() + " " + c.after() + where);
            else if (c.after() == null) Log.step("Removed", c.id() + " " + c.before() + where);
            else Log.step("Updated", c.id() + " " + c.before() + " -> " + c.after() + where);
        }
        if (ranges.isEmpty() && changes.isEmpty())
            Log.info("Nothing changed: every package is already the newest its range allows.");
        else if (!changes.isEmpty()) Log.step("Locked", Manifest.LOCK + ": " + counts(changes));
    }

    private static String counts(List<Install.Change> changes) {
        long added = changes.stream().filter(c -> c.before() == null).count();
        long removed = changes.stream().filter(c -> c.after() == null).count();
        long updated = changes.size() - added - removed;
        List<String> parts = new ArrayList<>();
        if (updated > 0) parts.add(updated + " updated");
        if (added > 0) parts.add(added + " added");
        if (removed > 0) parts.add(removed + " removed");
        return String.join(", ", parts);
    }

    private int check(Project p, Set<String> only, boolean extensionsOnly, boolean jpm, String apply) {
        int outdated = 0, newer = 0;
        if (jpm) {
            String spec = p.root.jpmVersion;
            ReleaseAge age = ReleaseAge.of(p.root, new MavenRepo(List.of()));
            String exact = JpmVersion.exact(spec);
            String have = JpmVersion.known(spec, JpmVersion.locked(p.lockFile()));
            String within = exact != null ? exact : JpmVersion.newest(spec, age);
            Version reach = Version.of(within);
            Version newest = JpmVersion.latest(JpmVersion.released(exact != null), age);
            boolean behind = !within.equals(have);
            boolean outside = newest != null && newest.compareTo(reach) > 0;
            if (behind || outside) {
                newer++;
                if (behind) outdated++;
                String current = have == null ? "?" : have;
                Log.step(
                        behind ? "Outdated" : "Up to date",
                        "jpm " + current + (behind ? " -> " + within : "") + Log.dim(" (this project's jpm)")
                );
                if (outside)
                    Log.info(
                            "  newer outside " + spec + ": " + newest + ". Run `jpm update --latest jpm` to move to it."
                    );
            }
            if (only.equals(Set.of(JpmVersion.ID)))
                return checked(outdated, newer, "This project's jpm is up to date.", apply);
        }
        Ctx c = open(false);
        c.repo().setRefreshMetadata(true);
        Map<String, Checked> found = new LinkedHashMap<>();
        for (Project.Module m : extensionsOnly ? List.<Project.Module>of() : c.project().modules) {
            for (Manifest.Dependency d : m.manifest.declaredDependencies()) {
                String key = d.key().toString();
                if (d.key().isWorkspace() || (!only.isEmpty() && !only.contains(key))) continue;
                Checked k = found.computeIfAbsent(key, x -> new Checked(
                        d.key(),
                        d.spec(),
                        d.target() == null && m.manifest.jvm()
                                ? c.graph().get(key)
                                : ResolveInputs.graphOf(c.graph(), m, d).get(key),
                        key,
                        new ArrayList<>()
                ));
                k.usedBy().add(m.name() + " " + d.scopeName());
            }
        }
        for (Manifest.ExtensionDecl d : c.project().root.declaredExtensions) {
            String key = d.key().toString();
            if (!only.isEmpty() && !only.contains(key)) continue;
            Graph ext = c.graph().extensions.get(d.name());
            found.put(
                    "extension " + key,
                    new Checked(d.key(), d.spec(), ext == null ? null : ext.get(key), d.name(), List.of("extension"))
            );
        }
        Map<Checked, GlobalExtensions.Available> newest = new LinkedHashMap<>();
        try (Log.Progress progress = Log.progress("Checking", "dependencies", found.size())) {
            for (Checked k : found.values()) {
                progress.item(k.key().toString());
                newest.put(k, GlobalExtensions.available(c.repo(), k.key(), k.spec(), k.locked()));
                progress.advance();
            }
        }
        for (Checked k : found.values()) {
            GlobalExtensions.Available a = newest.get(k);
            if (a.update() == null && a.outside() == null) continue;
            newer++;
            String current = GlobalExtensions.describe(k.locked());
            if (a.update() != null) {
                outdated++;
                Log.step(
                        "Outdated",
                        k.key() + " " + current + " -> " + a.update()
                                + Log.dim(" (" + String.join(", ", k.usedBy()) + ")")
                );
            } else {
                Log.step("Up to date", k.key() + " " + current + Log.dim(" (" + String.join(", ", k.usedBy()) + ")"));
            }
            if (a.outside() != null) {
                Log.info("  newer outside " + k.spec() + ": " + a.outside() + ". Run `jpm update --latest " + k.name()
                        + "` to move to it.");
            }
        }
        return checked(
                outdated,
                newer,
                extensionsOnly ? "All extensions are up to date." : "All dependencies and extensions are up to date.",
                apply
        );
    }

    private static int checked(int outdated, int newer, String upToDate, String apply) {
        if (newer == 0) Log.info(upToDate);
        if (outdated > 0)
            Log.info("Run `" + apply + "` to install " + (outdated == 1 ? "the update." : "the updates."));
        return 0;
    }

    private record Checked(DepKey key, String spec, Graph.Pkg locked, String name, List<String> usedBy) {
    }

    private static boolean pinned(DepKey key, String spec) {
        return key.isGit() && (spec.startsWith("#") || spec.matches("[0-9a-f]{7,40}"));
    }

    static String keyOf(Project p, String arg) {
        if (arg.equals(JpmVersion.ID)) return arg;
        for (Manifest.ExtensionDecl d : p.root.declaredExtensions) {
            if (d.name().equals(arg) || ("jpm-" + d.name()).equals(arg) || d.key().toString().equals(arg))
                return d.key().toString();
        }
        return DepArgs.parse(KnownExtensions.expand(arg)).key().toString();
    }
}
