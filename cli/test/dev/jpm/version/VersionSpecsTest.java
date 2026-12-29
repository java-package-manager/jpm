package dev.jpm.version;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionSpecsTest {
    private static final List<Version> VERSIONS =
            List.of("1.0", "1.2.0", "1.10.0", "2.0.0", "2.1.0-beta", "2.2.0-SNAPSHOT")
                    .stream()
                    .map(Version::of)
                    .toList();

    private static String best(String spec) {
        return VersionSpecs.parse(spec).best(VERSIONS).map(Version::toString).orElse("none");
    }

    private static boolean m(String spec, String version) {
        return VersionSpecs.parse(spec).matches(Version.of(version));
    }

    @Test
    void maven() {
        assertEquals("1.2.0", best("1.2.0"));
        assertTrue(VersionSpecs.parse("1.2.0").isExact());
        assertEquals("1.10.0", best("[1.0,2.0)"));
        assertEquals("2.0.0", best("[1.5,)"));
        assertEquals("1.0", best("(,1.0]"));
        assertEquals("1.2.0", best("[1.2.0]"));
        assertEquals("2.0.0", best("(,1.0],[1.2,)"));
        assertFalse(m("(,1.0],[1.2,)", "1.1"));
        assertTrue(m("(,1.0],[1.2,)", "1.5"));
        assertTrue(m("[33.0,34.0)", "33.0") && m("[33.0,34.0)", "33.4.0-jre"));
        assertFalse(m("[33.0,34.0)", "34.0"));
        assertTrue(VersionSpecs.parse("[1.5]").isExact());
        assertThrows(
                IllegalArgumentException.class,
                () -> VersionSpecs.parse("1.0,2.0"),
                "a range without its brackets"
        );
        assertEquals("2.0.0", best("RELEASE"));
        assertEquals("2.2.0-SNAPSHOT", best("LATEST"));
    }

    @Test
    void gradle() {
        assertEquals("1.10.0", best("1.+"));
        assertEquals("1.2.0", best("1.2.+"));
        assertEquals("2.2.0-SNAPSHOT", best("+"), "Gradle's + takes the newest of any kind");
        assertTrue(m("1.+", "1.10.0") && !m("1.+", "2.0.0") && !m("1.2.+", "1.20.0"));
        assertEquals("1.10.0", best("]1.0,2.0["));
        assertFalse(m("]1.0,2.0[", "1.0"));
        assertEquals("1.10.0", best("[1.0,2.0["));
        assertFalse(m("[1.0,2.0[", "2.0.0"));
        assertEquals("2.0.0", best("latest.release"));
        assertEquals("2.1.0-beta", best("latest.milestone"));
        assertEquals("2.2.0-SNAPSHOT", best("latest.integration"));
        assertEquals("1.2.0", best("1.2.0!!"));
        assertTrue(VersionSpecs.parse("1.2.0!!").isExact());
        assertEquals("1.2.0", best("[1.0,2.0)!!1.2.0"), "the preferred version inside the range");
        assertEquals(
                "1.10.0",
                VersionSpecs.parse("[1.0,2.0)!!1.5").best(VERSIONS).map(Version::toString).orElse("none"),
                "a preferred version that is not published falls back to the range"
        );
        assertThrows(IllegalArgumentException.class, () -> VersionSpecs.parse("[1.0,2.0)!!3.0"));
        assertThrows(IllegalArgumentException.class, () -> VersionSpecs.parse("!!1.0"));
    }

    @Test
    void npm() {
        assertEquals("1.10.0", best("^1.2"));
        assertEquals("1.2.0", best("~1.2"));
        assertEquals("1.10.0", best("~1"));
        assertEquals("2.0.0", best(">=0.1"));
        assertEquals("2.0.0", best(">= 0.1"));
        assertEquals("1.2.0", best(">=1.0 <1.5"));
        assertEquals("1.10.0", best("1.x"));
        assertEquals("1.2.0", best("1.2.*"));
        assertEquals("1.2.0", best("1.0 - 1.5"));
        assertEquals("2.0.0", best("^1 || ^2"));
        assertEquals("2.0.0", best("*"));
        assertEquals("1.2.0", best("=1.2.0"));
        assertTrue(VersionSpecs.parse("=1.2.0").isExact());
        assertEquals("2.1.0-beta", best(">=2.1.0-beta"), "a pre-release in the range lets pre-releases in");
        assertEquals("none", best(">2.0.0"), "pre-releases and snapshots need a - in the range");
    }

    @Test
    void npmRangesWorkOnMavenVersionsWithQualifiers() {
        List<Version> guava = List.of("32.1.3-jre", "33.0.0-jre", "33.4.8-jre", "33.4.8-android", "34.0.0-rc1")
                .stream()
                .map(Version::of)
                .toList();
        assertTrue(m("^33", "33.4.8-jre"));
        assertFalse(m("^33", "34.0.0-rc1"));
        assertEquals("33.4.8-jre", VersionSpecs.parse("^33").best(guava).map(Version::toString).orElse("none"));
        assertTrue(m("~1.2", "1.2.3.Final"));
        assertTrue(m(">=5.0", "5.3.0.Final"));
        assertTrue(m("1.+", "1.3.Final"));
    }

    @Test
    void bareVersionsAreExactForMavenAndRangesForGitTags() {
        assertTrue(VersionSpecs.parse("1.2").isExact());
        assertFalse(VersionSpecs.parse("1.2").matches(Version.of("1.2.5")));
        assertTrue(VersionSpecs.parse("1.2", true).matches(Version.of("1.2.5")));
        assertTrue(VersionSpecs.parse("v1.2.3", true).matches(Version.of("v1.2.3")));
        assertTrue(VersionSpecs.parse("1.2.3", true).matches(Version.of("v1.2.3")));
    }

    @Test
    void tellsRequirementsFromPreferences() {
        for (String bare : List.of("1.2.3", "33.0-jre", "5.3.0.Final", "1.0-SNAPSHOT")) {
            assertTrue(VersionSpecs.isBareVersion(bare), bare);
        }
        for (String spec : List.of(
                "[1.0,2.0)",
                "1.+",
                "+",
                "^1.2",
                "~1",
                ">=0.1",
                "1.x",
                "1.0 - 2.0",
                "latest.release",
                "RELEASE",
                "1.2!!"
        )) {
            assertFalse(VersionSpecs.isBareVersion(spec), spec);
            assertTrue(VersionSpecs.looksLikeSpec(spec), spec);
        }
        assertFalse(VersionSpecs.looksLikeSpec("release-candidate"));
        assertFalse(VersionSpecs.looksLikeSpec("main"));
        assertFalse(VersionSpecs.looksLikeSpec("a1b2c3d"), "a commit");
        assertTrue(VersionSpecs.looksLikeSpec("1.2.3") && VersionSpecs.looksLikeSpec("*"));
    }

    private static String moved(String spec) {
        return moved(spec, "2.3.1", false);
    }

    private static String moved(String spec, String newest, boolean git) {
        List<Version> all = List.of("1.0", "1.9.3", "2.0.0", "2.2.5", newest)
                .stream()
                .map(Version::of)
                .toList();
        String to = VersionSpecs.move(spec, Version.of(newest), all, git);
        if (to != null) assertTrue(VersionSpecs.parse(to, git).matches(Version.of(newest)), spec + " -> " + to);
        return to;
    }

    @Test
    void movesNpmRanges() {
        assertEquals("^2.3", moved("^1.2"));
        assertEquals("^2.3.1", moved("^1.2.3"));
        assertEquals("~2", moved("~1"));
        assertEquals("~2.3.1", moved("~1.2.3"));
        assertEquals("~0.36.0", moved("~0.35.0", "0.36.0", false));
        assertEquals("2.x", moved("1.x"));
        assertEquals("2.3.*", moved("1.2.*"));
        assertEquals("=2.3.1", moved("=1.2.3"));
        assertEquals(">=2.3 <3.0", moved(">=1.0 <2.0"));
        assertEquals(">= 2.3 < 3.0", moved(">= 1.0 < 2.0"));
        assertEquals(">2.2 <=2.3.1", moved(">1.0 <=2.0"), "npm's >2.3 would leave out every 2.3");
        assertEquals("<3.0", moved("<2.0"));
        assertEquals("<2.4", moved("<1.5"));
        assertEquals("2.3 - 2.3.1", moved("1.0 - 2.0"));
        assertEquals("^0.1 || ^2.3", moved("^0.1 || ^1.2"), "the last alternative moves, the others stay");
        assertEquals("^33.4.8-jre", moved("^32.1.3-jre", "33.4.8-jre", false));
        assertEquals("^33.4", moved("^32.1", "33.4.8-jre", false));
        assertEquals("^2.3.1", moved("^1.3.0-beta"));
    }

    @Test
    void movesMavenRanges() {
        assertEquals("2.3.1", moved("1.0"), "an exact version stays exact");
        assertEquals("[2.3,3.0)", moved("[1.0,2.0)"));
        assertEquals("[2.3, 3.0)", moved("[1.0, 2.0)"));
        assertEquals("[2.3,3.0[", moved("[1.0,2.0["));
        assertEquals("]2.3,3.0[", moved("]1.0,2.0["));
        assertEquals("(2.2.5,3.0.0)", moved("(1.0.0,2.0.0)"), "a bound that is left out is below the newest");
        assertEquals("[2.3,2.4)", moved("[1.2,1.3)"));
        assertEquals("[2.3.1,2.5)", moved("[1.2.3,1.4)"));
        assertEquals("[2.3,4.0)", moved("[1.0,3.0)"));
        assertEquals("(,2.3.1]", moved("(,1.0]"));
        assertEquals("(,3.0)", moved("(,2.0)"));
        assertEquals("[2.3.1]", moved("[1.0]"));
        assertEquals("(,1.0],[2.3,3.0)", moved("(,1.0],[1.2,2.0)"));
    }

    @Test
    void movesGradleVersions() {
        assertEquals("2.+", moved("1.+"));
        assertEquals("2.3.+", moved("1.2.+"));
        assertEquals("26.4.build.+", moved("26.3.build.+", "26.4.build.12", false));
        assertEquals("2.3.1!!", moved("1.2.3!!"));
        assertEquals("[2.3,3.0)!!2.3.1", moved("[1.0,2.0)!!1.5"));
        assertNull(moved("1.2.+", "3", false), "3 has no minor version to follow");
    }

    @Test
    void movesGitVersions() {
        assertEquals("2.3", moved("1.2", "2.3.1", true), "npm's 1.2.x");
        assertEquals("2.3.1", moved("1.2.3", "2.3.1", true));
        assertEquals("v2.3.1", moved("v1.2.3", "2.3.1", true));
        assertEquals("~2.3", moved("~1.2", "2.3.1", true));
    }

    @Test
    void npmBounds() {
        assertTrue(m("^1.2", "1.9.0"));
        assertFalse(m("^1.2", "2.0.0") || m("^1.2", "1.1.9"));
        assertTrue(m("^0.2.3", "0.2.9"));
        assertFalse(m("^0.2.3", "0.3.0"), "below 1.0 a minor version may break");
        assertTrue(m("~1.2.3", "1.2.9"));
        assertFalse(m("~1.2.3", "1.3.0"));
        assertTrue(m("1.x", "1.5.0"));
        assertTrue(m(">=1.0 <2.0", "1.5.0"));
        assertTrue(m("1.0 - 2.0", "2.0.5"), "a partial upper bound takes every version it starts");
        assertFalse(m("1.0 - 2.0", "2.1.0"));
        assertTrue(m("^1.0 || ^3.0", "3.1.0"));
        assertTrue(m("*", "0.0.1") && m("1.x || *", "0.0.1"));
        assertFalse(m("^1.2", "1.3.0-beta"));
        assertTrue(m("^1.3.0-beta", "1.3.0-beta.2"));
    }

    @Test
    void rangesOfVersionsWithMoreThanThreeNumbers() {
        assertTrue(m("^0.103.3.1", "0.103.3.1") && m("^0.103.3.1", "0.103.3.2") && m("^0.103.3.1", "0.103.4"));
        assertFalse(m("^0.103.3.1", "0.103.3") || m("^0.103.3.1", "0.104.0"));
        assertTrue(m("^1.2.3.4", "1.9") && !m("^1.2.3.4", "2.0") && !m("^1.2.3.4", "1.2.3.3"));
        assertTrue(m("~1.2.3.4", "1.2.9") && !m("~1.2.3.4", "1.3.0"));
        assertTrue(m("1.2.3.x", "1.2.3.7") && !m("1.2.3.x", "1.2.4"));
        assertTrue(m(">=1.2.3.4 <1.2.3.9", "1.2.3.5") && !m(">=1.2.3.4 <1.2.3.9", "1.2.3.9"));
        assertTrue(m("1.2.3.4 - 1.2.3.6", "1.2.3.6") && !m("1.2.3.4 - 1.2.3.6", "1.2.3.7"));
        assertTrue(m("[0.103.3.1,0.104)", "0.103.3.2"));
        assertTrue(m("^5.3.0.Final", "5.4.1.Final") && !m("^5.3.0.Final", "6.0.0.Final"));
        assertTrue(VersionSpecs.looksLikeSpec("^0.103.3.1"));
    }

    @Test
    void movesVersionsWithMoreThanThreeNumbers() {
        assertEquals("^0.104.0.2", moved("^0.103.3.1", "0.104.0.2", false));
        assertEquals("^2.3.1", moved("^1.2.3.4"));
    }
}
