package dev.jpm.lsp.impl;

import dev.jpm.api.log.Log;
import dev.jpm.lsp.LanguageServer;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class ExtensionServer {
    private static final long STABLE_NANOS = TimeUnit.MINUTES.toNanos(5);

    final LanguageServer.Provider provider;
    final int rank;
    private final LanguageServer.Limits limits;
    private final Object initialize;
    private final ScheduledExecutorService timers;
    private final Consumer<Runnable> main;
    private final Diagnostics diagnostics;
    private final Map<String, Document> open = new LinkedHashMap<>();
    private volatile Connection connection;
    private long started;
    private int failures;
    private boolean stopped;

    ExtensionServer(
            LanguageServer.Provider provider,
            int rank,
            LanguageServer.Limits limits,
            Object initialize,
            ScheduledExecutorService timers,
            Consumer<Runnable> main,
            Diagnostics diagnostics
    ) {
        this.provider = provider;
        this.rank = rank;
        this.limits = limits;
        this.initialize = initialize;
        this.timers = timers;
        this.main = main;
        this.diagnostics = diagnostics;
    }

    boolean offers(String feature) {
        return provider.lsp().features().contains(feature);
    }

    boolean has(Document d) {
        return open.containsKey(d.key);
    }

    void open(Document d) {
        Path root = provider.root().toAbsolutePath().normalize();
        if (d.path == null
                || !d.path.startsWith(root)
                || !provider.lsp().handles(root.relativize(d.path), d.language))
            return;
        open.put(d.key, d);
        if (connection == null) connect();
        else connection.open(d);
    }

    void change(Document d) {
        if (open.replace(d.key, d) != null && connection != null) connection.change(d);
    }

    void save(Document d) {
        if (has(d) && connection != null) connection.save(d);
    }

    void close(Document d) {
        if (open.remove(d.key) != null && connection != null) connection.close(d);
    }

    void send(String method, Object params) {
        if (connection != null) connection.send(method, params, null);
    }

    Connection connect() {
        if (connection == null && !stopped) {
            started = System.nanoTime();
            connection = new Connection(provider, limits, initialize, timers, new Connection.Listener() {
                @Override
                public void diagnostics(Connection from, Object params) {
                    main.accept(() -> publish(from, params));
                }

                @Override
                public void closed(Connection from, String reason) {
                    main.accept(() -> ended(from, reason));
                }
            });
            open.values().forEach(connection::open);
            connection.start();
        }
        return connection;
    }

    private void publish(Connection from, Object params) {
        if (from != connection || !offers("diagnostics")) return;
        if (!(Rpc.at(params, "uri") instanceof String uri)) return;
        diagnostics.set(
                uri,
                rank,
                Rpc.list(params, "diagnostics")
                        .stream()
                        .map(d -> (Object) d)
                        .filter(d -> Rpc.isRange(Rpc.at(d, "range")) && Rpc.at(d, "message") instanceof String)
                        .filter(d -> !Diagnostics.JPM.equals(Rpc.at(d, "source")))
                        .toList()
        );
    }

    private void ended(Connection from, String reason) {
        if (from != connection || stopped) return;
        connection = null;
        diagnostics.clear(rank);
        if (System.nanoTime() - started > STABLE_NANOS) failures = 0;
        if (++failures > limits.restarts()) {
            stopped = true;
            Log.error("the language server of " + provider.id() + " stopped: " + reason + "; it failed " + failures
                    + " times and is not started again");
            return;
        }
        Log.warn("the language server of " + provider.id() + " stopped: " + reason + "; starting it again");
        timers.schedule(() -> main.accept(() -> {
            if (!open.isEmpty()) connect();
        }), 200L * failures, TimeUnit.MILLISECONDS);
    }

    void kill() {
        Connection c = connection;
        if (c != null) c.close("jpm lsp was killed");
    }

    Connection shutdown() {
        stopped = true;
        if (connection != null) connection.finish();
        return connection;
    }
}
