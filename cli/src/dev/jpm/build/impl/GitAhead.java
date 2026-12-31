package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

public final class GitAhead implements AutoCloseable {
    private static final int BUILDS = 4;
    private static final int SECONDS_TO_STOP = 10;
    private final Map<String, Build> builds = new HashMap<>();
    private ExecutorService pool;

    public static final class Build {
        private final Object owner;
        private final String id;
        private final List<Build> needs;
        private final List<Runnable> said = new ArrayList<>();
        private final CompletableFuture<Path> jar = new CompletableFuture<>();

        private Build(Object owner, String id, List<Build> needs) {
            this.owner = owner;
            this.id = id;
            this.needs = needs;
        }

        public String id() {
            return id;
        }

        public Path jar() {
            try {
                return jar.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException r) throw r;
                if (e.getCause() instanceof Error r) throw r;
                throw e;
            }
        }

        private void say() {
            needs.forEach(Build::say);
            if (!jar.isDone()) {
                try (Log.Progress ignored = Log.working("Building", id)) {
                    jar.handle((path, failure) -> null).join();
                }
            }
            synchronized (said) {
                said.forEach(Runnable::run);
                said.clear();
            }
        }
    }

    public Build of(Object owner, String id) {
        Build b = builds.get(id);
        return b != null && b.owner == owner ? b : null;
    }

    public boolean started(String id) {
        return builds.containsKey(id);
    }

    public Build start(Object owner, String id, List<Build> needs, Function<Consumer<Runnable>, Path> build) {
        if (pool == null)
            pool = Executors.newFixedThreadPool(
                    Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, BUILDS),
                    Thread.ofPlatform().daemon().factory()
            );
        Build b = new Build(owner, id, List.copyOf(needs));
        builds.put(id, b);
        pool.execute(() -> {
            try {
                b.jar.complete(build.apply(line -> {
                    synchronized (b.said) {
                        b.said.add(line);
                    }
                }));
            } catch (Throwable e) {
                b.jar.completeExceptionally(e);
            }
        });
        return b;
    }

    public Path await(Build b) {
        b.say();
        return b.jar();
    }

    public void finish(String id) {
        Build b = builds.get(id);
        if (b != null) b.jar.handle((path, failure) -> null).join();
    }

    @Override
    public void close() {
        if (pool == null) return;
        pool.shutdownNow();
        builds.values().forEach(b -> b.jar.completeExceptionally(new JpmException("The build was stopped")));
        try {
            if (!pool.awaitTermination(SECONDS_TO_STOP, TimeUnit.SECONDS)) Log.debug("still building Git dependencies");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
