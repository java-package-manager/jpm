package dev.jpm.cli.impl;

import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompleterTest {
    private static Path project(Path dir) {
        Fs.write(dir.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "main": { "cli": "com.example.Cli", "server": "com.example.Server" },
                  "runtime": { "com.google.guava:guava": "33.4.0-jre" },
                  "test": { "org.junit.jupiter:junit-jupiter": "5.11.4" },
                  "scripts": { "format": "scripts/format.sh", "deploy": "scripts/deploy.sh" },
                  "hooks": { "postbuild:staging": "deploy" }
                }
                """);
        return dir;
    }

    private static List<String> complete(Path cwd, String... words) {
        List<String> args = new ArrayList<>(List.of(words));
        String program = args.removeFirst();
        String current = args.removeLast();
        List<String> call = new ArrayList<>(List.of(program, Integer.toString(args.size())));
        call.addAll(args);
        call.add(current);
        return Completer.lines(cwd, call);
    }

    @Test
    void completesCommandsWithTheirSummaries(@TempDir Path dir) {
        List<String> out = complete(dir, "jpm", "bu");
        assertEquals(1, out.size(), out.toString());
        assertTrue(out.getFirst().startsWith("build\tCompile and package"), out.getFirst());
        assertEquals(List.of("--offline"), complete(dir, "jpm", "--off"));
    }

    @Test
    void completesFromTheProject(@TempDir Path dir) {
        project(dir);
        assertEquals(List.of("format\tscripts/format.sh"), complete(dir, "jpm", "run", "f"));
        assertEquals(List.of("cli\tcom.example.Cli", "server\tcom.example.Server"), complete(dir, "jpm", "start", ""));
        assertEquals(
                List.of("com.google.guava:guava\t33.4.0-jre", "org.junit.jupiter:junit-jupiter\t5.11.4 (test)"),
                complete(dir, "jpm", "remove", "")
        );
        assertEquals(List.of("staging"), complete(dir, "jpm", "build", "--profile", "st"));
        assertEquals(List.of("app"), complete(dir, "jpm", "build", "--filter", ""));
        assertEquals(List.of("--release"), complete(dir, "jpm", "build", "--rel"));
    }

    @Test
    void offersFilesWhereTheyFit(@TempDir Path dir) {
        project(dir);
        assertEquals(List.of(":files"), complete(dir, "jpm", "run", "format", ""));
        assertEquals(List.of(":files"), complete(dir, "jpm", "test", "--reports", ""));
        assertEquals(
                List.of(),
                complete(dir, "jpm", "format", ""),
                "an extension that is not installed completes nothing"
        );
        assertEquals(List.of(), complete(dir, "jpm", "test", "--tag", ""));
    }

    @Test
    void completesJvmCommands(@TempDir Path dir) {
        assertEquals(List.of("remove"), complete(dir, "jvm", "rem"));
        assertEquals(
                List.of("zulu-25", "zulu-21", "zulu-17", "zulu-11", "zulu-8"),
                complete(dir, "jvm", "install", "zulu-")
        );
        assertEquals(List.of("remove"), complete(dir, "jpm", "java", "rem"));
        assertTrue(complete(dir, "jvm", "current", "jav").contains("javac"));
        assertEquals(List.of("--project", "--unset"), complete(dir, "jvm", "use", "--"));
        assertEquals(List.of("--available"), complete(dir, "jvm", "list", "-"));
        assertEquals(List.of("--remove", "--no-shims"), complete(dir, "jvm", "setup", "--"));
    }

    @Test
    void completesTheCommandThatJvmExecRuns(@TempDir Path dir) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        Path jdk = dir.resolve("home").resolve("jdks").resolve("zulu-99");
        boolean win = System.getProperty("os.name").toLowerCase().contains("win");
        for (String tool : List.of("javac", "jwebserver")) {
            Path f = jdk.resolve("bin").resolve(win ? tool + ".exe" : tool);
            Fs.write(f, "");
            assertTrue(f.toFile().setExecutable(true));
        }
        Fs.write(jdk.resolve("release"), "IMPLEMENTOR=\"Azul Systems, Inc.\"\nJAVA_VERSION=\"99.0.1\"\n");
        Jdk.reset();
        try {
            List<String> first = complete(dir, "jvm", "exec", "zulu-");
            assertTrue(first.stream().anyMatch(l -> l.startsWith("zulu-99.0.1\t")), "the JDK to run with: " + first);
            assertTrue(
                    complete(dir, "jvm", "exec", "").containsAll(List.of(":files", "java")),
                    "or a tool, with the default JDK"
            );
            assertEquals(
                    List.of(":files", "jwebserver"),
                    complete(dir, "jvm", "exec", "zulu-99", "jw"),
                    "then what is in its bin"
            );
            assertEquals(List.of(":files", "jwebserver"), complete(dir, "jpm", "java", "exec", "zulu-99", "--", "jw"));
            assertEquals(
                    List.of(":files"),
                    complete(dir, "jvm", "exec", "zulu-99", "jwebserver", ""),
                    "then the command's arguments"
            );
            assertEquals(
                    List.of(":files"),
                    complete(dir, "jvm", "exec", "zulu-99", "-"),
                    "java is implied for its options"
            );
            assertEquals(List.of(":files"), complete(dir, "jvm", "exec", "java", ""));
        } finally {
            Jdk.reset();
        }
    }

    @Test
    void completesValuesThatNeedNoProject(@TempDir Path dir) {
        assertTrue(complete(dir, "jpm", "init", "--license", "MI").contains("MIT\tMIT License"));
        assertEquals(List.of("clean"), complete(dir, "jpm", "cache", "cl"));
        assertTrue(complete(dir, "jpm", "cache", "clean", "").contains("repository"));
        assertEquals(List.of("zsh"), complete(dir, "jpm", "completions", "z"));
        assertEquals(List.of("build"), complete(dir, "jpm", "help", "bui"));
    }

    @Test
    void answersNothingForNonsense(@TempDir Path dir) {
        assertEquals(List.of(), Completer.lines(dir, List.of("jpm")));
        assertEquals(List.of(), Completer.lines(dir, List.of("jpm", "x", "y")));
        assertEquals(List.of(), Completer.lines(dir, List.of("jpm", "5", "a")));
        assertEquals(List.of(), complete(dir, "jpm", "run", ""));
    }
}
