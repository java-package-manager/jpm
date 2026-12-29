package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.cli.Main;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.resolve.KnownExtensions;
import dev.jpm.util.Exec;
import dev.jpm.util.JpmException;
import dev.jpm.util.Self;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

final class ExtensionCommand extends Command {
    static final int UNKNOWN = 127;
    static final int NOTHING_TO_DO = 3;
    private static final String SKIP_REQUIRES = "JPM_SKIP_REQUIRES";

    private final String cmd;

    ExtensionCommand(Path cwd, String cmd) {
        super(cwd);
        this.cmd = cmd;
    }

    @Override
    String name() {
        return cmd;
    }

    @Override
    List<Usage> usages() {
        return List.of();
    }

    @Override
    int run(List<String> args) {
        if (cmd.equals("schema")) {
            throw new JpmException("jpm schema was removed in jpm 0.12", 2).withHint("editors use the schema at "
                    + Manifest.versionedSchemaUrl(Main.VERSION) + " (or ask jpm over its protocol, schema/manifest)");
        }
        if (!cmd.matches("[a-z0-9][a-z0-9-]*")) throw unknown(cmd);
        ExtensionSet set = ExtensionSet.forCall(cwd, project(cwd));
        if (!set.adds(cmd)) throw unknown(cmd);
        return call(set, cmd, args);
    }

    static int call(ExtensionSet set, String cmd, List<String> args) {
        Path cwd = set.cwd;
        Project project = set.project;
        boolean help = helpAsked(args);
        List<String> rest = new ArrayList<>(args);
        String name = longest(set.names(), cmd, rest);
        if (name == null) {
            List<String> subs = set.names().stream().filter(n -> n.startsWith(cmd + " ")).toList();
            String list = String.join(", ", subs.stream().map(s -> "`" + set.program + s + "`").toList());
            if (help) {
                Log.out(set.program + cmd + " has the subcommands " + list);
                return 0;
            }
            throw new JpmException(set.program + cmd + " needs a subcommand: " + list, 2);
        }
        set.check();
        ExtensionSet.Action action = set.command(name);
        if (action != null) {
            if (help) {
                Log.print(help(set.program, action));
                return 0;
            }
            List<String> passed = Calls.validate(set.program, action.command(), rest);
            TargetSupport.requirePublishable(project, List.of(action), passed);
            int code = requires(cwd, set.combine(List.of(action)));
            if (code != 0) return code;
            InstalledExtension.Launch launch = action.extension().launch(action.command().run(), passed);
            return Exec.inherit(cwd, launch.command(), with(env(cwd, project), launch));
        }
        ExtensionSet.Alias alias = set.alias(name);
        AliasMemory.warn(cwd, project, set.program, alias);
        if (help) {
            Log.print(help(set.program, alias));
            return 0;
        }
        return runAlias(set, alias, rest);
    }

    private static boolean helpAsked(List<String> args) {
        for (String a : args) {
            if (a.equals("--")) return false;
            if (a.equals("--help") || a.equals("-h")) return true;
        }
        return false;
    }

    static Project project(Path cwd) {
        try {
            return Project.find(cwd);
        } catch (JpmException e) {
            Log.debug("no project for this call: " + e.getMessage());
            return null;
        }
    }

    static String longest(Set<String> names, String first, List<String> rest) {
        String name = names.contains(first) ? first : null;
        String prefix = first;
        int used = 0;
        for (int i = 0; i < rest.size() && !rest.get(i).startsWith("-"); i++) {
            prefix = prefix + " " + rest.get(i);
            String p = prefix;
            if (names.contains(p)) {
                name = p;
                used = i + 1;
            } else if (names.stream().noneMatch(n -> n.startsWith(p + " "))) {
                break;
            }
        }
        if (name != null) rest.subList(0, used).clear();
        return name;
    }

    private JpmException unknown(String cmd) {
        KnownExtensions.Known known = KnownExtensions.named(cmd).orElse(null);
        List<InstalledExtension> global = ExtensionSet.global(cwd, null, false).providers(cmd);
        if (!global.isEmpty()) {
            String add = String.join(" ", global.stream().map(e -> known != null ? cmd : e.key().toString()).toList());
            return new JpmException(
                    "Unknown command \"" + cmd + "\": only a global extension adds it ("
                            + String.join(", ", global.stream().map(InstalledExtension::id).toList()) + ")",
                    UNKNOWN
            )
                    .withHint("run the global one with `jpm x " + cmd + "`, or add it to a project with `jpm add " + add
                            + "`");
        }
        if (known != null) {
            return new JpmException(
                    "Unknown command \"" + cmd + "\": it is the extension " + known.dependency()
                            + ", which is not installed",
                    UNKNOWN
            )
                    .withHint(
                            project(cwd) != null
                                    ? "add it to the project with `jpm add " + cmd + "`"
                                    : "there is no project here to add it to; `jpm x " + cmd + "` runs it without one"
                    );
        }
        List<KnownExtensions.Known> on = KnownExtensions.onAlias(cmd);
        if (!on.isEmpty()) {
            return new JpmException(
                    "Unknown command \"" + cmd + "\": no installed extension is on the alias " + cmd,
                    UNKNOWN
            )
                    .withHint("extensions that are: "
                            + String.join(
                                    ", ",
                                    on.stream().map(k -> k.name() + " (`jpm add " + k.name() + "`)").toList()
                            ));
        }
        return new JpmException("Unknown command \"" + cmd + "\"", UNKNOWN).withHint(
                "run `jpm help`, or add an extension that provides it" + " to the project with `jpm add <dependency>`"
        );
    }

    private static int requires(Path cwd, List<ExtensionSet.Required> required) {
        if ("1".equals(System.getenv(SKIP_REQUIRES))) {
            Log.debug("the caller ran what is required already (" + SKIP_REQUIRES + ")");
            return 0;
        }
        for (ExtensionSet.Required r : required) {
            Log.debug("required: jpm " + r.line());
            List<String> line = new ArrayList<>(List.of(r.command()));
            line.addAll(r.args());
            Integer pinned = PinnedJpm.delegate(cwd, r.command(), r.args(), line);
            int code = pinned != null ? pinned : Commands.find(cwd, r.command()).run(new ArrayList<>(r.args()));
            if (code != 0) return code;
        }
        return 0;
    }

    private static int runAlias(ExtensionSet set, ExtensionSet.Alias alias, List<String> args) {
        Path cwd = set.cwd;
        Project project = set.project;
        String called = set.program + alias.name();
        boolean failFast = false, parallel = false, passthrough = false;
        List<String> rest = new ArrayList<>();
        for (String a : args) {
            if (!passthrough && a.equals("--fail-fast")) failFast = true;
            else if (!passthrough && a.equals("--parallel")) parallel = true;
            else {
                if (a.equals("--")) passthrough = true;
                rest.add(a);
            }
        }
        List<ExtensionSet.Action> actions = alias.actions();
        Map<ExtensionSet.Action, List<String>> passed = Calls.validateAlias(set.program, alias, rest);
        if (parallel) {
            List<String> serial = actions.stream()
                    .filter(a -> !a.command().parallel())
                    .map(ExtensionSet.Action::id)
                    .toList();
            if (!serial.isEmpty()) {
                throw new JpmException(
                        "--parallel needs every action on `" + called
                                + "` to declare \"parallel\": true, and " + String.join(", ", serial)
                                + (serial.size() == 1 ? " does" : " do") + " not",
                        2
                );
            }
        }
        TargetSupport.requirePublishable(project, actions, rest);
        int code = requires(cwd, set.combine(actions));
        if (code != 0) return code;
        Map<String, String> env = env(cwd, project);
        List<String> failed = new ArrayList<>();
        boolean any = false;
        if (parallel) {
            ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, actions.size()));
            try {
                List<Future<Output>> futures = new ArrayList<>();
                for (ExtensionSet.Action a : actions) {
                    InstalledExtension.Launch launch = a.extension().launch(a.command().run(), passed.get(a));
                    futures.add(pool.submit(() -> Output.of(cwd, launch.command(), with(env, launch), null)));
                }
                for (int i = 0; i < actions.size(); i++) {
                    Output o = futures.get(i).get();
                    any |= o.print(header(set.program, actions.get(i)));
                    if (o.exit != 0) failed.add(actions.get(i).id() + " (exit " + o.exit + ")");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 130;
            } catch (ExecutionException e) {
                throw e.getCause() instanceof RuntimeException r ? r : new JpmException(String.valueOf(e.getCause()));
            } finally {
                pool.shutdownNow();
            }
        } else {
            for (int i = 0; i < actions.size(); i++) {
                ExtensionSet.Action a = actions.get(i);
                InstalledExtension.Launch launch = a.extension().launch(a.command().run(), passed.get(a));
                Output o = Output.of(cwd, launch.command(), with(env, launch), header(set.program, a));
                any |= o.printed;
                if (o.exit == 0) continue;
                failed.add(a.id() + " (exit " + o.exit + ")");
                if (failFast && i + 1 < actions.size()) {
                    Log.info("--fail-fast: "
                            + String.join(
                                    ", ",
                                    actions.subList(i + 1, actions.size())
                                            .stream()
                                            .map(ExtensionSet.Action::id)
                                            .toList()
                            ) + " did not run");
                    break;
                }
            }
        }
        if (!failed.isEmpty()) {
            Log.error(called + ": " + String.join(", ", failed) + " failed");
            return 1;
        }
        if (!any) {
            Log.info(
                    actions.isEmpty()
                            ? "Nothing ran: no installed extension is on `" + called + "`"
                            : "Nothing to do: no extension on `" + called + "` had anything to do for this call ("
                                    + String.join(", ", actions.stream().map(ExtensionSet.Action::id).toList()) + ")"
            );
            return NOTHING_TO_DO;
        }
        return 0;
    }

    private static String header(String program, ExtensionSet.Action a) {
        return program + a.command().name() + Log.dim(" (" + a.id() + ")");
    }

    static final class Output {
        final List<String[]> lines = new ArrayList<>();
        int exit;
        boolean printed;

        static Output of(Path cwd, List<String> cmd, Map<String, String> env, String header) {
            Output o = new Output();
            o.run(cwd, cmd, env, header);
            return o;
        }

        private void run(Path cwd, List<String> cmd, Map<String, String> env, String header) {
            Log.debug("$ " + String.join(" ", cmd));
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectInput(ProcessBuilder.Redirect.INHERIT);
            pb.directory(cwd.toFile());
            pb.environment().remove("JPM_AS");
            pb.environment().putAll(env);
            try {
                Process p = Exec.startOwned(pb);
                Thread err = new Thread(() -> pump(p.getErrorStream(), true, header));
                err.start();
                pump(p.getInputStream(), false, header);
                err.join();
                exit = p.waitFor();
            } catch (IOException e) {
                throw JpmException.io("Could not run " + cmd.getFirst(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exit = 130;
            }
        }

        private void pump(InputStream in, boolean stderr, String header) {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (this) {
                        if (header == null) {
                            lines.add(new String[]{stderr ? "err" : "out", line});
                            continue;
                        }
                        if (!printed) Log.step("Running", header);
                        printed = true;
                        emit(stderr, line);
                    }
                }
            } catch (IOException e) {
                Log.debug("reading an extension's output: " + e.getMessage());
            }
        }

        boolean print(String header) {
            if (lines.isEmpty()) return false;
            Log.step("Running", header);
            for (String[] l : lines) emit(l[0].equals("err"), l[1]);
            printed = true;
            return true;
        }

        private static void emit(boolean stderr, String line) {
            if (stderr) Log.tool(line);
            else Log.out(line);
        }
    }

    static String help(String program, ExtensionSet.Action a) {
        Manifest.ExtensionCommand c = a.command();
        StringBuilder out = new StringBuilder("Usage: ").append(program).append(c.name());
        if (!c.options().isEmpty()) out.append(" [options]");
        for (Manifest.ExtensionArgument arg : c.arguments()) {
            String n = "<" + arg.name() + ">" + (arg.repeatable() ? "..." : "");
            out.append(' ').append(arg.required() ? n : "[" + n + "]");
        }
        out.append("\n\n");
        if (c.description() != null) out.append(c.description()).append("\n\n");
        out.append("From ").append(a.id()).append(" (").append(a.extension().source()).append(")");
        if (!c.aliases().isEmpty())
            out.append("; also runs as ")
                    .append(String.join(", ", c.aliases().stream().map(x -> "`" + program + x + "`").toList()));
        out.append(".\n");
        if (!c.requires().isEmpty())
            out.append("Runs first: ")
                    .append(String.join(", ", c.requires().stream().map(x -> "`jpm " + x + "`").toList()))
                    .append(".\n");
        if (!c.arguments().isEmpty()) {
            out.append("\nArguments:\n");
            for (Manifest.ExtensionArgument arg : c.arguments())
                out.append(row("<" + arg.name() + ">", arg.description()));
        }
        if (!c.options().isEmpty()) {
            out.append("\nOptions:\n");
            boolean shorts = c.options().stream().anyMatch(o -> o.shortName() != null);
            for (Manifest.ExtensionOption o : c.options())
                out.append(row(option(o, o.shortName(), shorts), o.description()));
        }
        return out.toString();
    }

    static String help(String program, ExtensionSet.Alias alias) {
        StringBuilder out = new StringBuilder("Usage: ")
                .append(program)
                .append(alias.name())
                .append(" [options]\n\n");
        if (alias.actions().isEmpty()) out.append("No installed extension runs on it");
        else
            out.append("Runs, in this order: ").append(String.join(
                    ", ",
                    alias.actions().stream()
                            .map(a -> "`" + program + a.command().name() + "` (" + a.id() + ")")
                            .toList()
            ));
        out.append(".\n");
        for (ExtensionSet.Excluded x : alias.excluded())
            out.append("Leaves out ")
                    .append(x.action().id())
                    .append(": ")
                    .append(x.reason())
                    .append(".\n");
        out.append("\nOptions:\n");
        Map<String, Manifest.ExtensionOption> union = new LinkedHashMap<>();
        Map<String, List<String>> who = new LinkedHashMap<>();
        for (ExtensionSet.Action a : alias.actions()) {
            for (Manifest.ExtensionOption o : a.command().options()) {
                union.putIfAbsent(o.name(), o);
                who.computeIfAbsent(o.name(), k -> new ArrayList<>()).add(a.id());
            }
        }
        Map<String, Manifest.ExtensionOption> withShorts = Calls.union(alias);
        boolean shorts = withShorts.values().stream().anyMatch(o -> o.shortName() != null);
        String pad = shorts ? "    " : "";
        for (Manifest.ExtensionOption o : union.values()) {
            String d = o.description() == null ? "" : o.description() + " ";
            out.append(row(
                    option(o, withShorts.get(o.name()).shortName(), shorts),
                    d + "(" + String.join(", ", who.get(o.name())) + ")"
            ));
        }
        out.append(row(pad + "--fail-fast", "Stop at the first action that fails"));
        out.append(row(pad + "--parallel", "Run the actions at the same time, each one's output printed as a block"));
        return out.toString();
    }

    private static String option(Manifest.ExtensionOption o, String shortName, boolean shorts) {
        String prefix = shortName != null ? shortName + ", " : shorts ? "    " : "";
        return prefix + o.name() + (o.argument() == null ? "" : " <" + o.argument() + ">")
                + (o.repeatable() ? "..." : "");
    }

    private static String row(String left, String right) {
        String l = "  " + left;
        if (right == null || right.isEmpty()) return l + "\n";
        return l.length() >= 30
                ? l + "\n" + " ".repeat(30) + right + "\n"
                : l + " ".repeat(30 - l.length()) + right + "\n";
    }

    static int launch(Path cwd, Project project, InstalledExtension e, List<String> run, Map<String, String> extraEnv) {
        InstalledExtension.Launch launch = e.launch(run, List.of());
        Map<String, String> env = with(env(cwd, project), launch);
        env.putAll(extraEnv);
        return Exec.inherit(cwd, launch.command(), env);
    }

    static InstalledExtension.Launch prepared(Path cwd, Project project, InstalledExtension e, List<String> run) {
        InstalledExtension.Launch launch = e.launch(run, List.of());
        return new InstalledExtension.Launch(launch.command(), with(env(cwd, project), launch));
    }

    private static Map<String, String> with(Map<String, String> env, InstalledExtension.Launch launch) {
        Map<String, String> out = new LinkedHashMap<>(env);
        out.putAll(launch.env());
        return out;
    }

    static Map<String, String> env(Path cwd, Project p) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("JPM_EXE", Self.exe());
        env.put("JPM_VERSION_OF_JPM", Main.VERSION);
        env.putAll(Log.childEnv());
        if (System.getenv(SKIP_REQUIRES) != null) env.put(SKIP_REQUIRES, "0");
        if (p == null) {
            env.put("JPM_PROJECT_DIR", cwd.toString());
            return env;
        }
        Project.Module m = p.moduleAt(cwd) != null ? p.moduleAt(cwd) : p.rootModule();
        env.put("JPM_PROJECT_DIR", p.dir.toString());
        env.put("JPM_MODULE_DIR", m.dir.toString());
        env.put("JPM_MANIFEST", m.manifest.file.toString());
        env.put("JPM_CONFIG", Jsonc.write(m.manifest.root.value).replaceAll("\n\\s*", " "));
        env.put("JPM_NAME", m.name());
        env.put("JPM_VERSION", m.version());
        return env;
    }
}
