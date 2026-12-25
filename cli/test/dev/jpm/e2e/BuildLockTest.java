package dev.jpm.e2e;

import dev.jpm.util.BuildLock;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Several jpm processes in one project at the same time (ADR 0031).
 */
@Tag("e2e")
@Execution(ExecutionMode.CONCURRENT)
@Timeout(180)
class BuildLockTest {
    private static final int CLASSES = 80;

    /**
     * Without the lock, these delete and move each other's half-written classes: they fail, or leave classes missing.
     */
    @Test
    void buildsAtTheSameTimeLeaveACompleteBuild(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\" }");
        for (int round = 1; round <= 2; round++) {
            for (int i = 0; i < CLASSES; i++)
                Fs.write(
                        s.project.resolve("src/app/C" + i + ".java"),
                        "package app;\n\npublic class C" + i + " {\n    public static int f" + round
                                + "(int x) {\n        return " + (i == 0 ? "x" : "C" + (i - 1) + ".f" + round + "(x)")
                                + ";\n    }\n}\n"
                );
            List<Path> outputs = new ArrayList<>();
            List<Process> running = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                outputs.add(tmp.resolve("out-" + round + "-" + i + ".txt"));
                running.add(start(s, outputs.getLast(), "build"));
            }
            for (int i = 0; i < running.size(); i++) finish(running.get(i), outputs.get(i));
            for (int i = 0; i < CLASSES; i++)
                assertTrue(
                        Files.isRegularFile(s.project.resolve(".cache/build/app/classes/app/C" + i + ".class")),
                        "round " + round + ": C" + i
                );
        }
    }

    @Test
    @SuppressWarnings("BusyWait")
    void aBuildWaitsForTheLockAndSaysSo(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\" }");
        Fs.write(s.project.resolve("src/app/A.java"), "package app;\n\npublic class A {\n}\n");
        Path file = s.project.resolve(".cache/locks/build.lock"), out = tmp.resolve("out.txt");
        Process p = BuildLock.hold(file, "app", () -> {
            try {
                Process waiting = start(s, out, "build");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (!Fs.read(out).contains("Waiting") && waiting.isAlive() && System.nanoTime() < deadline)
                    Thread.sleep(20);
                return waiting;
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            } finally {
                assertFalse(
                        Files.exists(s.project.resolve(".cache/build/app/classes")),
                        "nothing is written before the lock is free"
                );
            }
        });
        String message = "Waiting for another jpm that is building app (PID " + ProcessHandle.current().pid() + ")";
        assertTrue(Fs.read(out).contains(message), Fs.read(out));
        finish(p, out);
        assertTrue(Files.isRegularFile(s.project.resolve(".cache/build/app/classes/app/A.class")));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aGeneratorCanCallJpmInTheProjectItIsBuilding(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Path jpm = tmp.resolve("bin/jpm"), out = tmp.resolve("out.txt");
        Fs.write(
                jpm,
                "#!/bin/sh\nexec " + String.join(" ", Session.binary().stream().map(a -> "'" + a + "'").toList())
                        + " \"$@\"\n"
        );
        assertTrue(jpm.toFile().setExecutable(true));
        s.env("JPM_EXE", jpm.toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"java\": \"21\", \"workspace\": [\"app\", \"lib\"] }"
        );
        Fs.write(s.project.resolve("lib/project.jsonc"), "{ \"name\": \"lib\" }");
        Fs.write(s.project.resolve("lib/src/lib/L.java"), "package lib;\n\npublic class L {\n}\n");
        Fs.write(
                s.project.resolve("app/project.jsonc"),
                "{ \"name\": \"app\", \"scripts\": { \"gen\": {"
                        + " \"run\": \"\\\"$JPM_EXE\\\" build lib && echo made > $JPM_GENERATED/made.txt\", "
                        + "\"generates\": \"resources\" } } }"
        );
        Fs.write(s.project.resolve("app/src/app/A.java"), "package app;\n\npublic class A {\n}\n");
        finish(start(s, out, "build", "app"), out);
        assertFalse(Fs.read(out).contains("Waiting"), Fs.read(out));
        assertTrue(Files.isRegularFile(s.project.resolve("lib/dist/lib-1.0.0.jar")), Fs.read(out));
        assertEquals("made\n", Fs.read(s.project.resolve(".cache/build/app/classes/made.txt")));
    }

    private static Process start(Session s, Path out, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(Session.binary());
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(s.project.toFile())
                .redirectErrorStream(true)
                .redirectOutput(out.toFile());
        pb.environment()
                .keySet()
                .removeIf(k -> k.startsWith("JPM_") || k.equals("NO_COLOR") || k.equals("FORCE_COLOR"));
        pb.environment().putAll(s.env());
        Process p = pb.start();
        p.getOutputStream().close();
        return p;
    }

    private static void finish(Process p, Path out) throws InterruptedException {
        if (!p.waitFor(90, TimeUnit.SECONDS)) {
            Session.stop(p);
            throw new AssertionError("jpm did not end:\n" + Fs.read(out));
        }
        assertEquals(0, p.exitValue(), Fs.read(out));
    }
}
