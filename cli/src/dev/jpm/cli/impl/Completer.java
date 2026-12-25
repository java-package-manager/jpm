package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.license.Licenses;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.resolve.Lockfile;
import dev.jpm.toolchain.Jdk;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

public final class Completer {
    private Completer() {
    }

    public static final String COMMAND = "__complete";

    record Candidate(String value, String description) {
        Candidate(String value) {
            this(value, null);
        }
    }

    record Values(List<Candidate> candidates, boolean files) {
        static final Values NONE = new Values(List.of(), false);
        static final Values FILES = new Values(List.of(), true);

        static Values of(List<Candidate> candidates) {
            return new Values(candidates, false);
        }

        static Values words(List<String> words) {
            return of(words.stream().map(Candidate::new).toList());
        }

        Values withFiles() {
            return new Values(candidates, true);
        }
    }

    private static final List<String> GLOBAL =
            List.of("--verbose", "--quiet", "--color", "--offline", "--help", "--version");

    public static int run(Path cwd, List<String> args) {
        Log.configure(Log.Level.ERROR, Log.Color.NEVER);
        try {
            for (String line : lines(cwd, args)) Log.out(line);
        } catch (RuntimeException e) {
            Log.debug("completion failed: " + e);
        }
        return 0;
    }

    static List<String> lines(Path cwd, List<String> args) {
        if (args.size() < 2) return List.of();
        String program = args.getFirst();
        int n;
        try {
            n = Integer.parseInt(args.get(1));
        } catch (NumberFormatException e) {
            return List.of();
        }
        List<String> words = args.subList(2, args.size());
        if (n < 0 || n > words.size()) return List.of();
        List<String> before = new ArrayList<>(words.subList(0, n));
        String current = words.size() > n ? words.get(n) : "";
        Values v = complete(cwd, program, before, current);
        List<String> out = new ArrayList<>();
        if (v.files()) out.add(":files");
        Set<String> seen = new HashSet<>();
        for (Candidate c : v.candidates()) {
            if (!c.value().startsWith(current) || !seen.add(c.value())) continue;
            String d = c.description() == null ? "" : c.description().replaceAll("[\\t\\n\\r]+", " ").strip();
            if (d.length() > 80) d = d.substring(0, 79) + "…";
            out.add(d.isEmpty() ? c.value() : c.value() + "\t" + d);
        }
        return out;
    }

    static Values complete(Path cwd, String program, List<String> before, String current) {
        Command cmd;
        List<String> rest;
        if (program.equals("jvm")) {
            cmd = new JavaCommand(cwd);
            rest = before;
        } else if (program.equals("jpmx")) {
            cmd = new XCommand(cwd);
            rest = before;
        } else {
            if (before.isEmpty()) {
                if (current.startsWith("-")) return Values.words(GLOBAL);
                List<Candidate> out = new ArrayList<>();
                for (Command c : Commands.all(cwd)) {
                    String summary = c.usages().isEmpty() ? null : c.usages().getFirst().summary();
                    out.add(new Candidate(c.name(), summary));
                    for (String a : c.aliases()) out.add(new Candidate(a, summary));
                }
                ExtensionSet set = ExtensionSet.locked(cwd);
                out.addAll(commands(set));
                return Values.of(out);
            }
            int i = 0;
            while (i < before.size() && before.get(i).startsWith("-")) i++;
            if (i == before.size()) return complete(cwd, program, List.of(), current);
            cmd = Commands.find(cwd, before.get(i));
            if (cmd instanceof ExtensionCommand)
                return extension(ExtensionSet.locked(cwd), before.subList(i, before.size()), current);
            rest = before.subList(i + 1, before.size());
        }
        return cmd.complete(rest, current);
    }

    static List<Candidate> commands(ExtensionSet set) {
        List<Candidate> out = new ArrayList<>();
        for (InstalledExtension e : set.all) {
            for (Manifest.ExtensionCommand c : e.descriptor().commands()) {
                if (!c.name().contains(" ")) out.add(new Candidate(c.name(), c.description()));
                for (String a : c.aliases()) out.add(new Candidate(a, "runs every extension on it"));
            }
        }
        return out;
    }

    static Values extension(ExtensionSet set, List<String> words, String current) {
        Path cwd = set.cwd;
        Set<String> names = set.names();
        List<String> rest = new ArrayList<>(words.subList(1, words.size()));
        String name = ExtensionCommand.longest(names, words.getFirst(), rest);
        String typed = name != null ? name : String.join(" ", words);
        List<Candidate> subs = new ArrayList<>();
        if (rest.isEmpty() && !current.startsWith("-")) {
            for (String n : names) {
                if (n.startsWith(typed + " ") && !n.substring(typed.length() + 1).contains(" "))
                    subs.add(new Candidate(n.substring(typed.length() + 1)));
            }
        }
        if (name == null) return Values.of(subs);
        List<Manifest.ExtensionOption> declared = new ArrayList<>();
        List<Manifest.ExtensionArgument> arguments = List.of();
        ExtensionSet.Action action = set.command(name);
        if (action != null) {
            declared.addAll(action.command().options());
            arguments = action.command().arguments();
        } else {
            declared.addAll(Calls.union(set.alias(name)).values());
            declared.add(new Manifest.ExtensionOption(
                    "--fail-fast",
                    null,
                    false,
                    "Stop at the first action that fails",
                    List.of(),
                    null
            ));
            declared.add(new Manifest.ExtensionOption(
                    "--parallel",
                    null,
                    false,
                    "Run the actions at the same time",
                    List.of(),
                    null
            ));
        }
        Map<String, Manifest.ExtensionOption> options = Calls.lookup(declared);
        if (rest.contains("--")) return Values.FILES;
        String prev = rest.isEmpty() ? null : rest.getLast();
        if (prev != null && options.containsKey(prev) && options.get(prev).argument() != null)
            return kind(cwd, options.get(prev).argument());
        if (current.startsWith("-")) {
            List<Candidate> out = new ArrayList<>();
            for (Manifest.ExtensionOption o : declared) out.add(new Candidate(o.name(), o.description()));
            if (!current.startsWith("--")) {
                for (Manifest.ExtensionOption o : declared)
                    if (o.shortName() != null) out.add(new Candidate(o.shortName(), o.description()));
            }
            return Values.of(out);
        }
        int n = 0;
        for (int k = 0; k < rest.size(); k++) {
            String a = rest.get(k);
            if (options.containsKey(a) && options.get(a).argument() != null) k++;
            else if (!a.startsWith("-")) n++;
        }
        if (arguments.isEmpty()) return Values.of(subs);
        Manifest.ExtensionArgument arg =
                n < arguments.size() ? arguments.get(n) : arguments.getLast().repeatable() ? arguments.getLast() : null;
        if (arg == null) return Values.of(subs);
        Values v = kind(cwd, arg.argument());
        List<Candidate> all = new ArrayList<>(subs);
        all.addAll(v.candidates());
        return new Values(all, v.files());
    }

    private static Values kind(Path cwd, String kind) {
        if (kind == null) return Values.NONE;
        return switch (kind) {
            case "module" -> modules(cwd);
            case "file", "dir" -> Values.FILES;
            default -> Values.NONE;
        };
    }

    static List<String> positional(Command cmd, List<String> rest) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < rest.size(); i++) {
            String a = rest.get(i);
            if (cmd.valueOptions().contains(a)) i++;
            else if (!a.startsWith("-")) out.add(a);
        }
        return out;
    }

    static <T> T quietly(Supplier<T> s, T fallback) {
        try {
            return s.get();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    static Project project(Path cwd) {
        return quietly(() -> Project.find(cwd), null);
    }

    static Project.Module here(Project p, Path cwd) {
        Project.Module m = p.moduleAt(cwd);
        return m != null ? m : p.rootModule();
    }

    static Values modules(Path cwd) {
        Project p = project(cwd);
        if (p == null) return Values.NONE;
        List<Candidate> out = new ArrayList<>();
        for (Project.Module m : p.modules)
            out.add(new Candidate(m.name(), p.dir.relativize(m.dir).toString().replace('\\', '/')));
        return Values.of(out);
    }

    static Values scripts(Path cwd) {
        Project p = project(cwd);
        if (p == null) return Values.NONE;
        Map<String, String> all = new LinkedHashMap<>(here(p, cwd).manifest.scripts);
        p.root.scripts.forEach(all::putIfAbsent);
        return Values.of(all.entrySet().stream().map(e -> new Candidate(e.getKey(), e.getValue())).toList());
    }

    static Values entries(Path cwd) {
        Project p = project(cwd);
        if (p == null) return Values.NONE;
        return Values.of(here(p, cwd)
                .manifest.mains.entrySet()
                .stream()
                .map(e -> new Candidate(e.getKey(), e.getValue()))
                .toList());
    }

    static Values dependencies(Path cwd) {
        Project p = project(cwd);
        if (p == null) return Values.NONE;
        List<Candidate> out = new ArrayList<>();
        for (Manifest.Dependency d : here(p, cwd).manifest.declaredDependencies()) {
            out.add(new Candidate(
                    d.key().toString(),
                    d.spec()
                            + (d.target() == null && d.scope() == Manifest.Scope.RUNTIME
                                    ? ""
                                    : " (" + d.scopeName() + ")")
            ));
        }
        return Values.of(out);
    }

    static Values lockedPackages(Path cwd) {
        Project p = project(cwd);
        if (p == null) return Values.NONE;
        List<Candidate> out = new ArrayList<>(dependencies(cwd).candidates());
        Path lock = p.lockFile();
        if (Files.isRegularFile(lock)) {
            Graph g = quietly(() -> Lockfile.read(lock).graph, null);
            if (g != null) {
                for (Graph.Pkg pkg : g.pkgs.values()) out.add(new Candidate(pkg.id, pkg.version));
                for (Graph target : g.targets.values())
                    for (Graph.Pkg pkg : target.pkgs.values())
                        if (g.get(pkg.id) == null) out.add(new Candidate(pkg.id, pkg.version));
            }
        }
        return Values.of(out);
    }

    static Values profiles(Path cwd) {
        Project p = project(cwd);
        List<Candidate> out = new ArrayList<>(List.of(new Candidate("release", "what --release uses")));
        if (p == null) return Values.of(out);
        for (Project.Module m : p.modules) {
            for (String hook : m.manifest.hooks.keySet()) {
                int colon = hook.indexOf(':');
                if (colon > 0) out.add(new Candidate(hook.substring(colon + 1)));
            }
        }
        return Values.of(out);
    }

    static Values licenses() {
        return Values.of(quietly(
                () -> Licenses.all().values().stream()
                        .filter(l -> !l.deprecated())
                        .map(l -> new Candidate(l.id(), l.name()))
                        .toList(),
                List.of()
        ));
    }

    static Values jdks(boolean onlyRemovable) {
        List<Candidate> out = new ArrayList<>();
        for (Jdk j : quietly(Jdk::discover, List.<Jdk>of())) {
            if (onlyRemovable && !j.managed()) continue;
            String origin = j.origin();
            out.add(new Candidate(j.name(), (origin != null ? origin + ": " : "") + j.folder()));
        }
        return Values.of(out);
    }

    static Values installable(String current) {
        List<String> lts = List.of("25", "21", "17", "11", "8");
        List<Candidate> out = new ArrayList<>();
        int dash = current.lastIndexOf('-');
        if (dash > 0) {
            String dist = current.substring(0, dash);
            for (String v : lts) out.add(new Candidate(dist + "-" + v));
            return Values.of(out);
        }
        for (String v : lts) out.add(new Candidate(v, "the newest Temurin " + v));
        for (String d : List.of(
                "temurin",
                "zulu",
                "corretto",
                "liberica",
                "microsoft",
                "sap_machine",
                "semeru",
                "oracle",
                "graalvm",
                "oracle-graalvm",
                "mandrel",
                "jetbrains"
        )) {
            out.add(new Candidate(d + "-" + lts.get(1)));
        }
        return Values.of(out);
    }
}
