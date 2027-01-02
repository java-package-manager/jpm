package dev.jpm.resolve;

import dev.jpm.BuildConfig;
import dev.jpm.DepKey;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Dependencies an extension provides: {@code ext:<extension>/<name>}, such as {@code ext:paperweight/server}, where
 * {@code <extension>} is the last part of the id of an extension installed with {@code jpm add -g}. jpm runs its
 * {@code "resolve"} with {@code <name> <version>} appended, which prepares whatever it provides and prints one JSON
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
 */
public final class ExtensionDeps {
    private ExtensionDeps() {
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

    private static final Map<String, Result> MEMO = new ConcurrentHashMap<>();

    /**
     * What {@code key} is at {@code spec}: runs the extension once per key and spec in this process.
     */
    public static Result resolve(DepKey key, String spec) {
        String memoKey = key + "@" + spec;
        synchronized (MEMO) {
            Result cached = MEMO.get(memoKey);
            if (cached != null) return cached;
            Result r = run(key, spec);
            MEMO.put(memoKey, r);
            MEMO.putIfAbsent(key + "@" + r.version(), r);
            return r;
        }
    }

    private static Result run(DepKey key, String spec) {
        String ext = key.group(), name = key.artifact();
        InstalledExtension provider = null;
        for (InstalledExtension e : InstalledExtension.global(true)) {
            if (e.descriptor().shortName().equals(ext)) provider = e;
        }
        if (provider == null) {
            throw new JpmException(key + " is provided by the extension " + ext + ", which is not installed")
                    .withHint("install it with `jpm add -g <its dependency>`; its id must end in /" + ext);
        }
        if (provider.descriptor().resolve().isEmpty()) {
            throw new JpmException(key + ": the extension " + provider.id()
                    + " provides no dependencies (its manifest has no \"resolve\")");
        }
        InstalledExtension.Launch launch =
                provider.launch(provider.descriptor().resolve(), List.of(name, spec == null ? "" : spec.strip()));
        List<String> cmd = launch.command();
        Log.debug("extension dependency: " + String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT);
        pb.environment().putAll(launch.env());
        pb.environment().put("JPM_EXE", Self.exe());
        pb.environment().put("JPM_VERSION_OF_JPM", BuildConfig.VERSION);
        pb.environment().putAll(Log.childEnv());
        pb.environment().putAll(BuildLock.childEnv());
        pb.environment().put("JPM_HOME", Fs.home().toString());
        if (Fs.offline()) pb.environment().put("JPM_OFFLINE", "1");
        String out;
        int code;
        try {
            Process p = Exec.startOwned(pb);
            p.getOutputStream().close();
            try (InputStream in = p.getInputStream()) {
                out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            code = p.waitFor();
        } catch (IOException e) {
            throw JpmException.io("Could not run " + cmd.getFirst(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
        if (code != 0) throw new JpmException(ext + " could not provide " + key + " " + spec + " (exit " + code + ")");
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
