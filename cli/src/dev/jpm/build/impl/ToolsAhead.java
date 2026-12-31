package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.util.JpmException;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class ToolsAhead implements AutoCloseable {
    private static final int THREADS = 8;
    private static final int SECONDS_TO_STOP = 10;
    private final Map<String, Future<?>> loading = new HashMap<>();
    private ExecutorService pool;

    public void start(String key, Runnable load) {
        if (loading.containsKey(key)) return;
        if (pool == null) pool = Executors.newFixedThreadPool(THREADS, Thread.ofPlatform().daemon().factory());
        loading.put(key, pool.submit(load));
    }

    public void await(String key) {
        Future<?> load = loading.get(key);
        if (load == null) return;
        try {
            load.get();
        } catch (ExecutionException e) {
            Log.debug("loading build tools ahead failed: " + e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
    }

    @Override
    public void close() {
        if (pool == null) return;
        pool.shutdownNow();
        try {
            if (!pool.awaitTermination(SECONDS_TO_STOP, TimeUnit.SECONDS)) Log.debug("still loading build tools");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
