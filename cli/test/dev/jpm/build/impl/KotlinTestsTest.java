package dev.jpm.build.impl;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What jpm makes of the messages a Kotlin test program prints, and what it asks the native compiler for.
 */
class KotlinTestsTest {
    @Test
    void readsTheMessagesOfATestProgram() {
        KotlinTests t = new KotlinTests();
        for (String line : """
                ##teamcity[testSuiteStarted name='' flowId='a1']
                ##teamcity[testSuiteStarted name='app.GreetingTest' locationHint='ktest:suite://app.GreetingTest']
                ##teamcity[testStarted name='fails' locationHint='x']
                before##teamcity[testFailed name='fails' message='a|'b |[c|] ||' details='first|n  at x|n']after
                ##teamcity[testFinished name='fails' duration='1203']
                ##teamcity[testStarted name='passes']
                an ordinary line
                ##teamcity[testFinished name='passes' duration='0']
                ##teamcity[testIgnored name='later']
                ##teamcity[testSuiteFinished name='app.GreetingTest']
                """.split(
                "\n"
        ))
            t.read(line);
        assertEquals(
                List.of(
                        new KotlinTests.Case("app.GreetingTest", "fails", "a'b [c] |", "first\n  at x\n", false, 1203),
                        new KotlinTests.Case("app.GreetingTest", "passes", null, null, false, 0),
                        new KotlinTests.Case("app.GreetingTest", "later", null, null, true, 0)
                ),
                t.cases()
        );
        String xml = t.xml("hello js");
        assertTrue(xml.contains("tests=\"3\" skipped=\"1\" failures=\"1\" errors=\"0\""), xml);
        assertTrue(xml.contains("time=\"1.203\""), xml);

        t.read("##teamcity[testFailed name='x' message='" + "long |n line ".repeat(20_000) + "']");
        assertEquals("a\nb'c", KotlinTests.unescape("a|nb|'c"));
    }

    @Test
    void filtersAreTheOnesOfTheJvm() {
        KotlinTests.Case c = new KotlinTests.Case("app.GreetingTest", "greets", null, null, false, 0);
        for (String f : new String[]{"app.GreetingTest", "app.GreetingTest#greets", "app.*", "*Greeting*"})
            assertTrue(KotlinTests.selects(List.of("x.Y", f), c), f);
        for (String f : new String[]{"app.Greeting", "app.GreetingTest#other", "appX*"})
            assertFalse(KotlinTests.selects(List.of(f), c), f);
        assertTrue(KotlinTests.selects(List.of(), c));
        assertEquals("a.T.m:b.*.*:c.U.*", KotlinTests.nativeFilter(List.of("a.T#m", "b.*", "c.U")));
    }

    @Test
    void nativeProgramsHaveAnEntryPointAndTestsARunner() {
        KotlinBackend b = new KotlinBackend.Native(null, "linuxX64");
        Path out = Path.of("out"), klib = Path.of("app.klib"), lib = Path.of("lib.klib");
        List<String> program = b.program(out, "app", klib, List.of(lib), "app.main", false);
        assertEquals(
                List.of(
                        "-o",
                        out.resolve("app").toString(),
                        "-library",
                        "lib.klib",
                        "-produce",
                        "program",
                        "-library",
                        "app.klib",
                        "-Xinclude=app.klib",
                        "-opt",
                        "-entry",
                        "app.main"
                ),
                program
        );
        List<String> tests = b.program(out, "app", klib, List.of(), null, true);
        assertTrue(tests.contains("-generate-test-runner"));
        assertFalse(tests.contains("-entry"));
        assertTrue(b.library("2.4.20", "app_test", klib, List.of(), lib).contains("-friend-modules"));
        assertEquals(
                List.of("-Dhttps.proxyHost=proxy.corp", "-Dhttps.proxyPort=3128"),
                KotlinNative.proxy(Map.of("https_proxy", "http://user:pw@proxy.corp:3128/"))
        );
        assertEquals(List.of(), KotlinNative.proxy(Map.of("HTTPS_PROXY", "a b")));
        assertTrue(KotlinNative.apple("watchosDeviceArm64"));
        assertFalse(KotlinNative.apple("mingwX64"));
    }
}
