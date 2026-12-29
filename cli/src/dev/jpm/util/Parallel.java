package dev.jpm.util;

import dev.jpm.api.log.Log;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * Asks servers about many things at once, {@link Connections#MAX} at a time, behind one progress line.
 */
public final class Parallel {
    private Parallel() {
    }

    /**
     * What {@code ask} answers for each of {@code items}, in their order, while a line such as
     * {@code Checking [=>    ] 4/66 dependencies: github:me/shop} shows how far it is. When some fail, the failure of
     * the first of them is thrown, once all are done.
     *
     * @param verb  what is happening, such as {@code Checking}
     * @param label what the items are, such as {@code dependencies}
     * @param name  how an item is shown
     */
    public static <T, R> Map<T, R> ask(
            String verb,
            String label,
            Collection<T> items,
            Function<T, String> name,
            Function<T, R> ask
    ) {
        Map<T, R> out = new LinkedHashMap<>();
        if (items.isEmpty()) return out;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(Connections.MAX, items.size()), Parallel::daemon);
        try (Log.Progress progress = Log.progress(verb, label, items.size())) {
            Map<T, Future<R>> answers = new LinkedHashMap<>();
            for (T item : items) {
                answers.put(item, pool.submit(() -> {
                    progress.item(name.apply(item));
                    try {
                        return ask.apply(item);
                    } finally {
                        progress.advance();
                    }
                }));
            }
            List<Throwable> failures = new ArrayList<>();
            for (Map.Entry<T, Future<R>> e : answers.entrySet()) {
                try {
                    out.put(e.getKey(), e.getValue().get());
                } catch (ExecutionException x) {
                    failures.add(x.getCause());
                }
            }
            if (!failures.isEmpty()) {
                Throwable first = failures.getFirst();
                if (first instanceof RuntimeException r) throw r;
                if (first instanceof Error r) throw r;
                throw new JpmException(String.valueOf(first));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        } finally {
            pool.shutdownNow();
        }
        return out;
    }

    private static Thread daemon(Runnable r) {
        Thread t = new Thread(r, "jpm-ask");
        t.setDaemon(true);
        return t;
    }
}
