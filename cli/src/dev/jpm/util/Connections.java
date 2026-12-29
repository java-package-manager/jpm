package dev.jpm.util;

import java.util.concurrent.Semaphore;

/**
 * How many connections to repositories and Git servers jpm has open at a time, however many threads want one.
 */
public final class Connections {
    /**
     * The most connections at a time.
     */
    public static final int MAX = 10;

    private static final Semaphore FREE = new Semaphore(MAX);

    private Connections() {
    }

    /**
     * Waits until there is room for one more connection. It must not be asked for while the thread holds one.
     */
    public static Slot open() {
        FREE.acquireUninterruptibly();
        return new Slot();
    }

    /**
     * Room for one connection, until it is closed.
     */
    public static final class Slot implements AutoCloseable {
        private boolean closed;

        private Slot() {
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            FREE.release();
        }
    }
}
