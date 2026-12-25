package dev.jpm.audit;

import dev.jpm.version.Version;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What {@code jpm audit} prints: the findings grouped by package, each package with how the project gets it, its
 * advisories from the most severe down, and what to run to fix them.
 */
public final class Report {
    private static final int INDENT = 2;
    private static final int SEVERITY = 8;

    private Report() {
    }

    /**
     * The lines for the findings.
     *
     * @param findings what {@link Audit#run} found
     * @param width    the width to wrap at
     * @param color    whether to color severities and names
     * @return the lines, with an empty line between packages
     */
    public static List<String> lines(List<Audit.Finding> findings, int width, boolean color) {
        List<String> out = new ArrayList<>();
        for (List<Audit.Finding> group : groups(findings)) {
            if (!out.isEmpty()) out.add("");
            group(out, group, width, color);
        }
        return out;
    }

    /**
     * The findings by package, the package with the most severe one first, each package's from the most severe down.
     *
     * @param findings what {@link Audit#run} found
     * @return the groups
     */
    public static List<List<Audit.Finding>> groups(List<Audit.Finding> findings) {
        Map<String, List<Audit.Finding>> byPkg = new LinkedHashMap<>();
        for (Audit.Finding f : findings) byPkg.computeIfAbsent(f.pkg(), k -> new ArrayList<>()).add(f);
        Comparator<Audit.Finding> bySeverity =
                Comparator.comparingInt((Audit.Finding f) -> -Audit.rank(f.severity()))
                        .thenComparing(Audit.Finding::id);
        List<List<Audit.Finding>> out = new ArrayList<>();
        for (List<Audit.Finding> g : byPkg.values()) out.add(g.stream().sorted(bySeverity).toList());
        out.sort(
                Comparator.comparingInt((List<Audit.Finding> g) -> -Audit.rank(g.getFirst().severity()))
                        .thenComparingInt(g -> -g.size())
                        .thenComparing(g -> g.getFirst().pkg())
        );
        return out;
    }

    /**
     * The one-line summary: how many vulnerabilities in how many packages, by severity, and how many have a fix.
     *
     * @param findings what {@link Audit#run} found, not empty
     * @return such as {@code 3 vulnerabilities in 2 packages: 1 critical, 2 high; 2 have a fix}
     */
    public static String summary(List<Audit.Finding> findings) {
        long packages = findings.stream().map(Audit.Finding::pkg).distinct().count();
        List<String> counts = new ArrayList<>();
        for (int rank = 4; rank >= 0; rank--) {
            int r = rank;
            long n = findings.stream().filter(f -> Audit.rank(f.severity()) == r).count();
            if (n > 0) counts.add(n + " " + (r == 0 ? "of unknown severity" : name(r)));
        }
        long fixable = findings.stream().filter(f -> f.fixed() != null).count();
        return plural(findings.size(), "vulnerability", "vulnerabilities")
                + " in " + plural(packages, "package", "packages") + ": " + String.join(", ", counts) + "; "
                + (fixable == findings.size()
                        ? (findings.size() == 1 ? "it has a fix" : "all have a fix")
                        : fixable == 0
                        ? "none has a fix yet"
                        : fixable + " " + (fixable == 1 ? "has" : "have") + " a fix");
    }

    private static void group(List<String> out, List<Audit.Finding> group, int width, boolean color) {
        Audit.Finding first = group.getFirst();
        out.add(paint("1", first.pkg() + " " + first.version(), color)
                + paint("2", "  " + plural(group.size(), "vulnerability", "vulnerabilities"), color));
        String module = first.path().isEmpty() ? "" : first.path().getFirst();
        List<String> between = first.path().size() > 2 ? first.path().subList(1, first.path().size() - 1) : List.of();
        boolean npm = first.pkg().startsWith(Audit.NPM);
        String where = between.isEmpty() && npm
                ? "used by a library of " + module
                : between.isEmpty()
                ? "direct " + first.scope() + " dependency of " + module
                : first.scope() + " dependency of " + module + ", pulled in by " + String.join(" > ", between);
        for (String l : wrap(where, width - INDENT)) out.add(" ".repeat(INDENT) + paint("2", l, color));
        int idWidth = group.stream().mapToInt(f -> f.id().length()).max().orElse(0);
        int cveWidth = group.stream().mapToInt(f -> cve(f).length()).max().orElse(0);
        String hanging = " ".repeat(INDENT + SEVERITY + 2);
        for (Audit.Finding f : group) {
            String severity = f.severity() == null ? "UNKNOWN" : f.severity().toUpperCase(Locale.ROOT);
            String ids = pad(f.id(), idWidth) + (cveWidth == 0 ? "" : "  " + pad(cve(f), cveWidth));
            String fix = f.fixed() == null ? "no fix yet" : "fixed in " + fixedVersion(f);
            out.add(
                    (" ".repeat(INDENT) + paint(severityColor(f.severity()), pad(severity, SEVERITY), color)
                            + "  " + ids + "  " + fix)
                            .stripTrailing()
            );
            if (!f.summary().isBlank()) {
                for (String l : wrap(f.summary().strip(), width - hanging.length())) out.add(hanging + l);
            }
        }
        List<String> action = wrap("-> " + action(group), width - INDENT - 3);
        for (int i = 0; i < action.size(); i++) out.add(" ".repeat(INDENT + (i == 0 ? 0 : 3)) + action.get(i));
    }

    private static String action(List<Audit.Finding> group) {
        Audit.Finding first = group.getFirst();
        Version target = null;
        for (Audit.Finding f : group) {
            if (f.fixed() == null) continue;
            Version v = Version.of(fixedVersion(f));
            if (target == null || v.compareTo(target) > 0) target = v;
        }
        if (target == null)
            return "no fixed version is known yet; `jpm audit --ignore <id>` accepts one that does not apply";
        if (first.pkg().startsWith(Audit.NPM)) {
            return "update the library that uses it, or delete the project.*.npm-lock.json of "
                    + first.path().getFirst()
                    + " that locks it and run `jpm build`, which takes the newest version the library allows (fixed in "
                    + target + ")";
        }
        long fixed = group.stream().filter(f -> f.fixed() != null).count();
        String flag = switch (first.scope()) {
            case "dev" -> "--dev ";
            case "test" -> "--test ";
            default -> "";
        };
        String add = "`jpm add " + flag + first.pkg() + "@" + target + "`";
        String covers = fixed == group.size() ? "" : " (fixes " + fixed + " of " + group.size() + ")";
        if (first.path().size() <= 2) return add + covers;
        return "update " + first.path().get(1) + ", or " + add + covers;
    }

    /**
     * The version that fixes a finding, with the locked version's Guava-style build suffix: OSV names one build
     * ({@code 33.7.2-android}) for both, and a project on {@code -jre} wants {@code 33.7.2-jre}.
     */
    static String fixedVersion(Audit.Finding f) {
        String fixed = f.fixed();
        if (fixed == null) return null;
        for (String[] pair : new String[][]{{"-jre", "-android"}, {"-android", "-jre"}}) {
            if (f.version().endsWith(pair[0]) && fixed.endsWith(pair[1]))
                return fixed.substring(0, fixed.length() - pair[1].length()) + pair[0];
        }
        return fixed;
    }

    private static String cve(Audit.Finding f) {
        if (f.id().startsWith("CVE-")) return "";
        return f.aliases().stream().filter(a -> a.startsWith("CVE-")).findFirst().orElse("");
    }

    private static String name(int rank) {
        return switch (rank) {
            case 4 -> "critical";
            case 3 -> "high";
            case 2 -> "moderate";
            default -> "low";
        };
    }

    private static String severityColor(String severity) {
        return switch (Audit.rank(severity)) {
            case 4 -> "1;31";
            case 3 -> "31";
            case 2 -> "33";
            default -> "2";
        };
    }

    private static String plural(long n, String one, String many) {
        return n + " " + (n == 1 ? one : many);
    }

    private static String pad(String s, int width) {
        return s.length() >= width ? s : s + " ".repeat(width - s.length());
    }

    private static String paint(String code, String s, boolean color) {
        return color ? "\u001b[" + code + "m" + s + "\u001b[0m" : s;
    }

    /**
     * Text in lines of at most {@code width} characters, broken at spaces but not inside a command in backquotes
     * or inside parentheses;
     * a word longer than that gets a line of its own.
     */
    static List<String> wrap(String text, int width) {
        int w = Math.max(20, width);
        List<String> out = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : words(text)) {
            if (word.isEmpty()) continue;
            if (!line.isEmpty() && line.length() + 1 + word.length() > w) {
                out.add(line.toString());
                line.setLength(0);
            }
            if (!line.isEmpty()) line.append(' ');
            line.append(word);
        }
        if (!line.isEmpty()) out.add(line.toString());
        return out;
    }

    private static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean quoted = false;
        int parens = 0;
        for (char ch : text.toCharArray()) {
            if (ch == '`') quoted = !quoted;
            if (!quoted && ch == '(') parens++;
            if (!quoted && ch == ')') parens = Math.max(0, parens - 1);
            if (Character.isWhitespace(ch) && !quoted && parens == 0) {
                if (!word.isEmpty()) out.add(word.toString());
                word.setLength(0);
            } else {
                word.append(ch);
            }
        }
        if (!word.isEmpty()) out.add(word.toString());
        return out;
    }
}
