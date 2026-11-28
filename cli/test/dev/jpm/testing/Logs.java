package dev.jpm.testing;

import dev.jpm.api.log.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * What a test's code prints, through {@link Log#sink}: caught or thrown away instead of reaching the console.
 */
public final class Logs {
    private Logs() {
    }

    /**
     * Runs {@code r} and returns every message it logged, one per line.
     */
    public static String capture(Runnable r) {
        List<String> out = new ArrayList<>();
        Log.sink((level, message) -> out.add(message));
        try {
            r.run();
        } finally {
            Log.sink(null);
        }
        return String.join("\n", out);
    }

    /**
     * Runs {@code r} without printing what it logs.
     */
    public static void quietly(Runnable r) {
        capture(r);
    }
}
