package dev.jpm.api.client;

import dev.jpm.api.json.Jsonc;
import dev.jpm.api.model.CheckReport;
import dev.jpm.api.model.Classpaths;
import dev.jpm.api.model.Extension;
import dev.jpm.api.model.KotlinLibrary;
import dev.jpm.api.model.Problem;
import dev.jpm.api.model.Project;
import dev.jpm.api.protocol.Frames;
import dev.jpm.api.protocol.Protocol;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * A connection to the global jpm: it starts {@code jpm api} and talks the jpm protocol (docs/protocol.md) with
 * it. Calls block until jpm answers; they may be made from several threads.
 *
 * <pre>{@code
 * try (JpmClient jpm = JpmClient.start()) {
 *     Project p = jpm.load(Path.of("."), LoadOptions.withSources());
 * }
 * }</pre>
 *
 * @since 0.12.0
 */
public final class JpmClient implements AutoCloseable {
    private static final long CLOSE_SECONDS = 5;

    private final Process process;
    private final OutputStream out;
    private final AtomicInteger ids = new AtomicInteger();
    private final Map<Integer, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
    private final List<BiConsumer<String, String>> logListeners = new CopyOnWriteArrayList<>();
    private volatile String jpmVersion, protocolVersion;
    private volatile List<String> methods = List.of();

    private JpmClient(Process process) {
        this.process = process;
        this.out = process.getOutputStream();
        Thread reader = new Thread(this::read, "jpm-client-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * Starts the global jpm and initializes the connection.
     *
     * @return the connected client
     * @throws JpmNotInstalled  when no jpm is found
     * @throws ProtocolMismatch when the installed jpm speaks another major version of the protocol
     * @since 0.12.0
     */
    public static JpmClient start() {
        return start(List.of(find().toString(), "api"), null, Map.of(), "client", "unknown");
    }

    /**
     * Starts jpm with a given command line, for example a jpm build to test against.
     *
     * @param command       the command, such as {@code [/path/to/jpm, api]}
     * @param workingDir    the folder to start it in, or null for the current one
     * @param env           environment variables to set for it, besides this process's
     * @param clientName    this client's name, which jpm names in error messages
     * @param clientVersion this client's version
     * @return the connected client
     * @throws ProtocolMismatch when that jpm speaks another major version of the protocol
     * @since 0.12.0
     */
    public static JpmClient start(
            List<String> command,
            Path workingDir,
            Map<String, String> env,
            String clientName,
            String clientVersion
    ) {
        ProcessBuilder pb = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
        pb.environment().putAll(env);
        if (workingDir != null) pb.directory(workingDir.toFile());
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new JpmNotInstalled("Could not start " + command.getFirst() + ": " + e.getMessage());
        }
        JpmClient c = new JpmClient(p);
        try {
            Map<String, Object> client = new LinkedHashMap<>();
            client.put("name", clientName);
            client.put("version", clientVersion);
            Map<String, Object> init =
                    c.call("initialize", Map.of("protocolVersion", Protocol.VERSION, "client", client));
            c.jpmVersion = String.valueOf(init.get("jpmVersion"));
            c.protocolVersion = String.valueOf(init.get("protocolVersion"));
            List<String> ms = new ArrayList<>();
            if (init.get("methods") instanceof List<?> l)
                for (Object o : l) ms.add(String.valueOf(o));
            c.methods = List.copyOf(ms);
            return c;
        } catch (RuntimeException e) {
            c.kill();
            throw e;
        }
    }

    /**
     * Finds the global jpm: {@code JPM_EXE}, then {@code $JPM_HOME/bin/jpm}, {@code ~/.jpm/bin/jpm}, then
     * {@code jpm} on PATH.
     *
     * @return the jpm executable
     * @throws JpmNotInstalled when there is none
     * @since 0.12.0
     */
    public static Path find() {
        boolean win = System.getProperty("os.name").toLowerCase().contains("win");
        String exe = win ? "jpm.exe" : "jpm";
        List<Path> candidates = new ArrayList<>();
        String env = System.getenv("JPM_EXE");
        if (env != null && !env.isBlank()) candidates.add(Path.of(env));
        String home = System.getenv("JPM_HOME");
        if (home != null && !home.isBlank()) candidates.add(Path.of(home, "bin", exe));
        candidates.add(Path.of(System.getProperty("user.home"), ".jpm", "bin", exe));
        String path = System.getenv("PATH");
        if (path != null)
            for (String d : path.split(File.pathSeparator))
                if (!d.isBlank()) candidates.add(Path.of(d, exe));
        for (Path c : candidates)
            if (Files.isRegularFile(c) && Files.isExecutable(c)) return c;
        throw new JpmNotInstalled(
                "jpm is not installed: looked for " + exe + " in JPM_EXE, $JPM_HOME/bin, ~/.jpm/bin and on PATH"
        );
    }

    /**
     * The version of the jpm this client talks to.
     *
     * @return such as {@code 0.12.0}
     * @since 0.12.0
     */
    public String jpmVersion() {
        return jpmVersion;
    }

    /**
     * The protocol version that jpm speaks; its major is this client's.
     *
     * @return such as {@code 1.0}
     * @since 0.12.0
     */
    public String protocolVersion() {
        return protocolVersion;
    }

    /**
     * Whether that jpm serves a method; a newer minor version may add some.
     *
     * @param method such as {@code check/run}
     * @return true when it does
     * @since 0.12.0
     */
    public boolean supports(String method) {
        return methods.contains(method);
    }

    /**
     * Listens to jpm's log messages (level and message) while it works on requests.
     *
     * @param listener called on the reader thread
     * @since 0.12.0
     */
    public void onLog(BiConsumer<String, String> listener) {
        logListeners.add(listener);
    }

    /**
     * {@code project/load}: the project at or above {@code dir}, with its dependencies resolved.
     *
     * @param dir     the project's folder, or a module's
     * @param options frozen, sources and compile
     * @return the project
     * @throws JpmError when jpm cannot load it; {@link JpmError#problem()} says where and why
     * @since 0.12.0
     */
    public Project load(Path dir, LoadOptions options) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("dir", dir.toAbsolutePath().toString());
        params.put("frozen", options.frozen());
        params.put("sources", options.sources());
        params.put("compile", options.compile());
        return Results.project(call("project/load", params));
    }

    /**
     * {@code project/classpaths}: every classpath of the named modules, or of all modules.
     *
     * @param dir     the project's folder
     * @param modules module names; empty for all
     * @return classpaths by module name
     * @throws JpmError when jpm cannot load the project
     * @since 0.12.0
     */
    public Map<String, Classpaths> classpaths(Path dir, List<String> modules) {
        return classpaths(dir, modules, true);
    }

    /**
     * {@code project/classpaths}, with or without compiling the modules that a named module is compiled with.
     *
     * @param dir     the project's folder
     * @param modules module names; empty for all
     * @param compile whether their classes are needed; a jpm with protocol 1.9 or older always compiles them
     * @return classpaths by module name
     * @throws JpmError when jpm cannot load the project
     * @since 0.42.0
     */
    @SuppressWarnings("unchecked")
    public Map<String, Classpaths> classpaths(Path dir, List<String> modules, boolean compile) {
        Map<String, Object> r = call(
                "project/classpaths",
                Map.of("dir", dir.toAbsolutePath().toString(), "modules", modules, "compile", compile)
        );
        Map<String, Classpaths> out = new LinkedHashMap<>();
        if (r.get("modules") instanceof Map<?, ?> m)
            m.forEach((k, v) -> out.put(k.toString(), Results.classpaths((Map<String, Object>) v)));
        return out;
    }

    /**
     * {@code project/kotlin} (protocol 1.8): what the Kotlin Multiplatform modules of a project are published as. jpm
     * compiles what is not up to date. Check {@link #supports(String)} first: a jpm with protocol 1.7 or older does not
     * have it.
     *
     * @param dir     the project's folder
     * @param modules module names; empty for all
     * @return the libraries by module name, without the modules that are built for the JVM alone
     * @throws JpmError when jpm cannot compile a module, or this machine cannot build one of its targets
     * @since 0.37.0
     */
    @SuppressWarnings("unchecked")
    public Map<String, KotlinLibrary> kotlin(Path dir, List<String> modules) {
        Map<String, Object> r =
                call("project/kotlin", Map.of("dir", dir.toAbsolutePath().toString(), "modules", modules));
        Map<String, KotlinLibrary> out = new LinkedHashMap<>();
        if (r.get("modules") instanceof Map<?, ?> m)
            m.forEach((k, v) -> out.put(k.toString(), Results.kotlin((Map<String, Object>) v)));
        return out;
    }

    /**
     * {@code extensions/list}: the extensions the project in {@code dir} declares, or the global ones, which only
     * {@code jpm x} runs. jpm reads their manifests; it runs none of them.
     *
     * @param dir the project's folder, or null for the global extensions
     * @return the extensions, the project's first
     * @throws JpmError when jpm cannot load the project
     * @since 0.12.0
     */
    @SuppressWarnings("unchecked")
    public List<Extension> extensions(Path dir) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (dir != null) params.put("dir", dir.toAbsolutePath().toString());
        List<Extension> out = new ArrayList<>();
        if (call("extensions/list", params).get("extensions") instanceof List<?> l) {
            for (Object o : l)
                if (o instanceof Map<?, ?> m) out.add(Results.extension((Map<String, Object>) m));
        }
        return out;
    }

    /**
     * {@code check/run}: runs {@code jpm check} and returns its problems instead of printing them; every check runs even
     * when one fails. jpm's output while it runs comes as log messages ({@link #onLog}).
     *
     * @param dir    the project's folder
     * @param checks check ids to run, such as {@code paths} or {@code format:format}; empty for all
     * @param tests  whether to run the tests too
     * @return the problems and the checks that ran
     * @throws JpmError when jpm cannot run the checks at all
     * @since 0.12.0
     */
    public CheckReport check(Path dir, List<String> checks, boolean tests) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("dir", dir.toAbsolutePath().toString());
        params.put("checks", checks);
        params.put("tests", tests);
        Map<String, Object> r = call("check/run", params);
        List<Problem> problems = new ArrayList<>();
        if (r.get("problems") instanceof List<?> l)
            for (Object o : l) problems.add(Results.problem(o));
        List<String> ran = new ArrayList<>();
        if (r.get("ran") instanceof List<?> l)
            for (Object o : l) ran.add(String.valueOf(o));
        return new CheckReport(List.copyOf(problems), List.copyOf(ran));
    }

    /**
     * {@code dependencies/versions} (protocol 1.1): the versions the Maven repositories have of each {@code group:artifact},
     * oldest first. Check {@link #supports(String)} first: a jpm with protocol 1.0 does not have it.
     *
     * @param dir     the project's folder, whose repositories are asked too; null for Maven Central only
     * @param keys    Maven dependency keys
     * @param refresh whether to ask the repositories again instead of reading the cached metadata
     * @return for each key, its versions and, under {@code latest}, the newest that is not a prerelease or snapshot
     * @throws JpmError when jpm cannot answer, for example for a key that is not a Maven key
     * @since 0.14.0
     */
    @SuppressWarnings("unchecked")
    public Map<String, Map<String, Object>> versions(Path dir, List<String> keys, boolean refresh) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (dir != null) params.put("dir", dir.toAbsolutePath().toString());
        params.put("keys", keys);
        params.put("refresh", refresh);
        Map<String, Object> r = call("dependencies/versions", params);
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (r.get("versions") instanceof Map<?, ?> m)
            for (Map.Entry<?, ?> e : m.entrySet())
                out.put(String.valueOf(e.getKey()), (Map<String, Object>) e.getValue());
        return out;
    }

    /**
     * {@code dependencies/resolve} (protocol 1.2): resolves Maven dependencies in a graph of their own, apart from any
     * project's, downloads them and returns their jars, for tools that load a library at run time (a formatter, a code
     * generator). Check {@link #supports(String)} first: a jpm with protocol 1.1 or older does not have it.
     *
     * @param dir          the project's folder, whose repositories are asked too; null for Maven Central only
     * @param dependencies Maven dependency keys ({@code group:artifact}) and their versions, in any syntax jpm reads
     * @return the jars of the dependencies and of everything they need at run time
     * @throws JpmError when jpm cannot resolve them, for example a version that does not exist
     * @since 0.15.0
     */
    public List<Path> resolve(Path dir, Map<String, String> dependencies) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (dir != null) params.put("dir", dir.toAbsolutePath().toString());
        params.put("dependencies", dependencies);
        Map<String, Object> r = call("dependencies/resolve", params);
        List<Path> out = new ArrayList<>();
        if (r.get("classpath") instanceof List<?> l)
            for (Object o : l) out.add(Path.of(String.valueOf(o)));
        return out;
    }

    /**
     * {@code dependencies/search} (protocol 1.2): Maven packages whose coordinates match {@code query}, for completing
     * {@code group:artifact}: first those in jpm's download cache, then what Maven Central's search finds. Check
     * {@link #supports(String)} first: a jpm with protocol 1.1 or older does not have it.
     *
     * @param query a word of a group or artifact, such as {@code guava}, or a group, a colon and the start of an
     *              artifact, such as {@code com.google.guava:gu}
     * @param limit how many to return at most
     * @return each package's {@code key} ({@code group:artifact}) and, when the search service says, its {@code latest}
     * version
     * @throws JpmError when jpm cannot search and has nothing cached that matches
     * @since 0.15.0
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> search(String query, int limit) {
        Map<String, Object> r = call("dependencies/search", Map.of("query", query, "limit", limit));
        List<Map<String, Object>> out = new ArrayList<>();
        if (r.get("results") instanceof List<?> l)
            for (Object o : l)
                if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        return out;
    }

    /**
     * {@code schema/manifest}: the JSON Schema of {@code project.jsonc} that this jpm reads.
     *
     * @return the schema, as {@link Jsonc#parse(String)} gives JSON
     * @since 0.12.0
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> manifestSchema() {
        return (Map<String, Object>) call("schema/manifest", Map.of()).get("schema");
    }

    /**
     * Sends a request and waits for its result.
     *
     * @param method the method
     * @param params its params
     * @return the result object (an empty map for a null result)
     * @throws JpmError when jpm answers with an error
     * @since 0.12.0
     */
    public Map<String, Object> call(String method, Map<String, Object> params) {
        return call(method, params, 0);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(String method, Map<String, Object> params, long seconds) {
        int id = ids.incrementAndGet();
        CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
        pending.put(id, f);
        if (seconds > 0) f.orTimeout(seconds, TimeUnit.SECONDS);
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("method", method);
        msg.put("params", params);
        try {
            Frames.write(out, Jsonc.write(msg));
            Map<String, Object> response = f.get();
            if (response.get("error") instanceof Map<?, ?> e) {
                int code = e.get("code") instanceof Number n ? n.intValue() : -32603;
                String message = String.valueOf(e.get("message"));
                if (code == Protocol.PROTOCOL_MISMATCH) throw new ProtocolMismatch(message);
                throw new JpmError(code, message, Results.problem(e.get("data")));
            }
            return response.get("result") instanceof Map<?, ?> r ? (Map<String, Object>) r : Map.of();
        } catch (IOException e) {
            throw new JpmError(-32603, "jpm api could not be reached: " + e.getMessage(), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmError(Protocol.CANCELLED, "interrupted", null);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof TimeoutException)
                throw new JpmError(-32603, "jpm api did not answer " + method + " in " + seconds + " s", null);
            throw new JpmError(-32603, "jpm api stopped: " + e.getCause().getMessage(), null);
        } finally {
            pending.remove(id);
        }
    }

    @SuppressWarnings("unchecked")
    private void read() {
        InputStream in = process.getInputStream();
        try {
            String text;
            while ((text = Frames.read(in)) != null) {
                Map<String, Object> msg = (Map<String, Object>) Jsonc.parse(text);
                if (msg.get("id") instanceof Number n) {
                    CompletableFuture<Map<String, Object>> f = pending.get(n.intValue());
                    if (f != null) f.complete(msg);
                } else if ("log".equals(msg.get("method")) && msg.get("params") instanceof Map<?, ?> p) {
                    for (BiConsumer<String, String> l : logListeners)
                        l.accept(String.valueOf(p.get("level")), String.valueOf(p.get("message")));
                }
            }
        } catch (IOException | RuntimeException e) {
            pending.values().forEach(f -> f.completeExceptionally(e));
            return;
        }
        pending.values().forEach(f -> f.completeExceptionally(new IOException("jpm api closed the connection")));
    }

    /**
     * Shuts jpm down ({@code shutdown}, then {@code exit}) and waits for it to end. When a request of another thread is
     * still running, when this thread is interrupted, or when jpm does not end in time, jpm and every process it started
     * are killed: closing never waits for work nobody reads the result of.
     */
    @Override
    public void close() {
        if (!process.isAlive()) return;
        if (!pending.isEmpty()) {
            kill();
            return;
        }
        List<ProcessHandle> children = process.descendants().toList();
        try {
            call("shutdown", Map.of(), CLOSE_SECONDS);
            Map<String, Object> exit = new LinkedHashMap<>();
            exit.put("jsonrpc", "2.0");
            exit.put("method", "exit");
            Frames.write(out, Jsonc.write(exit));
            out.close();
            if (!process.waitFor(CLOSE_SECONDS, TimeUnit.SECONDS)) kill();
        } catch (IOException | RuntimeException e) {
            kill();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            kill();
        } finally {
            children.forEach(ProcessHandle::destroyForcibly);
        }
    }

    private void kill() {
        List<ProcessHandle> tree = new ArrayList<>(process.descendants().toList());
        tree.add(process.toHandle());
        tree.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }
}
