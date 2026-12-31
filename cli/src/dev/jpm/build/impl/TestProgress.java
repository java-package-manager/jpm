package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public final class TestProgress implements AutoCloseable {
    private static final String CLASS = "jpm.internal.TestProgressListener";
    private static final String PROPERTY = "jpm.test.progress";
    private static final String SERVICE = "META-INF/services/org.junit.platform.launcher.TestExecutionListener";

    private final List<Events> events;
    private final Log.Progress progress;
    private final Thread reader;
    private volatile boolean closed;
    private long total, done, failed;
    private String item = "starting the test JVM";

    private static final class Events {
        private final Path file;
        private long offset;
        private String rest = "";

        private Events(Path file) {
            this.file = file;
        }
    }

    public static TestProgress of(List<Path> events) {
        events.forEach(e -> Fs.write(e, ""));
        return new TestProgress(events);
    }

    private TestProgress(List<Path> events) {
        this.events = events.stream().map(Events::new).toList();
        this.progress = Log.progress("Testing", "tests", 0);
        this.progress.item(item);
        this.reader = Thread.ofPlatform().daemon().name("jpm-test-progress").start(this::follow);
    }

    public static Path listener(Jdk jdk, List<Path> launcher) {
        String key = new Hash()
                .add(SOURCE)
                .add(jdk.id())
                .add(launcher.stream().map(Path::toString).collect(Collectors.joining("\n")))
                .hex();
        Path cache = Fs.home().resolve("cache").resolve("test-progress");
        Path dir = cache.resolve(key);
        if (Files.isDirectory(dir)) return dir;
        Path tmp = cache.resolve(key + "." + ProcessHandle.current().pid());
        try {
            Path source = tmp.resolve(CLASS.replace('.', '/') + ".java");
            Fs.write(source, SOURCE);
            Fs.write(tmp.resolve(SERVICE), CLASS + "\n");
            Exec.Result r = Exec.capture(
                    tmp,
                    List.of(
                            jdk.javac(),
                            "-proc:none",
                            "-encoding",
                            "UTF-8",
                            "-cp",
                            launcher.stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator)),
                            "-d",
                            tmp.toString(),
                            source.toString()
                    )
            );
            if (!r.ok()) {
                Log.debug("no progress for each test: " + r.err().strip());
                return null;
            }
            Files.delete(source);
            Files.move(tmp, dir);
            return dir;
        } catch (IOException | JpmException e) {
            Log.debug("no progress for each test: " + e.getMessage());
            return Files.isDirectory(dir) ? dir : null;
        } finally {
            Fs.deleteTree(tmp);
        }
    }

    public static List<String> relayed(List<String> command, Path events) {
        List<String> cmd = new ArrayList<>(command);
        if (events != null) cmd.add(1, "-D" + PROPERTY + "=" + events);
        String encoding = System.getProperty("stdout.encoding");
        if (encoding != null && Log.interactive())
            cmd.addAll(1, List.of("-Dstdout.encoding=" + encoding, "-Dsun.stdout.encoding=" + encoding));
        return cmd;
    }

    public static int run(Path dir, List<String> command, Map<String, String> env, Path events) {
        try (TestProgress ignored = of(List.of(events))) {
            return Exec.relay(dir, relayed(command, events), env);
        }
    }

    private void follow() {
        while (!closed) {
            try {
                for (Events e : events) {
                    try (InputStream in = Files.newInputStream(e.file)) {
                        in.skipNBytes(e.offset);
                        byte[] more = in.readAllBytes();
                        e.offset += more.length;
                        if (more.length > 0) read(e, new String(more, StandardCharsets.ISO_8859_1));
                    }
                }
                progress.update(done, total);
                progress.item(text());
                Thread.sleep(100);
            } catch (IOException e) {
                Log.trace("no progress for each test: " + e.getMessage());
                return;
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    TestProgress() {
        events = List.of(new Events(null));
        progress = null;
        reader = null;
    }

    void read(String more) {
        read(events.getFirst(), more);
    }

    private void read(Events from, String more) {
        String[] lines = (from.rest + more).split("\n", -1);
        from.rest = lines[lines.length - 1];
        for (int i = 0; i < lines.length - 1; i++) {
            String line = lines[i];
            String value = line.substring(Math.min(line.length(), 2));
            switch (line.isEmpty() ? ' ' : line.charAt(0)) {
                case 't' -> total += Long.parseLong(value);
                case 's' -> item = new String(value.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
                case 'd' -> done += Long.parseLong(value);
                case 'f' -> failed++;
                default -> {
                }
            }
        }
    }

    String text() {
        return failed == 0 ? item : failed + " failed, " + item;
    }

    long done() {
        return done;
    }

    long total() {
        return total;
    }

    @Override
    public void close() {
        closed = true;
        reader.interrupt();
        progress.close();
        try {
            reader.join(1000);
            for (Events e : events) Files.deleteIfExists(e.file);
        } catch (IOException e) {
            Log.trace("could not delete " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final String SOURCE = """
            package jpm.internal;

            import java.io.FileOutputStream;
            import java.io.IOException;
            import java.io.OutputStream;
            import java.nio.charset.StandardCharsets;
            import java.util.Optional;
            import java.util.concurrent.atomic.AtomicReference;
            import org.junit.platform.engine.TestExecutionResult;
            import org.junit.platform.launcher.TestExecutionListener;
            import org.junit.platform.launcher.TestIdentifier;
            import org.junit.platform.launcher.TestPlan;

            public class TestProgressListener implements TestExecutionListener {
                private static final AtomicReference<TestPlan> RUNNING = new AtomicReference<>();
                private TestPlan plan;
                private OutputStream out;

                @Override
                public void testPlanExecutionStarted(TestPlan p) {
                    String file = System.getProperty("jpm.test.progress");
                    if (file == null || !RUNNING.compareAndSet(null, p)) return;
                    try {
                        out = new FileOutputStream(file, true);
                        plan = p;
                        write("t " + p.countTestIdentifiers(TestIdentifier::isTest));
                    } catch (IOException e) {
                        out = null;
                    }
                }

                @Override
                public void testPlanExecutionFinished(TestPlan p) {
                    if (!RUNNING.compareAndSet(p, null) || out == null) return;
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                    out = null;
                }

                @Override
                public void dynamicTestRegistered(TestIdentifier id) {
                    if (id.isTest()) write("t 1");
                }

                @Override
                public void executionSkipped(TestIdentifier id, String reason) {
                    if (plan == null) return;
                    long n = id.isTest() ? 1 : 0;
                    for (TestIdentifier d : plan.getDescendants(id)) if (d.isTest()) n++;
                    write("d " + n);
                }

                @Override
                public void executionStarted(TestIdentifier id) {
                    if (id.isTest() && plan != null) write("s " + name(id));
                }

                @Override
                public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                    if (id.isTest()) write("d 1");
                    if (result.getStatus() == TestExecutionResult.Status.FAILED) write("f");
                }

                private String name(TestIdentifier id) {
                    StringBuilder name = new StringBuilder(id.getDisplayName());
                    Optional<TestIdentifier> parent = plan.getParent(id);
                    while (parent.isPresent()) {
                        Optional<TestIdentifier> next = plan.getParent(parent.get());
                        if (next.isPresent()) name.insert(0, parent.get().getDisplayName() + " ");
                        parent = next;
                    }
                    return name.toString().replaceAll("\\\\p{Cntrl}+", " ");
                }

                private synchronized void write(String line) {
                    if (out == null) return;
                    try {
                        out.write((line + "\\n").getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        out = null;
                    }
                }
            }
            """;
}
