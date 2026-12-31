package dev.jpm.util;

import dev.jpm.api.log.Log;
import sun.misc.Signal;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/**
 * Runs external processes.
 */
public final class Exec {
    private static final Set<Process> OWNED = ConcurrentHashMap.newKeySet();
    private static final ReentrantReadWriteLock STARTING = new ReentrantReadWriteLock();

    static {
        hooksOnSignals();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            STARTING.writeLock().lock();
            OWNED.forEach(Process::destroy);
        }));
    }

    private Exec() {
    }

    /**
     * Has the shutdown hooks run when this process is told to end with a signal (SIGTERM or SIGHUP). A JVM does so by itself;
     * the native binary would end without them, and leave what they are to end running.
     */
    @SuppressWarnings("restriction")
    public static void hooksOnSignals() {
        for (String name : List.of("HUP", "TERM")) {
            try {
                Signal.handle(new Signal(name), signal -> System.exit(128 + signal.getNumber()));
            } catch (IllegalArgumentException e) {
                Log.debug("SIG" + name + " is not handled: " + e.getMessage());
            }
        }
    }

    /**
     * The exit code and output of a process.
     */
    public record Result(int exit, String out, String err) {
        /**
         * True for exit code 0.
         */
        public boolean ok() {
            return exit == 0;
        }
    }

    /**
     * Runs and captures output.
     */
    public static Result capture(Path dir, List<String> cmd) {
        return capture(dir, cmd, Map.of());
    }

    /**
     * Runs a command with extra environment variables and returns its exit code and output.
     */
    public static Result capture(Path dir, List<String> cmd, Map<String, String> env) {
        Log.debug("$ " + String.join(" ", cmd) + (dir != null ? "  (in " + dir + ")" : ""));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (dir != null) pb.directory(dir.toFile());
        pb.environment().remove("JPM_AS");
        pb.environment().putAll(env);
        try {
            Process p = startOwned(pb);
            p.getOutputStream().close();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread t = new Thread(() -> copy(p.getErrorStream(), err));
            t.start();
            byte[] out = p.getInputStream().readAllBytes();
            int code = p.waitFor();
            t.join();
            return new Result(code, new String(out, StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw JpmException.io("Could not run " + cmd.getFirst(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
    }

    /**
     * Runs with inherited stdio and returns the exit code. While a protocol has jpm's stdin and stdout
     * ({@link Log#sunk()}), the command gets an empty input and its output goes to stderr.
     */
    public static int inherit(Path dir, List<String> cmd, Map<String, String> env) {
        Log.debug("$ " + String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
        if (Log.sunk()) pb.redirectInput(ProcessBuilder.Redirect.PIPE).redirectOutput(ProcessBuilder.Redirect.PIPE);
        if (dir != null) pb.directory(dir.toFile());
        pb.environment().remove("JPM_AS");
        pb.environment().putAll(env);
        try (Log.Paused ignored = Log.pause()) {
            Process p = startOwned(pb);
            if (Log.sunk()) p.getOutputStream().close();
            if (Log.sunk()) p.getInputStream().transferTo(Log.stderr());
            return p.waitFor();
        } catch (IOException e) {
            throw JpmException.io("Could not run " + cmd.getFirst(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        }
    }

    /**
     * Like {@link #inherit}, but passes the output on through the log, so that a progress line can stay below it. Output
     * that comes after the process has ended, from a daemon it started, is not waited for.
     */
    public static int relay(Path dir, List<String> cmd, Map<String, String> env) {
        Log.debug("$ " + String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectInput(ProcessBuilder.Redirect.INHERIT);
        if (dir != null) pb.directory(dir.toFile());
        pb.environment().remove("JPM_AS");
        pb.environment().putAll(env);
        try {
            Process p = startOwned(pb);
            Thread out = Thread.ofPlatform().daemon().start(() -> pass(p.getInputStream(), false));
            Thread err = Thread.ofPlatform().daemon().start(() -> pass(p.getErrorStream(), true));
            int code = p.waitFor();
            out.join(1000);
            err.join(1000);
            return code;
        } catch (IOException e) {
            throw JpmException.io("Could not run " + cmd.getFirst(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        }
    }

    /**
     * A command line, where it runs and what it finds in its environment besides what this process has.
     */
    public record Command(Path dir, List<String> cmd, Map<String, String> env) {
    }

    /**
     * Runs commands, {@code jobs} at a time, each with an empty input. Their output is passed on through the log as if
     * they ran one after another: {@link Relay#next()} passes on that of the next one while it runs.
     */
    public static Relay relay(List<Command> commands, int jobs) {
        return new Relay(commands, jobs);
    }

    /**
     * See {@link #relay(List, int)}. Closing it ends the commands that still run.
     */
    public static final class Relay implements AutoCloseable {
        private final List<Relayed> all;
        private final ExecutorService pool;
        private int next;

        private Relay(List<Command> commands, int jobs) {
            all = commands.stream().map(Relayed::new).toList();
            pool = Executors.newFixedThreadPool(jobs, Thread.ofPlatform().daemon().factory());
            all.forEach(pool::execute);
        }

        /**
         * Passes on the output of the next command until it has ended, and returns its exit code.
         */
        public int next() {
            return next((bytes, stderr) -> Log.child(bytes, bytes.length, stderr));
        }

        /**
         * Hands the output of the next command to {@code output}, with whether the command wrote it to stderr, until it
         * has ended, and returns its exit code.
         */
        public int next(BiConsumer<byte[], Boolean> output) {
            Relayed r = all.get(next++);
            Log.debug("$ " + String.join(" ", r.command.cmd()));
            try {
                return r.pass(output);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new JpmException("Interrupted");
            }
        }

        @Override
        public void close() {
            pool.shutdownNow();
            all.forEach(Relayed::end);
        }
    }

    private static final class Relayed implements Runnable {
        private static final int WAITING_CHUNKS = 2048;
        private static final long LATE_NANOS = 1_000_000_000L;
        private final Command command;
        private final BlockingQueue<Chunk> chunks = new ArrayBlockingQueue<>(WAITING_CHUNKS);
        private final CompletableFuture<Integer> exit = new CompletableFuture<>();
        private final AtomicInteger open = new AtomicInteger(2);
        private final List<Thread> readers = new CopyOnWriteArrayList<>();
        private volatile Process process;

        private record Chunk(byte[] bytes, boolean stderr) {
        }

        private Relayed(Command command) {
            this.command = command;
        }

        @Override
        public void run() {
            ProcessBuilder pb = new ProcessBuilder(command.cmd());
            if (command.dir() != null) pb.directory(command.dir().toFile());
            pb.environment().remove("JPM_AS");
            pb.environment().putAll(command.env());
            try {
                Process p = startOwned(pb);
                process = p;
                p.getOutputStream().close();
                readers.add(Thread.ofPlatform().daemon().start(() -> read(p.getInputStream(), false)));
                readers.add(Thread.ofPlatform().daemon().start(() -> read(p.getErrorStream(), true)));
                exit.complete(p.waitFor());
            } catch (IOException e) {
                exit.completeExceptionally(JpmException.io("Could not run " + command.cmd().getFirst(), e));
            } catch (InterruptedException e) {
                exit.complete(130);
                end();
            }
        }

        private void read(InputStream in, boolean stderr) {
            byte[] buffer = new byte[8192];
            try {
                for (int n; (n = in.read(buffer)) >= 0; ) chunks.put(new Chunk(Arrays.copyOf(buffer, n), stderr));
            } catch (IOException e) {
                Log.trace("output ended: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                open.decrementAndGet();
            }
        }

        private int pass(BiConsumer<byte[], Boolean> output) throws InterruptedException {
            long quiet = System.nanoTime();
            while (true) {
                boolean ended = exit.isDone(), closed = open.get() == 0;
                Chunk c = chunks.poll(10, TimeUnit.MILLISECONDS);
                if (c != null) {
                    output.accept(c.bytes(), c.stderr());
                    quiet = System.nanoTime();
                } else if (ended
                        && (closed || exit.isCompletedExceptionally() || System.nanoTime() - quiet > LATE_NANOS)) {
                    readers.forEach(Thread::interrupt);
                    return code();
                }
            }
        }

        private int code() {
            try {
                return exit.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof JpmException j) throw j;
                throw e;
            }
        }

        private void end() {
            Process p = process;
            if (p != null) p.destroy();
            readers.forEach(Thread::interrupt);
        }
    }

    private static void pass(InputStream in, boolean stderr) {
        byte[] buffer = new byte[8192];
        try {
            for (int n; (n = in.read(buffer)) >= 0; ) Log.child(buffer, n, stderr);
        } catch (IOException e) {
            Log.trace("output ended: " + e.getMessage());
        }
    }

    /**
     * Starts a process that ends with this jpm: when this process is told to end while the started one still runs, that one
     * is told to end too. What it started is its own to end. Once this process ends, this method starts nothing and does
     * not return.
     */
    public static Process startOwned(ProcessBuilder pb) throws IOException {
        STARTING.readLock().lock();
        try {
            Process p = pb.start();
            OWNED.add(p);
            p.onExit().thenRun(() -> OWNED.remove(p));
            return p;
        } finally {
            STARTING.readLock().unlock();
        }
    }

    /**
     * Starts a process with inherited stdio without waiting.
     */
    public static Process start(Path dir, List<String> cmd, Map<String, String> env) {
        Log.debug("$ " + String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
        if (dir != null) pb.directory(dir.toFile());
        pb.environment().remove("JPM_AS");
        pb.environment().putAll(env);
        try {
            return pb.start();
        } catch (IOException e) {
            throw JpmException.io("Could not run " + cmd.getFirst(), e);
        }
    }

    /**
     * Runs a command and fails, with its error output, unless it exits with 0.
     */
    public static Result checked(Path dir, List<String> cmd) {
        Result r = capture(dir, cmd);
        if (!r.ok()) {
            throw new JpmException(String.join(" ", cmd) + " failed (exit " + r.exit + "):\n" + r.err.strip());
        }
        return r;
    }

    /**
     * A mutable command line.
     */
    public static List<String> cmd(String... parts) {
        return new ArrayList<>(List.of(parts));
    }

    private static void copy(InputStream in, ByteArrayOutputStream out) {
        try {
            in.transferTo(out);
        } catch (IOException ignored) {
        }
    }

    /**
     * Finds an executable on PATH.
     */
    public static Path which(String name) {
        return which(name, null);
    }

    /**
     * Like {@link #which(String)}, skipping one directory (jpm's own bin folder, which holds the shims).
     */
    public static Path which(String name, Path skip) {
        return which(name, skip, p -> false);
    }

    /**
     * Like {@link #which(String, Path)}, also skipping every candidate for which {@code skipFile} is true.
     */
    public static Path which(String name, Path skip, Predicate<Path> skipFile) {
        String path = System.getenv("PATH");
        if (path == null) return null;
        boolean win = System.getProperty("os.name").toLowerCase().contains("win");
        Path skipNorm = skip == null ? null : skip.toAbsolutePath().normalize();
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isEmpty()) continue;
            if (skipNorm != null && Path.of(dir).toAbsolutePath().normalize().equals(skipNorm)) continue;
            for (String ext : win ? new String[]{".exe", ".cmd", ".bat", ""} : new String[]{""}) {
                Path p = Path.of(dir, name + ext);
                if (Files.isExecutable(p) && !Files.isDirectory(p) && !skipFile.test(p)) return p;
            }
        }
        return null;
    }
}
