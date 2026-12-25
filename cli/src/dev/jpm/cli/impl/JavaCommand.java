package dev.jpm.cli.impl;

import dev.jpm.BuildConfig;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.json.JsoncEdit;
import dev.jpm.toolchain.DebugSymbols;
import dev.jpm.toolchain.Foojay;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.util.Strings;
import dev.jpm.version.Version;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public final class JavaCommand extends Command {
    private final String self = "jvm";

    public JavaCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "jvm";
    }

    @Override
    List<String> aliases() {
        return List.of("java");
    }

    @Override
    List<Usage> usages() {
        return List.of(
                new Usage(
                        Group.TOOLCHAIN,
                        "jvm use <java> [--project]",
                        "Choose the JDK `java` runs outside projects, or the project's \"java\"",
                        "Choose the JDK that `java` runs outside projects (shims in `~/.jpm/bin`); `--project` sets "
                                + "`\"java\"` in the"
                                + " manifest instead. Installs it if needed. `jvm …`, `jpm jvm …` and `jpm java …` are "
                                + "the same commands"
                ),
                new Usage(Group.TOOLCHAIN, "jvm current", "Show which JDK `java` runs here, and why"),
                new Usage(
                        Group.TOOLCHAIN,
                        "jvm list [--available]",
                        "List installed JDKs, or what can be installed",
                        "Installed JDKs (`*` marks what `java` runs here), or what can be installed (`--available "
                                + "[vendor]`)"
                ),
                new Usage(
                        Group.TOOLCHAIN,
                        "jvm install <java> [--debug-symbols]",
                        "Install a JDK or GraalVM (21, temurin-17, graalvm-21, ...)",
                        "Install a JDK or GraalVM into `~/.jpm/jdks` (`21`, `temurin-17`, `graalvm-21`, ...); "
                                + "`--debug-symbols`"
                                + " adds the vendor's native debug symbols for debuggers and profilers"
                ),
                new Usage(Group.TOOLCHAIN, "jvm remove <java>", "Remove a JDK jpm installed"),
                new Usage(Group.TOOLCHAIN, "jvm exec [java] <cmd>", "Run one command with a JDK")
        );
    }

    @Override
    List<String> flags() {
        return List.of(
                "list",
                "install",
                "remove",
                "use",
                "current",
                "exec",
                "setup",
                "--available",
                "--debug-symbols",
                "--project",
                "--unset",
                "--remove",
                "--no-shims"
        );
    }

    public static final String JVM_HELP = """
            jvm - install JDKs and GraalVM and choose which one `java` runs.

            Usage: jvm <command>
              use <java>                      Make it the default for java, javac, ... outside projects
              use --project <java>            Set "java" in this project's project.jsonc instead
              current                         Show which JDK `java` runs here, and why
              install <java...>               Install JDKs into ~/.jpm/jdks
              install --debug-symbols <java>  Also add the JDK's native debug symbols (gdb, perf, async-profiler);
                                              on an installed JDK, adds just them
              remove <java...>                Remove JDKs that jpm installed (by name, folder or path)
              list [--available [vendor]]     List installed JDKs, or what can be installed
              exec [java] <command...>        Run one command with a JDK (java is implied for -jar, .jar, -version)
              env <java>                      Print exports for this shell only: eval "$(jvm env 21)"
              home [java]                     Print the home directory of a JDK
              setup [--remove]                Create (or remove) the shims, keep ~/.jpm/bin first on PATH, set up tab completion

            How `java` is chosen (the shims in ~/.jpm/bin, first on PATH):
              1. inside a jpm project: its "java"     2. the default from `jvm use`
              3. otherwise the java that comes next on PATH, unchanged

            <java> is a version or vendor-version: 21, 21.0.5, temurin-17, zulu-21, graalvm-21, oracle-graalvm-21.
            Missing JDKs are installed automatically (set JPM_NO_INSTALL to turn that off).
            """;

    @Override
    List<String> valueOptions() {
        return List.of();
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        if (positional.isEmpty()) {
            return Completer.Values.words(
                    List.of("use", "current", "install", "remove", "list", "exec", "env", "home", "setup", "help")
            );
        }
        boolean first = positional.size() == 1;
        return switch (positional.getFirst()) {
            case "install", "i", "add" -> Completer.installable(current);
            case "remove", "rm", "uninstall" -> Completer.jdks(true);
            case "use", "home", "env" -> first ? Completer.jdks(false) : Completer.Values.NONE;
            case "current", "which" -> first ? Completer.Values.words(Shims.TOOLS) : Completer.Values.NONE;
            default -> Completer.Values.NONE;
        };
    }

    @Override
    Completer.Values complete(List<String> rest, String current) {
        int at = 0;
        while (at < rest.size() && rest.get(at).startsWith("-")) at++;
        String sub = at < rest.size() ? rest.get(at) : null;
        if (sub != null && List.of("exec", "run").contains(sub))
            return completeExec(rest.subList(at + 1, rest.size()), current);
        if (sub != null && current.startsWith("-")) {
            return Completer.Values.words(switch (sub) {
                case "list", "ls" -> List.of("--available");
                case "use" -> List.of("--project", "--unset");
                case "setup" -> List.of("--remove", "--no-shims");
                default -> List.<String>of();
            });
        }
        return super.complete(rest, current);
    }

    private static Completer.Values completeExec(List<String> after, String current) {
        if (after.isEmpty()) {
            if (current.startsWith("-")) return Completer.Values.NONE;
            List<Completer.Candidate> out = new ArrayList<>(Completer.jdks(false).candidates());
            for (String t : Shims.TOOLS) out.add(new Completer.Candidate(t));
            return new Completer.Values(out, true);
        }
        String spec = after.getFirst();
        int command = after.size() > 1 && after.get(1).equals("--") ? 2 : 1;
        if (!looksLikeSpec(spec) || after.size() > command || current.startsWith("-")) return Completer.Values.FILES;
        Jdk j = Completer.quietly(() -> Toolchain.find(JavaSpec.parse(spec)), null);
        return Completer.Values.words(j != null ? executables(j) : Shims.TOOLS).withFiles();
    }

    static List<String> executables(Jdk j) {
        try (var files = Files.list(j.home().resolve("bin"))) {
            return files.filter(f -> Files.isRegularFile(f) && Files.isExecutable(f))
                    .map(f -> f.getFileName().toString().replaceFirst("(?i)\\.(exe|cmd|bat)$", ""))
                    .sorted()
                    .distinct()
                    .toList();
        } catch (IOException | RuntimeException e) {
            return Shims.TOOLS;
        }
    }

    @Override
    public int run(List<String> args) {
        String sub = args.isEmpty() ? "help" : args.removeFirst();
        if ((sub.equals("--version") || sub.equals("-V"))) {
            Log.out("jvm (jpm " + BuildConfig.VERSION + ")");
            return 0;
        }
        return switch (sub) {
            case "list", "ls" -> list(args);
            case "install", "i", "add" -> install(args);
            case "remove", "rm", "uninstall" -> remove(args);
            case "exec", "run" -> exec(args);
            case "env" -> env(args);
            case "home" -> home(args);
            case "use" -> use(args);
            case "current", "which" -> current(args);
            case "setup" -> setup(args);
            case "help", "-h", "--help" -> {
                Log.print(JVM_HELP);
                yield 0;
            }
            default -> throw new JpmException("Unknown command `" + self + " " + sub + "`")
                    .withHint("`" + self + " help` lists the commands");
        };
    }

    private int list(List<String> args) {
        if (args.remove("--available")) {
            String dist = args.isEmpty()
                    ? JavaSpec.DEFAULT_DISTRIBUTION
                    : JavaSpec.parse(args.getFirst()).installDistribution();
            List<String> versions = Foojay.available(dist);
            Log.out(Log.bold(dist + " for " + Foojay.os() + "/" + Foojay.arch()));
            for (String v : versions) Log.out("  " + v);
            return 0;
        }
        List<Jdk> all = Jdk.discover();
        if (all.isEmpty()) {
            Log.info("No JDKs found. Install one with `" + self + " install 21`.");
            return 0;
        }
        Jdk current = null;
        String reason = null;
        try {
            Shims.Choice c = Shims.choose(cwd, "java");
            current = c.jdk();
            reason = c.reason();
        } catch (JpmException ignored) {
        }
        String def = Shims.defaultSpec();
        Jdk defJdk = def == null ? null : Toolchain.find(JavaSpec.parse(def));
        for (String row : listRows(all, current, defJdk)) Log.out(row);
        if (current != null) Log.info(Log.dim("* what `java` runs here: " + reason));
        return 0;
    }

    static List<String> listRows(List<Jdk> all, Jdk current, Jdk defJdk) {
        Map<Path, List<Jdk>> groups = new LinkedHashMap<>();
        for (Jdk j : all)
            if (j.managed()) groups.computeIfAbsent(j.folder().getParent(), k -> new ArrayList<>()).add(j);
        for (Jdk j : all)
            if (!j.managed()) groups.computeIfAbsent(j.folder().getParent(), k -> new ArrayList<>()).add(j);
        groups.values().forEach(
                g -> g.sort(Comparator.comparing((Jdk j) -> Version.of(j.version())).thenComparing(Jdk::name))
        );
        int nameWidth = 0, tagWidth = 0;
        for (Jdk j : all) {
            nameWidth = Math.max(nameWidth, j.name().length());
            tagWidth = Math.max(tagWidth, tags(j, defJdk).length());
        }
        String uh = System.getProperty("user.home");
        List<String> rows = new ArrayList<>();
        for (Map.Entry<Path, List<Jdk>> g : groups.entrySet()) {
            String dir = g.getKey().toString();
            if (dir.startsWith(uh + File.separator)) dir = "~" + dir.substring(uh.length());
            String origin = g.getValue().getFirst().origin();
            rows.add(Log.bold(dir) + (origin != null ? Log.dim(" (" + origin + ")") : ""));
            for (int i = 0; i < g.getValue().size(); i++) {
                Jdk j = g.getValue().get(i);
                String tags = tags(j, defJdk);
                String branch = i == g.getValue().size() - 1 ? "└── " : "├── ";
                String cells = pad(j.name(), nameWidth) + (tagWidth > 0 ? "  " + pad(tags, tagWidth) : "");
                rows.add(branch + (j.equals(current) ? "* " : "  ") + cells
                        + "  " + Log.dim(j.folder().getFileName().toString()));
            }
        }
        return rows;
    }

    private static String tags(Jdk j, Jdk defJdk) {
        return String.join(
                " ",
                Stream.of(
                        j.graal() ? "native-image" : "",
                        j.debugSymbols() ? "debug-symbols" : "",
                        j.equals(defJdk) ? "(default)" : ""
                )
                        .filter(t -> !t.isEmpty())
                        .toList()
        );
    }

    private static String pad(String s, int width) {
        return s + " ".repeat(width - s.length());
    }

    private int install(List<String> args) {
        boolean debugSymbols = args.remove("--debug-symbols");
        if (args.isEmpty())
            throw new JpmException("Usage: " + self + " install <java>, e.g. 21, temurin-17 or graalvm-21");
        for (String a : args) {
            JavaSpec spec = JavaSpec.parse(a);
            if (spec.version() == null)
                throw new JpmException("Say which version to install, e.g. " + spec.installDistribution() + "-21");
            Jdk have = Toolchain.find(spec);
            Jdk j;
            if (have != null && !spec.exact()) {
                Log.step("Installed", spec + " is already available: " + have.id() + " (" + have.home() + ")");
                j = have;
            } else {
                j = Toolchain.install(spec);
            }
            if (debugSymbols) DebugSymbols.add(j);
        }
        return 0;
    }

    private int remove(List<String> args) {
        if (args.isEmpty()) throw new JpmException("Usage: " + self + " remove <java>");
        for (String a : args) {
            List<Jdk> all = Jdk.discover();
            List<Jdk> hits;
            try {
                hits = Toolchain.select(a, all);
            } catch (JpmException e) {
                String near = closestJdk(a, all);
                throw near == null
                        ? e
                        : new JpmException("No JDK on this machine is " + a).withHint("did you mean " + near + "?");
            }
            List<Jdk> removed = Toolchain.remove(hits);
            if (removed.isEmpty()) throw notRemovable(a, hits, all);
            for (Jdk j : removed) Log.step("Removed", j.name() + Log.dim(" (" + j.folder() + ")"));
        }
        return 0;
    }

    static JpmException notRemovable(String a, List<Jdk> hits, List<Jdk> all) {
        if (hits.isEmpty()) {
            String near = closestJdk(a, all);
            return new JpmException("No JDK on this machine matches " + a).withHint(
                    near != null ? "did you mean " + near + "?" : "`jvm list` shows the JDKs on this machine"
            );
        }
        Jdk j = hits.getFirst();
        String more = hits.size() > 1 ? " (and " + (hits.size() - 1) + " more)" : "";
        String origin = j.origin();
        String from = switch (origin == null ? "" : origin) {
            case "IntelliJ" -> " (IntelliJ downloaded it)";
            case "SDKMAN" -> " (SDKMAN installed it)";
            case "system" -> " (it came with a system package)";
            default -> "";
        };
        String how = switch (origin == null ? "" : origin) {
            case "IntelliJ" -> "remove it in IntelliJ (Project Structure > SDKs), or delete " + j.folder()
                    + " yourself";
            case "SDKMAN" -> "run `sdk uninstall java " + j.folder().getFileName() + "`";
            case "system" -> "uninstall it with your system's package manager";
            default -> "delete " + j.folder() + " yourself";
        };
        String what = a.equalsIgnoreCase(j.name()) ? j.name() : a + " (" + j.name() + ")";
        return new JpmException(what + " in " + j.folder() + more + " was not installed by jpm" + from
                + "; jpm only removes JDKs in " + Jdk.managedRoot())
                .withHint(how);
    }

    static String closestJdk(String a, List<Jdk> all) {
        Map<String, String> byKey = new LinkedHashMap<>();
        for (Jdk j : all) {
            byKey.putIfAbsent(j.name(), j.name());
            byKey.putIfAbsent(j.id(), j.name());
            if (j.folder().getFileName() != null) byKey.putIfAbsent(j.folder().getFileName().toString(), j.name());
        }
        String near = Strings.closest(a, byKey.keySet());
        return near == null ? null : byKey.get(near);
    }

    private int home(List<String> args) {
        Jdk j;
        if (args.isEmpty()) {
            JavaSpec spec = JavaSpec.any();
            try {
                spec = JavaSpec.parse(Project.find(cwd).modules.getFirst().manifest.java);
            } catch (JpmException ignored) {
            }
            j = Toolchain.require(spec);
        } else {
            j = Toolchain.require(JavaSpec.parse(args.getFirst()));
        }
        Log.out(j.home().toString());
        return 0;
    }

    static Map<String, String> envFor(Jdk j) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("JAVA_HOME", j.home().toString());
        String path = System.getenv("PATH");
        String pathKey = "PATH";
        for (String k : System.getenv().keySet())
            if (k.equalsIgnoreCase("PATH")) pathKey = k;
        env.put(pathKey, j.home().resolve("bin") + (path == null || path.isEmpty() ? "" : File.pathSeparator + path));
        if (j.graal()) env.put("GRAALVM_HOME", j.home().toString());
        return env;
    }

    private int exec(List<String> args) {
        if (args.isEmpty()) {
            throw new JpmException("Usage: " + self
                    + " exec [java] <command...>, e.g. `jvm exec 21 -jar app.jar` or `jvm exec java -version`");
        }
        JavaSpec spec = null;
        if (looksLikeSpec(args.getFirst())) spec = JavaSpec.parse(args.removeFirst());
        if (!args.isEmpty() && args.getFirst().equals("--")) args.removeFirst();
        if (args.isEmpty()) throw new JpmException("No command given. Example: " + self + " exec 21 java -version");
        List<String> cmd = new ArrayList<>(args);
        String first = cmd.getFirst();
        if (first.startsWith("-")) cmd.addFirst("java");
        else if (first.endsWith(".jar") && Files.isRegularFile(cwd.resolve(first))) {
            cmd.addFirst("-jar");
            cmd.addFirst("java");
        }
        Jdk j = spec != null ? Toolchain.require(spec) : Shims.choose(cwd, cmd.getFirst()).jdk();
        if (j == null) j = Toolchain.require(JavaSpec.any());
        Path tool = j.bin(cmd.getFirst());
        if (!cmd.getFirst().contains("/") && !cmd.getFirst().contains("\\") && Files.exists(tool))
            cmd.set(0, tool.toString());
        return Shims.execTransparently(cmd, envFor(j));
    }

    static boolean looksLikeSpec(String a) {
        if (a.isEmpty() || a.startsWith("-") || a.contains("/") || a.contains("\\") || a.endsWith(".jar")) return false;
        if (Shims.TOOLS.contains(a)) return false;
        try {
            JavaSpec s = JavaSpec.parse(a);
            return s.version() != null || s.distribution() != null;
        } catch (JpmException e) {
            return false;
        }
    }

    private int current(List<String> args) {
        String tool = args.isEmpty() ? "java" : args.getFirst();
        Shims.Choice c = Shims.choose(cwd, tool);
        if (c.jdk() != null) {
            Log.out(c.jdk().id() + "  " + c.jdk().home());
        } else {
            Log.out(c.systemTool().toString());
        }
        Log.info(Log.dim("chosen by " + c.reason()));
        if (!Shims.installed()) {
            Log.warn("the java shim is not installed, so `java` in your shell does not follow this yet. Run `jvm "
                    + "setup`.");
        }
        return 0;
    }

    private int setup(List<String> args) {
        if (args.remove("--remove")) {
            List<String> removed = Shims.remove();
            Log.step("Removed", removed.isEmpty() ? "no shims" : String.join(", ", removed) + " from " + Shims.bin());
            return 0;
        }
        Shims.linkPrograms();
        boolean noShims = args.remove("--no-shims");
        if (!noShims) {
            List<String> done = Shims.install();
            Log.step("Shims", String.join(", ", done) + Log.dim(" in " + Shims.bin()));
        }
        ShellSetup.ensure();
        checkPathOrder();
        return 0;
    }

    static void checkPathOrder() {
        Path ours = Shims.bin().toAbsolutePath().normalize();
        String path = System.getenv("PATH");
        if (path == null) return;
        boolean win = System.getProperty("os.name").toLowerCase().contains("win");
        for (String d : path.split(File.pathSeparator)) {
            if (d.isEmpty()) continue;
            Path dir = Path.of(d).toAbsolutePath().normalize();
            if (dir.equals(ours)) return;
            if (Files.exists(dir.resolve(win ? "java.exe" : "java"))) {
                if (win) {
                    Log.warn(dir + " comes before " + ours
                            + " on PATH, so its java wins. Entries in the system PATH come"
                            + " before the user PATH on Windows; remove " + dir
                            + " from the system PATH (System Properties"
                            + " > Environment Variables), or move it after " + ours + ".");
                } else if (ShellSetup.configured() && System.getenv("JPM_NO_MODIFY_PATH") == null) {
                    Log.info("In this shell " + dir + " still comes before " + ours + ". New terminals put jpm first,"
                            + " and so does your next prompt; to fix this one now, run:  . " + ShellSetup.envFile());
                } else {
                    Log.warn(dir + " comes before " + ours
                            + " on PATH, so its java wins. Run `jvm setup` to keep " + ours + " first.");
                }
                return;
            }
        }
        Log.info(ours + " is not on PATH in this shell yet; open a new terminal, or run:  . " + ShellSetup.envFile());
    }

    private int env(List<String> args) {
        if (args.size() != 1) throw new JpmException("Usage: " + self + " env <java>");
        Jdk j = Toolchain.require(JavaSpec.parse(args.getFirst()));
        boolean win = System.getProperty("os.name").toLowerCase().contains("win") && System.getenv("SHELL") == null;
        for (Map.Entry<String, String> e : envFor(j).entrySet()) {
            if (win) Log.out("set \"" + e.getKey() + "=" + e.getValue() + "\"");
            else Log.out("export " + e.getKey() + "=" + shellQuote(e.getValue()));
        }
        return 0;
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private int use(List<String> args) {
        boolean project = args.remove("--project");
        boolean unset = args.remove("--unset") || (args.size() == 1 && args.getFirst().equals("system"));
        if (unset && !project) {
            try {
                Files.deleteIfExists(Shims.defaultFile());
            } catch (IOException e) {
                throw JpmException.io("Could not remove the default JDK", e);
            }
            Log.step("Default", "removed; outside projects `java` is the one next on PATH");
            return 0;
        }
        if (args.size() != 1) throw new JpmException("Usage: " + self + " use <java>, e.g. " + self + " use 21");
        JavaSpec spec = JavaSpec.parse(args.getFirst());
        if (spec.version() == null) throw new JpmException("Say which version, e.g. " + self + " use 21");
        String value = args.getFirst().trim();
        Jdk j = Toolchain.require(spec);
        if (project) {
            Project p = Project.find(cwd);
            Project.Module m = p.moduleAt(cwd) != null ? p.moduleAt(cwd) : p.rootModule();
            String src = Fs.read(m.manifest.file);
            Fs.write(m.manifest.file, JsoncEdit.set(src, List.of(), "java", Jsonc.quote(value)));
            Log.step(
                    "Using",
                    value + " (" + j.id() + ") in " + p.dir.relativize(m.manifest.file).toString().replace('\\', '/')
            );
        } else {
            Fs.write(Shims.defaultFile(), value + "\n");
            Log.step("Default", value + " (" + j.id() + ") for java, javac, ... outside jpm projects");
            Manifest here = Shims.projectManifest(cwd);
            if (here != null && here.java != null) {
                Log.info(Log.dim("Here the project's \"java\": \"" + here.java
                        + "\" still wins; `jvm use --project " + value + "` changes it."));
            }
        }
        if (!Shims.installed()) {
            try {
                Shims.install();
                Log.step("Shims", "java, javac, ... in " + Shims.bin());
            } catch (JpmException e) {
                Log.warn(e.summary());
            }
        }
        ShellSetup.ensure();
        checkPathOrder();
        return 0;
    }
}
