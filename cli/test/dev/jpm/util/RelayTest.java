package dev.jpm.util;

import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Toolchain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Commands that run at the same time print as if they ran one after another.
 */
class RelayTest {
    private static final String PROGRAM = """
            import java.nio.file.*;
            class P {
                public static void main(String[] a) throws Exception {
                    Files.createFile(Path.of("started-" + a[0]));
                    long end = System.nanoTime() + 20_000_000_000L;
                    while (a[1].equals("meet") && !Files.exists(Path.of("started-" + a[2]))) {
                        if (System.nanoTime() > end) System.exit(9);
                        Thread.sleep(5);
                    }
                    if (a[1].equals("alone") && Files.exists(Path.of("started-" + a[2]))) System.exit(8);
                    byte[] line = ("line of " + a[0] + "\\n").repeat(1000).getBytes();
                    for (int i = 0; i < Integer.parseInt(a[3]); i++) System.out.write(line);
                    System.out.println("end of " + a[0]);
                    System.out.flush();
                    System.exit(Integer.parseInt(a[4]));
                }
            }
            """;

    private static Exec.Command command(Path dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of(
                Toolchain.require(JavaSpec.any()).java(),
                "-XX:TieredStopAtLevel=1",
                dir.resolve("P.java").toString()
        ));
        cmd.addAll(List.of(args));
        return new Exec.Command(dir, cmd, Map.of());
    }

    private static String run(List<Exec.Command> commands, int jobs, List<Integer> codes) {
        PrintStream before = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try (Exec.Relay relay = Exec.relay(commands, jobs)) {
            for (int i = 0; i < commands.size(); i++) codes.add(relay.next());
        } finally {
            System.setOut(before);
        }
        return out.toString(StandardCharsets.UTF_8).replace("\r", "");
    }

    @Test
    void commandsRunTogetherAndPrintInOrder(@TempDir Path dir) {
        Fs.write(dir.resolve("P.java"), PROGRAM);
        List<Integer> codes = new ArrayList<>();
        String out = run(
                List.of(command(dir, "a", "meet", "b", "1", "0"), command(dir, "b", "meet", "a", "3000", "3")),
                2,
                codes
        );
        assertEquals(List.of(0, 3), codes);
        String expected = "line of a\n".repeat(1000) + "end of a\n" + "line of b\n".repeat(3_000_000) + "end of b\n";
        assertTrue(out.equals(expected), "got " + out.length() + " characters, not " + expected.length());
    }

    @Test
    void noMoreThanTheJobsRunAtOnce(@TempDir Path dir) {
        Fs.write(dir.resolve("P.java"), PROGRAM);
        List<Integer> codes = new ArrayList<>();
        String out = run(
                List.of(command(dir, "a", "alone", "b", "0", "0"), command(dir, "b", "meet", "a", "0", "0")),
                1,
                codes
        );
        assertEquals(List.of(0, 0), codes);
        assertEquals("end of a\nend of b\n", out);
    }

    @Test
    void aCommandThatDoesNotStartIsAnError(@TempDir Path dir) {
        List<Exec.Command> commands = IntStream.range(0, 2)
                .mapToObj(i -> new Exec.Command(dir, List.of(dir.resolve("missing-" + i).toString()), Map.of()))
                .collect(Collectors.toList());
        JpmException e = assertThrows(JpmException.class, () -> run(commands, 2, new ArrayList<>()));
        assertTrue(e.getMessage().contains("missing-0"), e.getMessage());
    }
}
