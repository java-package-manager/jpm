package dev.jpm.build;

import dev.jpm.BuildConfig;
import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.Resolver;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.BuildLock;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.util.Self;
import dev.jpm.util.Strings;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Custom commands from the manifest's {@code scripts}, run with {@code jpm run <name>}, and hooks around
 * built-in steps.
 *
 * <p>A {@code .java} script runs directly on the source launcher with the project's runtime
 * classpath, the dependencies listed with it in the manifest, and build information in {@code JPM_*}
 * environment variables. A {@code .sh} script runs with
 * {@code sh}; anything else is a shell command line. Shell scripts are not guaranteed to work on every
 * platform.
 */
public final class Scripts {
    private Scripts() {
    }

    /**
     * Runs a script from {@code "scripts"} and returns its exit code.
     */
    public static int run(Builder b, Project.Module m, String name, List<String> args, Env.Mode mode) {
        String value = m.manifest.scripts.get(name);
        if (value == null) {
            JpmException e = JpmException.at(
                    m.manifest.file,
                    m.manifest.lineOf("scripts", null),
                    "no script named \"" + name + "\""
            );
            String near = Strings.closest(name, m.manifest.scripts.keySet());
            throw m.manifest.scripts.isEmpty()
                    ? e.withHint("add it, such as \"scripts\": {\"" + name + "\": \"echo hello\"}")
                    : e.withHint(
                            near != null
                                    ? "did you mean " + near + "?"
                                    : "the scripts are " + String.join(", ", m.manifest.scripts.keySet())
                    );
        }
        return exec(b, m, name, value, args, mode, new LinkedHashSet<>(), Map.of());
    }

    /**
     * Runs the module's generators of one kind ({@code sources} or {@code resources}) that are out of date, and returns
     * the folders they generate into, for every generator of that kind.
     */
    public static List<Path> generate(Builder b, Project.Module m, String kind) {
        List<Path> out = new ArrayList<>();
        for (Manifest.Generator g : m.manifest.generators.values()) {
            if (!g.kind().equals(kind)) continue;
            Path dir = m.cacheDir().resolve("generators").resolve(g.name());
            Path stamp = m.cacheDir().resolve("generators").resolve(g.name() + ".key");
            Hash h = new Hash()
                    .add("generate-v2")
                    .add(m.name())
                    .add(m.version())
                    .add(g.name())
                    .add(kind)
                    .add(m.manifest.scripts.get(g.name()))
                    .add(String.valueOf(m.manifest.scriptDependencies.getOrDefault(g.name(), Map.of())));
            for (String in : g.inputs()) {
                Path p = m.dir.resolve(in);
                h.add("input " + in);
                List<Path> files =
                        Files.isDirectory(p) ? Fs.files(p, null) : Files.isRegularFile(p) ? List.of(p) : List.of();
                for (Path f : files) h.add(Fs.slash(m.dir.relativize(f)) + " " + Hash.sha256(f));
            }
            String key = h.hex();
            out.add(dir);
            if (Files.isDirectory(dir) && Files.isRegularFile(stamp) && Fs.read(stamp).equals(key)) continue;
            Fs.deleteTree(dir);
            Fs.mkdirs(dir);
            try {
                Files.deleteIfExists(stamp);
            } catch (IOException ignored) {
            }
            int code = exec(
                    b,
                    m,
                    g.name(),
                    m.manifest.scripts.get(g.name()),
                    new ArrayList<>(),
                    Env.Mode.DEVELOPMENT,
                    new LinkedHashSet<>(),
                    Map.of("JPM_GENERATED", dir.toString())
            );
            if (code != 0)
                throw new JpmException(m.name() + ": the generator \"" + g.name() + "\" failed (exit " + code + ")");
            Fs.write(stamp, key);
            Log.step("Generated", m.name() + " " + kind + " with " + g.name());
        }
        return out;
    }

    private static int exec(
            Builder b,
            Project.Module m,
            String name,
            String value,
            List<String> args,
            Env.Mode mode,
            Set<String> stack,
            Map<String, String> extra
    ) {
        if (!stack.add(name)) throw new JpmException("Script \"" + name + "\" calls itself");
        String alias = m.manifest.scripts.get(value);
        if (alias != null && !value.equals(name)) return exec(b, m, value, alias, args, mode, stack, extra);

        Map<String, String> env = new LinkedHashMap<>(Env.forChild(b.project.dir, mode));
        env.putAll(info(b, m));
        env.putAll(extra);
        List<String> cmd = new ArrayList<>();
        boolean win = System.getProperty("os.name").toLowerCase().contains("win");
        Path file = scriptFile(m.dir, value);
        boolean javaScript = file != null && value.endsWith(".java") && Files.exists(file);
        if (!javaScript && !m.manifest.scriptDependencies.getOrDefault(name, Map.of()).isEmpty()) {
            env.put("JPM_SCRIPT_CLASSPATH", Compiler.join(scriptClasspath(b, m, name)));
        }
        if (javaScript) {
            Jdk jdk = b.jdk(m.manifest);
            if (jdk.major() < 11) {
                throw m.manifest.error(
                        "scripts",
                        name,
                        "a Java script needs JDK 11 or newer, but " + jdk.id() + " was selected"
                )
                        .withHint("set \"java\" to \"11\" or newer; \"target\" can stay lower");
            }
            cmd.add(jdk.java());
            List<Path> own = scriptClasspath(b, m, name);
            String cp = env.get("JPM_CLASSPATH");
            String all = own.isEmpty()
                    ? cp
                    : Compiler.join(own) + (cp == null || cp.isEmpty() ? "" : File.pathSeparator + cp);
            if (all != null && !all.isEmpty()) {
                cmd.add("-cp");
                cmd.add(all);
            }
            cmd.add(file.toString());
        } else if (file != null && value.endsWith(".sh") && Files.exists(file)) {
            Path sh = win ? windowsSh() : null;
            cmd.add(sh == null ? "sh" : sh.toString());
            cmd.add(file.toString());
        } else if (win && windowsSh() == null) {
            cmd.add("cmd");
            cmd.add("/c");
            cmd.add(value);
        } else if (win) {
            Path script = shFile(b.project.dir, value, args);
            try {
                cmd.add(windowsSh().toString());
                cmd.add(script.toString());
                Log.debug("script " + name + ": " + String.join(" ", cmd) + ": " + Fs.read(script).strip());
                return Exec.inherit(m.dir, cmd, env);
            } finally {
                try {
                    Files.deleteIfExists(script);
                } catch (IOException ignored) {
                }
            }
        } else {
            cmd.add("sh");
            cmd.add("-c");
            cmd.add(value + " \"$@\"");
            cmd.add(name);
        }
        cmd.addAll(args);
        Log.debug("script " + name + ": " + String.join(" ", cmd));
        return Exec.inherit(m.dir, cmd, env);
    }

    /**
     * A script's command and arguments as an sh file, for Windows: its command line has no argument array, and
     * Java does not escape the {@code "} inside an argument there, so {@code sh -c} would get the command cut apart.
     */
    static Path shFile(Path projectDir, String value, List<String> args) {
        StringBuilder sb = new StringBuilder("set --");
        for (String a : args) sb.append(" '").append(a.replace("'", "'\\''")).append('\'');
        sb.append('\n').append(value).append(" \"$@\"\n");
        Path dir = projectDir.resolve(".cache").resolve("scripts");
        Fs.mkdirs(dir);
        try {
            Path f = Files.createTempFile(dir, "script-", ".sh");
            Files.writeString(f, sb.toString());
            return f;
        } catch (IOException e) {
            throw JpmException.io("Could not write a script to " + dir, e);
        }
    }

    /**
     * The file a script names, or null when its {@code "run"} is a command that no path can be (on Windows, one with
     * {@code "} or {@code |}, for example).
     */
    static Path scriptFile(Path dir, String value) {
        try {
            return dir.resolve(value);
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static Path windowsSh;
    private static boolean windowsShSearched;

    /**
     * The sh that runs scripts on Windows: one on PATH, else the one that comes with Git for Windows; null when there
     * is none, and scripts run in cmd.
     */
    public static synchronized Path windowsSh() {
        if (!windowsShSearched) {
            windowsShSearched = true;
            windowsSh = findWindowsSh();
            Log.debug(
                    windowsSh == null
                            ? "scripts run in cmd: no sh on PATH or next to git"
                            : "scripts run in " + windowsSh
            );
        }
        return windowsSh;
    }

    static Path findWindowsSh() {
        Path sh = Exec.which("sh");
        if (sh != null) return sh;
        Path git = Exec.which("git");
        if (git == null) return null;
        try {
            git = git.toRealPath();
        } catch (IOException ignored) {
        }
        return shNextToGit(git);
    }

    /**
     * The sh of the Git for Windows installation {@code git} belongs to ({@code Git/cmd/git.exe} and
     * {@code Git/mingw64/bin/git.exe} both give {@code Git/bin/sh.exe}), or null.
     */
    static Path shNextToGit(Path git) {
        Path dir = git.getParent();
        for (int up = 0; up < 3 && dir != null; up++, dir = dir.getParent()) {
            for (String rel : List.of("bin/sh.exe", "usr/bin/sh.exe")) {
                if (Files.isRegularFile(dir.resolve(rel))) return dir.resolve(rel);
            }
        }
        return null;
    }

    /**
     * The jars of a script's {@code "dependencies"}: resolved in a graph of their own, so a script's tools never
     * change the versions the project gets.
     */
    static List<Path> scriptClasspath(Builder b, Project.Module m, String name) {
        Map<String, String> deps = m.manifest.scriptDependencies.getOrDefault(name, Map.of());
        if (deps.isEmpty()) return List.of();
        List<Resolver.Root> roots = new ArrayList<>();
        for (Map.Entry<String, String> d : deps.entrySet()) {
            roots.add(new Resolver.Root("script " + name, DepKey.parse(d.getKey()), d.getValue()));
        }
        return Install.classpath(roots, b.repo);
    }

    /**
     * Build information passed to scripts and extensions.
     */
    public static Map<String, String> info(Builder b, Project.Module m) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("JPM_EXE", Self.exe());
        env.put("JPM_VERSION_OF_JPM", BuildConfig.VERSION);
        env.putAll(Log.childEnv());
        env.putAll(BuildLock.childEnv());
        env.put("JPM_PROJECT_DIR", b.project.dir.toString());
        env.put("JPM_MODULE_DIR", m.dir.toString());
        env.put("JPM_NAME", m.name());
        env.put("JPM_VERSION", m.version());
        env.put("JPM_MANIFEST", m.manifest.file.toString());
        Path classes = Builder.classesDir(m);
        env.put("JPM_CLASSES_DIR", classes.toString());
        Path jar = b.jarPath(m);
        if (Files.exists(jar)) env.put("JPM_JAR", jar.toString());
        try {
            List<Path> cp = new ArrayList<>();
            if (Files.isDirectory(classes)) cp.add(classes);
            for (Path p : b.classpathNoBuild(m)) cp.add(p);
            env.put("JPM_CLASSPATH", Compiler.join(Compiler.distinct(cp)));
        } catch (JpmException e) {
            Log.debug("no classpath for scripts: " + e.getMessage());
        }
        try {
            Jdk jdk = b.jdk(m.manifest);
            env.put("JPM_JAVA_HOME", jdk.home().toString());
        } catch (JpmException ignored) {
        }
        return env;
    }

    /**
     * Whether a hook runs in {@code phase} of {@code step} for a module.
     */
    private static boolean hasHook(Project.Module m, String phase, String step, String profile) {
        return m.manifest.hooks.containsKey(phase + step)
                || profile != null && m.manifest.hooks.containsKey(phase + step + ":" + profile);
    }

    /**
     * How many of {@code modules}, from {@code from} on, can be compiled together before the first of them is packaged or
     * tested: up to the next hook, which may read what is built before it and write what is built after it. The
     * {@code pre} hooks of the first one have run.
     *
     * @return the index behind the last of them
     */
    public static int untilHook(List<Project.Module> modules, int from, String step, String profile) {
        int end = from + 1;
        while (end < modules.size()
                && !hasHook(modules.get(end - 1), "post", step, profile)
                && !hasHook(modules.get(end), "pre", step, profile))
            end++;
        return end;
    }

    /**
     * Runs the hooks for a step: {@code pre<step>} / {@code post<step>} and their {@code :<profile>} variants.
     */
    public static void hooks(
            Builder b,
            Project.Module m,
            Manifest manifest,
            String phase,
            String step,
            String profile,
            Env.Mode mode
    ) {
        List<String> names = new ArrayList<>();
        names.add(phase + step);
        if (profile != null) names.add(phase + step + ":" + profile);
        for (String h : names) {
            String target = manifest.hooks.get(h);
            if (target == null) continue;
            Log.step("Hook", h + " -> " + target);
            int code;
            if (manifest.scripts.containsKey(target))
                code = exec(
                        b,
                        m,
                        target,
                        manifest.scripts.get(target),
                        List.of(),
                        mode,
                        new LinkedHashSet<>(),
                        Map.of()
                );
            else code = exec(b, m, h, target, List.of(), mode, new LinkedHashSet<>(), Map.of());
            if (code != 0) throw new JpmException("Hook " + h + " failed with exit code " + code, code);
        }
    }
}
