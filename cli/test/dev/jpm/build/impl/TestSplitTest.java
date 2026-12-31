package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One module's tests in several JVMs: when, which classes go where, and that the result looks like that of one.
 */
class TestSplitTest {
    private static final String REPORT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="JUnit Jupiter" tests="%d" skipped="0" failures="%d" errors="0" time="%s" hostname="h">
            <properties>
            <property name="a" value="b"/>
            </properties>
            %s</testsuite>
            """;

    private static String test(String cls, String time) {
        return "<testcase name=\"a()\" classname=\"" + cls + "\" time=\"" + time + "\">\n</testcase>\n";
    }

    @Test
    void onlyTheModuleTheOthersWaitForIsSplit() {
        Map<String, Long> slow = Map.of("A", 2000L, "B", 2000L, "C", 2000L, "D", 10L), quick = Map.of("E", 900L);
        List<List<List<String>>> plan = TestSplit.plan(List.of(quick, slow), 8);
        assertEquals(List.of(), plan.getFirst());
        assertEquals(List.of(List.of("B"), List.of("C")), plan.getLast());
        assertEquals(List.of(List.of(), List.of()), TestSplit.plan(List.of(quick, quick), 8));
        assertEquals(List.of(List.of()), TestSplit.plan(List.of(Map.of()), 8));
        assertEquals(1, TestSplit.plan(List.of(slow), 2).getFirst().size());
    }

    @Test
    void anotherJvmMustSaveMoreThanItCosts() {
        assertEquals(List.of(List.of()), TestSplit.plan(List.of(Map.of("A", 400L, "B", 400L)), 8));
        assertEquals(List.of(List.of()), TestSplit.plan(List.of(Map.of("A", 9000L, "B", 400L)), 8));
        assertEquals(List.of(List.of(List.of("B"))), TestSplit.plan(List.of(Map.of("A", 600L, "B", 600L)), 8));
    }

    @Test
    void timesAreRememberedForClassesThatAreThere(@TempDir Path dir) {
        Path file = dir.resolve("times.txt");
        assertEquals(Map.of(), TestSplit.times(file, dir));
        Fs.write(dir.resolve("a/ATest.class"), "");
        TestSplit.save(file, Map.of("a.ATest", 12L, "a.Gone", 5L));
        assertEquals(Map.of("a.ATest", 12L), TestSplit.times(file, dir));
        Fs.write(file, "x\ta.ATest\n\n7\n99999999999999\ta.ATest\n");
        assertEquals(Map.of(), TestSplit.times(file, dir));
    }

    @Test
    void timesComeFromTheReports(@TempDir Path dir) {
        Path one = dir.resolve("1"), two = dir.resolve("2");
        Fs.write(one.resolve("TEST-a.xml"), REPORT.formatted(2, 0, "1.5", test("A", "1") + test("A$In", "0.5")));
        Fs.write(two.resolve("TEST-a.xml"), REPORT.formatted(1, 0, "1,000.25", test("B", "1,000.25")));
        assertEquals(Map.of("A", 1500L, "B", 1_000_250L), TestReports.times(List.of(one, two)));
        assertNull(TestReports.times(List.of(one, dir.resolve("3"))), "a JVM that ended early");
        Fs.write(two.resolve("TEST-a.xml"), REPORT.formatted(2, 0, "1", test("B", "1") + test("C", "1")));
        assertEquals(Map.of(), TestReports.times(List.of(two)), "tests that already run at the same time");
    }

    @Test
    void reportsBecomeOne(@TempDir Path dir) {
        Fs.write(dir.resolve("1/TEST-a.xml"), REPORT.formatted(1, 0, "1.5", test("A", "1.5")));
        Fs.write(dir.resolve("2/TEST-a.xml"), REPORT.formatted(2, 1, "2.5", test("B", "2") + test("C", "0.5")));
        Fs.write(dir.resolve("2/TEST-b.xml"), REPORT.formatted(0, 0, "0", ""));
        Path out = dir.resolve("out");
        Fs.mkdirs(out);
        TestReports.collect(List.of(dir.resolve("1"), dir.resolve("2")), out);
        String all = Fs.read(out.resolve("TEST-a.xml")).replaceAll("\\n+", "\n");
        assertEquals(REPORT.formatted(3, 1, "2.5", test("A", "1.5") + test("B", "2") + test("C", "0.5")), all);
        assertTrue(Files.exists(out.resolve("TEST-b.xml")));
    }

    @Test
    void summariesBecomeOne() {
        StringBuilder printed = new StringBuilder();
        TestSummary s = new TestSummary();
        Log.sink((level, message) -> {
        });
        try {
            for (String part : new String[]{
                "Test run finished after 20 ms\n[         2 tests found           ]\n\n",
                "Test run finished after 30 ms\n[        11 tests found           ]\n\n"
            }) {
                for (byte b : part.getBytes(StandardCharsets.UTF_8)) s.accept(new byte[]{b}, false);
                s.endPart();
            }
            printed.append(s.text());
        } finally {
            Log.sink(null);
        }
        assertEquals("Test run finished after 30 ms\n[        13 tests found           ]\n\n", printed.toString());
    }
}
