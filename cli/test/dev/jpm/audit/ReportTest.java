package dev.jpm.audit;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportTest {
    private static Audit.Finding finding(
            String pkg,
            String id,
            String cve,
            String severity,
            String fixed,
            String scope,
            String... path
    ) {
        return new Audit.Finding(
                pkg,
                "1.0.0",
                id,
                cve == null ? List.of() : List.of(cve),
                severity,
                "Summary of " + id,
                fixed,
                List.of(path),
                scope
        );
    }

    private static final List<Audit.Finding> FINDINGS = List.of(
            finding(
                    "org.example:money",
                    "GHSA-aaaa",
                    "CVE-2026-0002",
                    "MODERATE",
                    "1.1.0",
                    "runtime",
                    "app",
                    "org.example:shop",
                    "org.example:money"
            ),
            finding("org.example:clock", "GHSA-bbbb", null, null, null, "test", "app", "org.example:clock"),
            finding(
                    "org.example:money",
                    "GHSA-cccc",
                    "CVE-2026-0001",
                    "CRITICAL",
                    "1.2.0",
                    "runtime",
                    "app",
                    "org.example:shop",
                    "org.example:money"
            ),
            finding(
                    "org.example:json",
                    "GHSA-dddd",
                    "CVE-2026-0003",
                    "HIGH",
                    "2.0.0",
                    "dev",
                    "app",
                    "org.example:json"
            ),
            finding("org.example:json", "GHSA-eeee", null, "LOW", null, "dev", "app", "org.example:json")
    );

    @Test
    void groupsByPackageMostSevereFirstWithWhatToRun() {
        assertEquals(
                List.of(
                        "org.example:money 1.0.0  2 vulnerabilities",
                        "  runtime dependency of app, pulled in by org.example:shop",
                        "  CRITICAL  GHSA-cccc  CVE-2026-0001  fixed in 1.2.0",
                        "            Summary of GHSA-cccc",
                        "  MODERATE  GHSA-aaaa  CVE-2026-0002  fixed in 1.1.0",
                        "            Summary of GHSA-aaaa",
                        "  -> update org.example:shop, or `jpm add org.example:money@1.2.0`",
                        "",
                        "org.example:json 1.0.0  2 vulnerabilities",
                        "  direct dev dependency of app",
                        "  HIGH      GHSA-dddd  CVE-2026-0003  fixed in 2.0.0",
                        "            Summary of GHSA-dddd",
                        "  LOW       GHSA-eeee                 no fix yet",
                        "            Summary of GHSA-eeee",
                        "  -> `jpm add --dev org.example:json@2.0.0` (fixes 1 of 2)",
                        "",
                        "org.example:clock 1.0.0  1 vulnerability",
                        "  direct test dependency of app",
                        "  UNKNOWN   GHSA-bbbb  no fix yet",
                        "            Summary of GHSA-bbbb",
                        "  -> no fixed version is known yet; `jpm audit --ignore <id>` accepts one that does not "
                                + "apply"
                ),
                Report.lines(FINDINGS, 100, false)
        );
    }

    @Test
    void theSummaryCountsBySeverityAndFix() {
        assertEquals(
                "5 vulnerabilities in 3 packages: 1 critical, 1 high, 1 moderate, 1 low, 1 of unknown severity; 3 have "
                        + "a fix",
                Report.summary(FINDINGS)
        );
        assertEquals("1 vulnerability in 1 package: 1 critical; it has a fix", Report.summary(FINDINGS.subList(2, 3)));
    }

    @Test
    void longLinesWrapButCommandsStayWhole() {
        assertEquals(
                List.of("one two three", "`jpm add org.example:a@1`", "four"),
                Report.wrap("one two three `jpm add org.example:a@1` four", 20)
        );
        for (String line : Report.lines(FINDINGS, 60, false)) assertTrue(line.length() <= 60, line);
    }

    @Test
    void theFixKeepsTheJreOrAndroidBuildThatIsLocked() {
        Audit.Finding jre = new Audit.Finding(
                "com.google.guava:guava",
                "33.6.0-jre",
                "GHSA-xxph-c9ww-hj94",
                List.of(),
                "HIGH",
                "Guava",
                "33.7.2-android",
                List.of("app", "com.google.guava:guava"),
                "runtime"
        );
        List<String> lines = Report.lines(List.of(jre), 100, false);
        assertEquals("  HIGH      GHSA-xxph-c9ww-hj94  fixed in 33.7.2-jre", lines.get(2));
        assertEquals("  -> `jpm add com.google.guava:guava@33.7.2-jre`", lines.getLast());
        Audit.Finding android = new Audit.Finding(
                "com.google.guava:guava",
                "33.6.0-android",
                "GHSA-x",
                List.of(),
                "HIGH",
                "Guava",
                "33.7.2-jre",
                List.of("app", "com.google.guava:guava"),
                "runtime"
        );
        assertEquals("33.7.2-android", Report.fixedVersion(android));
        Audit.Finding plain = new Audit.Finding(
                "org.example:money",
                "1.0.0",
                "GHSA-y",
                List.of(),
                "HIGH",
                "Money",
                "1.2.0-android",
                List.of("app", "org.example:money"),
                "runtime"
        );
        assertEquals("1.2.0-android", Report.fixedVersion(plain));
    }

    @Test
    void colorsSeverities() {
        assertTrue(Report.lines(FINDINGS, 100, true).get(2).contains("\u001b[1;31mCRITICAL"));
    }
}
