package dev.jpm.cli.impl;

import dev.jpm.DepKey;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.api.protocol.Frames;
import dev.jpm.api.protocol.Protocol;
import dev.jpm.build.Builder;
import dev.jpm.build.Env;
import dev.jpm.check.CheckResult;
import dev.jpm.check.Problem;
import dev.jpm.cli.Main;
import dev.jpm.maven.MavenRepo;
import dev.jpm.maven.MavenSearch;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.resolve.ResolveInputs;
import dev.jpm.resolve.Resolver;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

final class ApiServer {
    static final List<String> METHODS = List.of(
            "initialize",
            "shutdown",
            "exit",
            "project/load",
            "project/classpaths",
            "project/kotlin",
            "schema/manifest",
            "extensions/list",
            "check/run",
            "dependencies/versions",
            "dependencies/resolve",
            "dependencies/search",
            "jvm/list",
            "$/cancelRequest"
    );

    private static final int BINDINGS = 10;
    private static final Object EOF = new Object();

    private final InputStream in;
    private final OutputStream out;
    private final Path cwd;
    private final Runnable abandoned;
    private final Optional<ProcessHandle> parent = ProcessHandle.current().parent();
    private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final Set<Object> cancelled = ConcurrentHashMap.newKeySet();
    private boolean initialized, shutdown;
    private int clientMinor;
    private Loaded last;

    private record Loaded(Path dir, String inputs, Project project, MavenRepo repo, Graph graph) {
    }

    ApiServer(InputStream in, OutputStream out, Path cwd) {
        this(in, out, cwd, () -> {
        });
    }

    ApiServer(InputStream in, OutputStream out, Path cwd, Runnable abandoned) {
        this.in = in;
        this.out = out;
        this.cwd = cwd;
        this.abandoned = abandoned;
    }

    int run() {
        Thread reader = new Thread(this::read, "jpm-api-reader");
        reader.setDaemon(true);
        reader.start();
        Log.configure(Log.Level.INFO, Log.Color.NEVER);
        Log.sink((level, message) -> notify(
                "log",
                Map.of("level", level.name().toLowerCase(Locale.ROOT), "message", message)
        ));
        try {
            while (true) {
                Object next = queue.take();
                if (next == EOF) return 1;
                if (next instanceof Map<?, ?> msg && handle(msg)) return shutdown ? 0 : 1;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        } finally {
            Log.sink(null);
        }
    }

    private void read() {
        try {
            String text;
            while ((text = Frames.read(in)) != null) {
                Object msg;
                try {
                    msg = Jsonc.parse(text);
                } catch (Jsonc.ParseException e) {
                    send(error(null, -32700, "not JSON: " + e.getMessage(), null));
                    continue;
                }
                if (msg instanceof Map<?, ?> m
                        && "$/cancelRequest".equals(m.get("method"))
                        && m.get("params") instanceof Map<?, ?> p) {
                    cancelled.add(key(p.get("id")));
                    continue;
                }
                queue.add(msg);
            }
        } catch (IOException e) {
            Log.debug("jpm api: " + e.getMessage());
        }
        queue.add(EOF);
        parent.ifPresent(p -> p.onExit().thenRun(abandoned));
    }

    private static Object key(Object id) {
        return id instanceof Number n ? n.toString() : id;
    }

    private boolean handle(Map<?, ?> msg) {
        Object id = msg.get("id");
        Object method = msg.get("method");
        boolean request = msg.containsKey("id");
        if (!(method instanceof String name)) {
            if (request) send(error(id, -32600, "not a request: no \"method\"", null));
            return false;
        }
        if (name.equals("exit")) return true;
        if (!request) return false;
        if (cancelled.remove(key(id))) {
            send(error(id, Protocol.CANCELLED, "cancelled", null));
            return false;
        }
        Map<?, ?> params = msg.get("params") instanceof Map<?, ?> p ? p : Map.of();
        try {
            send(result(id, call(name, params)));
        } catch (ApiError e) {
            send(error(id, e.code, e.getMessage(), e.data));
        } catch (JpmException e) {
            send(error(id, Protocol.PROJECT_ERROR, e.getMessage(), problem(e)));
        } catch (RuntimeException e) {
            Log.debug(stackTrace(e));
            send(error(id, -32603, "unexpected failure in jpm: " + e, null));
        }
        return false;
    }

    private Object call(String method, Map<?, ?> params) {
        if (method.equals("initialize")) return initialize(params);
        if (!initialized) throw new ApiError(Protocol.NOT_INITIALIZED, "the first request must be initialize", null);
        if (shutdown) throw new ApiError(-32600, "jpm api is shutting down; only exit is accepted", null);
        return switch (method) {
            case "shutdown" -> {
                shutdown = true;
                yield null;
            }
            case "project/load" -> load(params);
            case "project/classpaths" -> Map.of(
                    "modules",
                    model(params).compiling(compile(params)).classpaths(modules(params))
            );
            case "project/kotlin" -> Map.of("modules", model(params).kotlin(modules(params), clientMinor >= BINDINGS));
            case "schema/manifest" -> Map.of("schema", Jsonc.parse(ManifestSchema.text()), "version", Main.VERSION);
            case "check/run" -> check(params);
            case "dependencies/versions" -> versions(params);
            case "dependencies/resolve" -> resolve(params);
            case "dependencies/search" -> search(params);
            case "jvm/list" -> jvms();
            case "extensions/list" -> Map.of(
                    "extensions",
                    ExtensionList.list(params.get("dir") instanceof String ? Project.find(dir(params)) : null)
            );
            default -> throw new ApiError(
                    -32601,
                    "no method \"" + method + "\"; this jpm has " + String.join(", ", METHODS),
                    null
            );
        };
    }

    private Object initialize(Map<?, ?> params) {
        Object v = params.get("protocolVersion");
        String theirs = v == null ? null : v.toString();
        try {
            Protocol.major(theirs);
        } catch (IllegalArgumentException e) {
            throw new ApiError(-32602, e.getMessage(), null);
        }
        if (!Protocol.compatible(theirs, Protocol.VERSION)) {
            String client = params.get("client") instanceof Map<?, ?> c
                    ? c.get("name") + " " + c.get("version")
                    : "this client";
            boolean older = Protocol.major(theirs) < Protocol.major(Protocol.VERSION);
            throw new ApiError(
                    Protocol.PROTOCOL_MISMATCH,
                    "jpm " + Main.VERSION + " speaks protocol " + Protocol.VERSION + ", " + client
                            + " speaks protocol " + theirs
                            + ": " + (older ? "upgrade " + client.split(" ")[0] : "upgrade jpm with `jpm upgrade`"),
                    null
            );
        }
        if (params.get("logLevel") instanceof String level) {
            try {
                Log.configure(Log.Level.valueOf(level.toUpperCase(Locale.ROOT)), Log.Color.NEVER);
            } catch (IllegalArgumentException e) {
                throw new ApiError(
                        -32602,
                        "logLevel must be error, warn, info, debug or trace, not \"" + level + "\"",
                        null
                );
            }
        }
        clientMinor = Protocol.minor(theirs);
        initialized = true;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", Protocol.VERSION);
        out.put("jpmVersion", Main.VERSION);
        out.put("methods", METHODS);
        return out;
    }

    private Object versions(Map<?, ?> params) {
        if (!(params.get("keys") instanceof List<?> keys))
            throw new ApiError(-32602, "\"keys\" is required: Maven dependency keys (group:artifact)", null);
        List<String> repos = params.get("dir") instanceof String ? Project.find(dir(params)).repositories() : List.of();
        MavenRepo repo = new MavenRepo(repos);
        if (Boolean.TRUE.equals(params.get("refresh"))) repo.setRefreshMetadata(true);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Object k : keys) {
            DepKey key;
            try {
                key = DepKey.parse(String.valueOf(k));
            } catch (JpmException e) {
                throw new ApiError(-32602, e.getMessage(), null);
            }
            if (!key.isMaven()) throw new ApiError(-32602, k + " is not a Maven dependency key", null);
            List<Version> all = repo.versions(key.group(), key.artifact());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("versions", all.stream().map(Object::toString).toList());
            if (!all.isEmpty()) entry.put("latest", DepArgs.latestSpec(repo, key));
            out.put(key.toString(), entry);
        }
        return Map.of("versions", out);
    }

    private Object jvms() {
        String def = Shims.defaultSpec();
        Jdk defJdk = def == null ? null : Toolchain.find(JavaSpec.parse(def));
        return Map.of("jdks", jdks(Jdk.discover(), defJdk));
    }

    static List<Object> jdks(List<Jdk> all, Jdk defJdk) {
        List<Object> out = new ArrayList<>();
        for (Jdk j : all) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", j.name());
            entry.put("home", j.home().toString());
            entry.put("version", j.version());
            entry.put("release", j.major());
            entry.put("distribution", j.distribution());
            if (j.origin() != null) entry.put("origin", j.origin());
            entry.put("managed", j.managed());
            entry.put("nativeImage", j.graal());
            entry.put("debugSymbols", j.debugSymbols());
            entry.put("default", j.equals(defJdk));
            out.add(entry);
        }
        return out;
    }

    private Object search(Map<?, ?> params) {
        if (!(params.get("query") instanceof String query) || query.isBlank()) {
            throw new ApiError(
                    -32602,
                    "\"query\" is required: a word of a group or artifact, or group: and the start of an artifact",
                    null
            );
        }
        int limit = params.get("limit") instanceof Number n ? Math.max(1, Math.min(200, n.intValue())) : 20;
        List<Object> out = new ArrayList<>();
        for (MavenSearch.Hit h : MavenSearch.search(query, limit)) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("key", h.key());
            if (h.latest() != null) entry.put("latest", h.latest());
            out.add(entry);
        }
        return Map.of("results", out);
    }

    private Object resolve(Map<?, ?> params) {
        if (!(params.get("dependencies") instanceof Map<?, ?> deps) || deps.isEmpty()) {
            throw new ApiError(
                    -32602,
                    "\"dependencies\" is required: Maven dependency keys (group:artifact) and their versions",
                    null
            );
        }
        Project project = params.get("dir") instanceof String ? Project.find(dir(params)) : null;
        List<String> repos = project != null ? project.repositories() : List.of();
        MavenRepo repo = new MavenRepo(repos);
        List<Resolver.Root> roots = new ArrayList<>();
        boolean git = false;
        for (Map.Entry<?, ?> d : deps.entrySet()) {
            DepKey key;
            try {
                key = DepKey.parse(String.valueOf(d.getKey()));
            } catch (JpmException e) {
                throw new ApiError(-32602, e.getMessage(), null);
            }
            if (key.isGit() && project == null)
                throw new ApiError(
                        -32602,
                        d.getKey() + " is a Git dependency, which jpm builds in a project: pass \"dir\"",
                        null
                );
            if (!key.isMaven() && !key.isGit())
                throw new ApiError(-32602, d.getKey() + " is not a Maven or Git dependency key", null);
            if (!(d.getValue() instanceof String spec) || spec.isBlank())
                throw new ApiError(-32602, d.getKey() + " needs a version", null);
            git |= key.isGit();
            roots.add(new Resolver.Root("dependencies/resolve", key, spec));
        }
        List<String> classpath = new ArrayList<>();
        for (Path jar : git ? buildClasspath(project, roots, repo) : Install.classpath(roots, repo))
            classpath.add(jar.toString());
        return Map.of("classpath", classpath);
    }

    private static List<Path> buildClasspath(Project project, List<Resolver.Root> roots, MavenRepo repo) {
        Graph g = new Resolver(roots, repo, null).resolve();
        Install.fetch(g, repo);
        Builder b = new Builder(project, g, repo, Env.Mode.DEVELOPMENT);
        List<Graph.Edge> edges = roots.stream()
                .map(r -> new Graph.Edge(ResolveInputs.idOf(r.key()), false, Set.of()))
                .toList();
        List<Path> out = new ArrayList<>();
        for (String id : g.closure(edges, Graph.Walk.RUNTIME)) {
            Graph.Pkg pkg = g.get(id);
            if (pkg != null && (pkg.kind == Graph.Kind.GIT || pkg.kind == Graph.Kind.MAVEN && pkg.hasJar))
                out.addAll(b.paths(id, null));
        }
        return out;
    }

    private Path dir(Map<?, ?> params) {
        if (!(params.get("dir") instanceof String d))
            throw new ApiError(-32602, "\"dir\" is required: the project's folder", null);
        return cwd.resolve(d).toAbsolutePath().normalize();
    }

    private Object load(Map<?, ?> params) {
        Project p = Project.find(dir(params));
        MavenRepo repo = new MavenRepo(p.repositories());
        String before = lock(p);
        Graph g = Install.run(
                p,
                repo,
                new Install.Options(Boolean.TRUE.equals(params.get("frozen")), false, Set.of(), true)
        );
        boolean changed = !Objects.equals(before, lock(p));
        last = new Loaded(p.dir, inputs(p), p, repo, g);
        return new ProjectModel(p, repo, g)
                .compiling(compile(params))
                .project(Boolean.TRUE.equals(params.get("sources")), changed);
    }

    private static boolean compile(Map<?, ?> params) {
        return !Boolean.FALSE.equals(params.get("compile"));
    }

    private ProjectModel model(Map<?, ?> params) {
        Project p = Project.find(dir(params));
        Loaded known = last;
        if (known != null && known.dir().equals(p.dir) && known.inputs().equals(inputs(p)))
            return new ProjectModel(known.project(), known.repo(), known.graph());
        MavenRepo repo = new MavenRepo(p.repositories());
        return new ProjectModel(p, repo, Install.run(p, repo, new Install.Options(false, false, Set.of(), true)));
    }

    private static String inputs(Project p) {
        Hash h = new Hash().add(String.valueOf(lock(p))).add(p.root.file.toString()).add(Hash.sha256(p.root.file));
        for (Project.Module m : p.modules) h.add(m.manifest.file.toString()).add(Hash.sha256(m.manifest.file));
        return h.hex();
    }

    private static List<String> modules(Map<?, ?> params) {
        List<String> names = new ArrayList<>();
        if (params.get("modules") instanceof List<?> l)
            for (Object o : l) names.add(String.valueOf(o));
        return names;
    }

    private Object check(Map<?, ?> params) {
        Set<String> only = new LinkedHashSet<>();
        if (params.get("checks") instanceof List<?> l)
            for (Object x : l) only.add(String.valueOf(x));
        boolean tests = !Boolean.FALSE.equals(params.get("tests"));
        Checker c = new Checker(dir(params), new Checker.Options(tests, only, List.of(), false));
        List<CheckResult> results = c.run();
        List<Object> problems = new ArrayList<>();
        List<Object> ran = new ArrayList<>();
        for (CheckResult r : results) {
            if (r.skipped() == null) ran.add(r.id());
            for (Problem p : r.problems()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("severity", p.severity() == Problem.Severity.ERROR ? "error" : "warning");
                m.put("message", p.message());
                if (p.file() != null) {
                    Map<String, Object> loc = new LinkedHashMap<>();
                    loc.put("file", p.file().toAbsolutePath().normalize().toString());
                    if (p.line() != null) loc.put("line", p.line());
                    m.put("location", loc);
                }
                if (p.hint() != null) m.put("hint", p.hint());
                m.put("check", p.check());
                problems.add(m);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("problems", problems);
        out.put("ran", ran);
        return out;
    }

    private static String lock(Project p) {
        return Files.exists(p.lockFile()) ? Fs.read(p.lockFile()) : null;
    }

    static Map<String, Object> problem(JpmException e) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("severity", "error");
        out.put("message", e.getMessage());
        if (e.location() != null) {
            Map<String, Object> loc = new LinkedHashMap<>();
            loc.put("file", e.file().toString());
            if (e.line() > 0) loc.put("line", e.line());
            out.put("location", loc);
        }
        if (e.hint() != null) out.put("hint", e.hint());
        return out;
    }

    private static Map<String, Object> result(Object id, Object result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private static Map<String, Object> error(Object id, int code, String message, Object data) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("code", code);
        e.put("message", message);
        if (data != null) e.put("data", data);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", e);
        return m;
    }

    private void notify(String method, Object params) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("method", method);
        m.put("params", params);
        send(m);
    }

    private void send(Map<String, Object> msg) {
        try {
            Frames.write(out, Jsonc.write(msg));
        } catch (IOException e) {
            abandoned.run();
            throw new JpmException("jpm api could not write to its client: " + e.getMessage());
        }
    }

    private static String stackTrace(Throwable t) {
        return Log.stackTraceText(t);
    }

    private static final class ApiError extends RuntimeException {
        final int code;
        final Object data;

        ApiError(int code, String message, Object data) {
            super(message);
            this.code = code;
            this.data = data;
        }
    }
}
