package dev.jpm.resolve;

import dev.jpm.BuildConfig;
import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.util.BuildLock;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.util.Self;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Dependencies an extension provides: {@code ext:<extension>/<name>}, such as {@code ext:paperweight/server}, where
 * {@code <extension>} is the last part of the id of an extension the project declares in {@code "extensions"}, at the
 * version in {@code project.lock}, or else of one installed with {@code jpm add -g}. jpm runs its {@code "resolve"} with {@code <name> <version>} appended, which prepares whatever it provides and prints one JSON
 * object on stdout (its log goes to stderr):
 *
 * <pre>{@code
 * {
 *   "version": "26.3.build.257-stable",            // the exact version; asked for again with it later
 *   "jars": ["/home/me/.jpm/paperweight/.../server.jar"],
 *   "sources": "/home/me/.jpm/paperweight/.../server-sources.jar",   // optional, for IDEs
 *   "dependencies": { "io.papermc.paper:paper-api": "26.3.build.257-stable", "group:artifact:classifier": "1.0" }
 * }
 * }</pre>
 * <p>
 * The jars go on the classpaths of the scope the dependency is declared in; the dependencies are Maven packages,
 * resolved and locked with the rest of the graph. The lockfile records the version and a SHA-256 of the jars, so
 * an extension that produced different bytes for the same version fails the install.
 * <p>
 * An instance knows the extensions of one project. {@link #start} runs several at the same time, each in a process of
 * its own; {@link #resolve} waits for what was started.
 */
public final class ExtensionDeps {
    /**
     * The most extension processes at a time: making a dependency can take gigabytes of memory.
     */
    private static final int PROCESSES = 4;

    private static final Semaphore FREE = new Semaphore(PROCESSES);

    private static final Map<String, Result> MEMO = new ConcurrentHashMap<>();

    private final Project project;
    private final Function<Manifest.ExtensionDecl, Graph> graphs;
    private final BiConsumer<Manifest.ExtensionDecl, Graph> prepare;
    private final Map<String, Provider> providers = new HashMap<>();
    private final Map<String, Future<Result>> started = new HashMap<>();
    private volatile boolean stopped;

    private ExtensionDeps(
            Project project,
            Function<Manifest.ExtensionDecl, Graph> graphs,
            BiConsumer<Manifest.ExtensionDecl, Graph> prepare
    ) {
        this.project = project;
        this.graphs = graphs;
        this.prepare = prepare;
    }

    /**
     * What only the extensions installed with {@code jpm add -g} provide.
     */
    public static ExtensionDeps global() {
        return new ExtensionDeps(null, d -> null, (d, g) -> {
        });
    }

    /**
     * What the extensions {@code project} declares provide, and the global ones for the rest.
     *
     * @param graphs  the resolved graph of a declared extension, or null to leave it out
     * @param prepare downloads and checks the packages of such a graph; called before anything of the extension runs
     */
    static ExtensionDeps of(
            Project project,
            Function<Manifest.ExtensionDecl, Graph> graphs,
            BiConsumer<Manifest.ExtensionDecl, Graph> prepare
    ) {
        return new ExtensionDeps(project, graphs, prepare);
    }

    /**
     * What an extension provides for an {@code ext:} dependency: the version, jars, optional sources and dependencies.
     */
    public record Result(String version, List<Path> jars, Path sources, Map<String, String> dependencies) {
        /**
         * One checksum for all the jars, with that of each from {@code checksum}.
         */
        public String sha256(Function<Path, String> checksum) {
            List<String> each = jars.parallelStream().map(checksum).toList();
            if (each.size() == 1) return each.getFirst();
            Hash h = new Hash();
            each.forEach(h::add);
            return h.hex();
        }
    }

    /**
     * An extension that provides dependencies, and how its {@code "resolve"} is started; {@code version} tells its
     * versions apart.
     */
    private record Provider(String id, String version, InstalledExtension.Launch launch) {
    }

    /**
     * What {@code key} is at {@code spec}: runs the extension once per key and spec in this process, or waits for the
     * run that {@link #start} began.
     */
    public Result resolve(DepKey key, String spec) {
        try {
            return start(key, spec).get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof Error r) throw r;
            throw new JpmException(String.valueOf(e.getCause()), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
    }

    /**
     * Has {@code key} made while the caller goes on. The extension itself is found, downloaded and built before this
     * returns, in the caller's thread, which may hold build locks that this needs.
     */
    synchronized Future<Result> start(DepKey key, String spec) {
        String wanted = spec == null ? "" : spec.strip();
        Future<Result> before = started.get(key + "@" + wanted);
        if (before != null) return before;
        Provider provider = providers.computeIfAbsent(key.group(), ext -> provider(key));
        String memo = provider.id() + "@" + provider.version() + " " + key + "@";
        Result known = MEMO.get(memo + wanted);
        Future<Result> out;
        if (known != null) {
            out = CompletableFuture.completedFuture(known);
        } else {
            Map<String, String> locks = BuildLock.childEnv();
            FutureTask<Result> task = new FutureTask<>(() -> {
                Result r = run(key, wanted, provider.launch(), locks);
                MEMO.put(memo + wanted, r);
                MEMO.putIfAbsent(memo + r.version(), r);
                return r;
            });
            Thread.ofPlatform().daemon().name("jpm-ext").start(task);
            out = task;
        }
        started.put(key + "@" + wanted, out);
        return out;
    }

    /**
     * Starts no more processes: what waits for its turn fails instead.
     */
    void stop() {
        stopped = true;
    }

    private Provider provider(DepKey key) {
        String ext = key.group();
        InstalledExtension found = null;
        for (Manifest.ExtensionDecl d : project == null
                ? List.<Manifest.ExtensionDecl>of()
                : project.root.declaredExtensions) {
            Graph g = graphs.apply(d);
            if (g == null) continue;
            InstalledExtension e =
                    InstalledExtension.load(Extensions.project(project, d), g, d.key(), d.spec(), "project", 0);
            if (!e.descriptor().shortName().equals(ext)) continue;
            prepare.accept(d, g);
            found = e;
            break;
        }
        if (found == null) {
            for (InstalledExtension e : InstalledExtension.global(true))
                if (e.descriptor().shortName().equals(ext)) found = e;
        }
        if (found == null) {
            throw new JpmException(key + " is provided by the extension " + ext + ", which is not installed").withHint(
                    "declare it in \"extensions\" with `jpm add <its dependency>`; its id must end in /" + ext
            );
        }
        if (found.descriptor().resolve().isEmpty()) {
            throw new JpmException(key + ": the extension " + found.id()
                    + " provides no dependencies (its manifest has no \"resolve\")");
        }
        return new Provider(found.id(), found.nativeVersion(), found.launch(found.descriptor().resolve(), List.of()));
    }

    private Result run(DepKey key, String spec, InstalledExtension.Launch launch, Map<String, String> locks) {
        List<String> cmd = new ArrayList<>(launch.command());
        cmd.add(key.artifact());
        cmd.add(spec);
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT);
        pb.environment().putAll(launch.env());
        pb.environment().put("JPM_EXE", Self.exe());
        pb.environment().put("JPM_VERSION_OF_JPM", BuildConfig.VERSION);
        pb.environment().putAll(Log.childEnv());
        pb.environment().putAll(locks);
        pb.environment().put("JPM_HOME", Fs.home().toString());
        if (Fs.offline()) pb.environment().put("JPM_OFFLINE", "1");
        String out;
        int code;
        try {
            FREE.acquire();
            try {
                if (stopped) throw new JpmException(key + " was not made, as another dependency failed");
                Log.debug("extension dependency: " + String.join(" ", cmd));
                Process p = Exec.startOwned(pb);
                p.getOutputStream().close();
                try (InputStream in = p.getInputStream()) {
                    out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                code = p.waitFor();
            } finally {
                FREE.release();
            }
        } catch (IOException e) {
            throw JpmException.io("Could not run " + cmd.getFirst(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
        if (code != 0)
            throw new JpmException(key.group() + " could not provide " + key + " " + spec + " (exit " + code + ")");
        return parse(key, out);
    }

    static Result parse(DepKey key, String out) {
        Object v;
        try {
            v = Jsonc.parse(out.strip());
        } catch (RuntimeException e) {
            throw new JpmException("the extension " + key.group() + " resolve printed no JSON object for " + key
                    + ": " + e.getMessage());
        }
        if (!(v instanceof Map<?, ?> m)
                || !(m.get("version") instanceof String version)
                || !(m.get("jars") instanceof List<?> jarList)) {
            throw new JpmException("the extension " + key.group()
                    + " resolve must print {\"version\": ..., \"jars\": [...]} for " + key);
        }
        List<Path> jars = new ArrayList<>();
        for (Object j : jarList) {
            Path p = Path.of(String.valueOf(j));
            if (!Files.isRegularFile(p))
                throw new JpmException(
                        "the extension " + key.group() + " gave " + p + " for " + key + ", which does not exist"
                );
            jars.add(p);
        }
        Path sources = m.get("sources") instanceof String s && Files.isRegularFile(Path.of(s)) ? Path.of(s) : null;
        Map<String, String> deps = new LinkedHashMap<>();
        if (m.get("dependencies") instanceof Map<?, ?> dm) {
            for (Map.Entry<?, ?> e : dm.entrySet()) {
                DepKey dk = DepKey.parse(String.valueOf(e.getKey()));
                if (!dk.isMaven())
                    throw new JpmException("the extension " + key.group() + ": dependencies of " + key
                            + " must be Maven packages, not " + dk);
                deps.put(dk.toString(), String.valueOf(e.getValue()));
            }
        }
        return new Result(version, List.copyOf(jars), sources, deps);
    }
}
