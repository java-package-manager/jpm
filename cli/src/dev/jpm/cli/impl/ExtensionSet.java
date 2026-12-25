package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.build.NativeExtensions;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Extensions;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.resolve.Lockfile;
import dev.jpm.util.JpmException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class ExtensionSet {
    record Action(InstalledExtension extension, Manifest.ExtensionCommand command) {
        String id() {
            return extension.id();
        }
    }

    record Excluded(Action action, String reason, boolean unintended, String other) {
    }

    record Alias(String name, List<Action> actions, List<Excluded> excluded) {
    }

    record Required(String command, List<String> args) {
        String line() {
            return args.isEmpty() ? command : command + " " + String.join(" ", args);
        }
    }

    static final String PROJECT = "jpm ";
    static final String GLOBAL = "jpm x ";

    final Path cwd;
    final Project project;
    final List<InstalledExtension> all;
    final String program;

    ExtensionSet(Path cwd, Project project, List<InstalledExtension> all) {
        this(cwd, project, all, PROJECT);
    }

    ExtensionSet(Path cwd, Project project, List<InstalledExtension> all, String program) {
        this.cwd = cwd;
        this.project = project;
        this.all = all;
        this.program = program;
    }

    static ExtensionSet load(Path cwd, Project p, Graph g) {
        return new ExtensionSet(cwd, p, p == null || g == null ? List.of() : InstalledExtension.ofProject(p, g));
    }

    static ExtensionSet global(Path cwd, Project p, boolean install) {
        return new ExtensionSet(cwd, p, InstalledExtension.global(install), GLOBAL);
    }

    static void buildNative(Project p, Graph g, NativeExtensions natives) {
        if (p.root.declaredExtensions.isEmpty() || !natives.enabled()) return;
        for (InstalledExtension e : InstalledExtension.ofProject(p, g)) e.buildNative(natives);
    }

    static void warnAboutSettings(Project p, Graph g) {
        if (p.root.declaredExtensions.isEmpty()) return;
        for (InstalledExtension e : InstalledExtension.ofProject(p, g)) warnAboutSettings(e);
    }

    static void warnAboutSettings(InstalledExtension e) {
        Manifest.ExtensionSettings settings = e.descriptor().settings();
        if (settings == null) return;
        String missing = e.missingSettingsSchema();
        if (missing != null) {
            Log.warn(e.id() + " declares the schema " + missing + " for " + settings.file()
                    + ", which is not a file of the extension; editors get no schema for it (report it to the "
                    + "extension's author)");
        }
        if (e.descriptor().checks().isEmpty()) {
            Log.warn(e.id() + " declares the settings file " + settings.file()
                    + " but no check; jpm check cannot verify it (ADR 0026; report it to the extension's author)");
        }
    }

    static ExtensionSet forCall(Path cwd, Project p) {
        Graph g = p == null || p.root.declaredExtensions.isEmpty()
                ? null
                : Install.run(p, new MavenRepo(p.repositories()), Install.Options.normal());
        return load(cwd, p, g);
    }

    static ExtensionSet locked(Path cwd) {
        Project p = Completer.project(cwd);
        Graph g = null;
        if (p != null && Files.isRegularFile(p.lockFile())) {
            Lockfile lock = Completer.quietly(() -> Lockfile.read(p.lockFile()), null);
            if (lock != null) g = lock.graph;
        }
        List<InstalledExtension> own = new ArrayList<>();
        if (p != null && g != null) {
            for (Manifest.ExtensionDecl d : p.root.declaredExtensions) {
                Graph eg = g.extensions.get(d.name());
                InstalledExtension e = eg == null
                        ? null
                        : Completer.quietly(
                                () -> InstalledExtension.load(
                                        Extensions.project(p, d),
                                        eg,
                                        d.key(),
                                        d.spec(),
                                        "project",
                                        0
                                ),
                                null
                        );
                if (e != null) own.add(e);
            }
        }
        return new ExtensionSet(cwd, p, own);
    }

    Action command(String name) {
        for (InstalledExtension e : all) {
            Manifest.ExtensionCommand c = e.descriptor().command(name);
            if (c != null) return new Action(e, c);
        }
        return null;
    }

    List<Action> onAlias(String name) {
        List<Action> out = new ArrayList<>();
        for (InstalledExtension e : all) {
            for (Manifest.ExtensionCommand c : e.descriptor().commands()) {
                if (c.aliases().contains(name)) out.add(new Action(e, c));
            }
        }
        return out;
    }

    boolean adds(String first) {
        return names().stream().anyMatch(n -> n.equals(first) || n.startsWith(first + " "));
    }

    List<InstalledExtension> providers(String first) {
        return all.stream()
                .filter(e -> new ExtensionSet(cwd, project, List.of(e)).adds(first))
                .toList();
    }

    Set<String> names() {
        Set<String> out = new LinkedHashSet<>();
        for (InstalledExtension e : all) {
            for (Manifest.ExtensionCommand c : e.descriptor().commands()) {
                out.add(c.name());
                out.addAll(c.aliases());
            }
        }
        return out;
    }

    Alias alias(String name) {
        List<Action> candidates = onAlias(name);
        List<Action> in = new ArrayList<>();
        List<Excluded> out = new ArrayList<>();
        for (Action a : candidates) {
            String broken = null;
            for (Action b : candidates) {
                if (b.id().equals(a.id())) continue;
                if (breaks(a.command(), b.id())) broken = b.id();
            }
            if (broken != null) out.add(new Excluded(a, "it declares that it breaks " + broken, false, broken));
        }
        for (Action a : candidates) {
            if (out.stream().anyMatch(x -> x.action().equals(a))) continue;
            Excluded clash = null;
            for (Action b : in) {
                for (Manifest.ExtensionOption o : a.command().options()) {
                    Manifest.ExtensionOption theirs = b.command().option(o.name());
                    if (theirs != null && (theirs.argument() == null) != (o.argument() == null)) {
                        clash = new Excluded(
                                a,
                                "its option " + o.name()
                                        + (o.argument() == null ? " takes no value and " : " takes a value and ")
                                        + b.id() + "'s " + (theirs.argument() == null ? "does not" : "does"),
                                true,
                                b.id()
                        );
                        break;
                    }
                    String word = o.shortName() != null ? o.shortName() : o.name().startsWith("--") ? null : o.name();
                    Manifest.ExtensionOption other = word == null ? null : meaning(b.command(), word);
                    if (other != null && !other.name().equals(o.name())) {
                        String reason = word.equals(o.name())
                                ? "its option " + word + " is " + b.id() + "'s short form of " + other.name()
                                : "its " + word + " means " + o.name() + " and " + b.id() + "'s means " + other.name();
                        clash = new Excluded(a, reason, true, b.id());
                        break;
                    }
                }
                if (clash != null) break;
            }
            if (clash != null) out.add(clash);
            else in.add(a);
        }
        return new Alias(name, in, out);
    }

    private static Manifest.ExtensionOption meaning(Manifest.ExtensionCommand c, String word) {
        for (Manifest.ExtensionOption o : c.options())
            if (o.name().equals(word) || word.equals(o.shortName())) return o;
        return null;
    }

    private static boolean breaks(Manifest.ExtensionCommand c, String id) {
        if (c.breaks().contains(id)) return true;
        for (Manifest.ExtensionOption o : c.options())
            if (o.breaks().contains(id)) return true;
        return false;
    }

    static Set<String> builtIns(Path cwd) {
        Set<String> out = new LinkedHashSet<>();
        for (Command c : Commands.all(cwd)) {
            out.add(c.name());
            out.addAll(c.aliases());
        }
        return out;
    }

    List<JpmException> problems() {
        List<JpmException> out = new ArrayList<>();
        Set<String> builtIns = builtIns(cwd);
        String remove = "remove one of them (`" + (program.equals(PROJECT) ? "jpm remove" : "jpm remove -g") + "`)";
        Map<String, InstalledExtension> commands = new LinkedHashMap<>();
        Map<String, InstalledExtension> aliases = new LinkedHashMap<>();
        for (InstalledExtension e : all) {
            for (Manifest.ExtensionCommand c : e.descriptor().commands()) {
                for (String a : c.aliases()) {
                    if (builtIns.contains(a))
                        out.add(at(e, c, e.id() + ": the alias \"" + a + "\" is a built-in jpm command"));
                    aliases.putIfAbsent(a, e);
                }
            }
        }
        for (InstalledExtension e : all) {
            for (Manifest.ExtensionCommand c : e.descriptor().commands()) {
                if (builtIns.contains(c.name().split(" ")[0])) {
                    out.add(at(
                            e,
                            c,
                            e.id() + ": \"" + c.name() + "\" is a built-in jpm command, so no extension can add it"
                    ));
                    continue;
                }
                InstalledExtension other = commands.putIfAbsent(c.name(), e);
                if (other != null) {
                    out.add(
                            new JpmException("`" + program + c.name() + "` is a command of both " + other.id()
                                    + " and " + e.id() + ", so they cannot be installed together")
                                    .withHint(remove)
                    );
                }
                InstalledExtension aliased = aliases.get(c.name());
                if (aliased != null) {
                    out.add(
                            new JpmException("`" + program + c.name() + "` is a command of " + e.id()
                                    + " and an alias of " + aliased.id() + ", so they cannot be installed together")
                                    .withHint(remove)
                    );
                }
                for (String r : c.requires()) {
                    try {
                        required(r);
                    } catch (JpmException ex) {
                        out.add(at(e, c, e.id() + ": " + ex.getMessage()));
                    }
                }
            }
        }
        if (!out.isEmpty()) return out;
        for (String a : aliases.keySet()) {
            try {
                combine(alias(a).actions());
            } catch (JpmException ex) {
                out.add(ex);
            }
        }
        return out;
    }

    private static JpmException at(InstalledExtension e, Manifest.ExtensionCommand c, String msg) {
        return JpmException.at(e.descriptor().file(), c.line(), msg);
    }

    void check() {
        List<JpmException> p = problems();
        if (!p.isEmpty()) throw p.getFirst();
    }

    Required required(String line) {
        List<String> words = new ArrayList<>(List.of(line.strip().split("\\s+")));
        String name = words.removeFirst();
        Command c = Commands.find(cwd, name);
        if (c instanceof ExtensionCommand)
            throw new JpmException("requires \"" + line + "\", but " + name + " is not a built-in jpm command");
        for (int i = 0; i < words.size(); i++) {
            String w = words.get(i);
            if (!w.startsWith("-") && !(i > 0 && c.valueOptions().contains(words.get(i - 1)))) {
                throw new JpmException(
                        "requires \"" + line + "\": a required command takes options only, not \"" + w + "\""
                );
            }
        }
        return new Required(c.name(), List.copyOf(words));
    }

    List<Required> combine(List<Action> actions) {
        Map<String, Map<String, String>> byCommand = new LinkedHashMap<>();
        Map<String, String> from = new LinkedHashMap<>();
        for (Action a : actions) {
            for (String line : a.command().requires()) {
                Required r = required(line);
                Command c = Commands.find(cwd, r.command());
                Map<String, String> opts = byCommand.computeIfAbsent(r.command(), k -> new LinkedHashMap<>());
                for (int i = 0; i < r.args().size(); i++) {
                    String o = r.args().get(i), v = null;
                    int eq = o.indexOf('=');
                    if (eq > 0) {
                        v = o.substring(eq + 1);
                        o = o.substring(0, eq);
                    } else if (c.valueOptions().contains(o) && i + 1 < r.args().size()) {
                        v = r.args().get(++i);
                    }
                    String key = r.command() + " " + o;
                    if (opts.containsKey(o) && !Objects.equals(opts.get(o), v)) {
                        throw new JpmException(from.get(key) + " requires `jpm " + r.command() + " " + o
                                + (opts.get(o) == null ? "" : " " + opts.get(o)) + "` and " + a.id()
                                + " `jpm " + r.command() + " " + o + (v == null ? "" : " " + v)
                                + "`, which cannot run as one")
                                .withHint("this is a conflict between their manifests; report it to their authors");
                    }
                    opts.put(o, v);
                    from.putIfAbsent(key, a.id());
                }
            }
        }
        List<Required> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> e : byCommand.entrySet()) {
            List<String> args = new ArrayList<>();
            for (Map.Entry<String, String> o : e.getValue().entrySet()) {
                args.add(o.getKey());
                if (o.getValue() != null) args.add(o.getValue());
            }
            out.add(new Required(e.getKey(), List.copyOf(args)));
        }
        return out;
    }
}
