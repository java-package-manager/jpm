package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.util.Exec;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class Javacs implements AutoCloseable {
    private final Map<List<String>, Deque<Worker>> idle = new HashMap<>();
    private final AtomicInteger started = new AtomicInteger();

    public int started() {
        return started.get();
    }

    public Exec.Result run(List<String> command) {
        if (!command.contains(JavacDriver.CLASS)) return Exec.capture(null, command);
        List<String> jvm = command.subList(0, command.size() - 1);
        Exec.Result result = null;
        Worker w = null;
        try {
            w = take(jvm);
            result = w.compile(command.getLast());
        } catch (IOException e) {
            Log.debug("a compiler ended early, so the module gets one of its own: " + e.getMessage());
        } finally {
            if (result != null) give(jvm, w);
            else if (w != null) w.close();
        }
        return result != null ? result : Exec.capture(null, command);
    }

    private Worker take(List<String> jvm) throws IOException {
        synchronized (idle) {
            Deque<Worker> free = idle.get(jvm);
            if (free != null && !free.isEmpty()) return free.pop();
        }
        List<String> command = new ArrayList<>(jvm);
        command.add(JavacDriver.SERVE);
        started.incrementAndGet();
        ProcessBuilder pb = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().remove("JPM_AS");
        Log.debug("$ " + String.join(" ", command));
        return new Worker(Exec.startOwned(pb));
    }

    private void give(List<String> jvm, Worker w) {
        synchronized (idle) {
            idle.computeIfAbsent(jvm, k -> new ArrayDeque<>()).push(w);
        }
    }

    @Override
    public void close() {
        synchronized (idle) {
            idle.values().forEach(free -> free.forEach(Worker::close));
            idle.clear();
        }
    }

    private static final class Worker {
        private final Process process;
        private final DataInputStream answers;

        Worker(Process process) {
            this.process = process;
            this.answers = new DataInputStream(process.getInputStream());
        }

        Exec.Result compile(String argFile) throws IOException {
            Log.debug("compiler " + process.pid() + ": " + argFile);
            OutputStream requests = process.getOutputStream();
            requests.write((argFile + "\n").getBytes(StandardCharsets.UTF_8));
            requests.flush();
            int exit = answers.readInt();
            return new Exec.Result(exit, text(), text());
        }

        private String text() throws IOException {
            return new String(answers.readNBytes(answers.readInt()), StandardCharsets.UTF_8);
        }

        void close() {
            process.destroy();
        }
    }
}
