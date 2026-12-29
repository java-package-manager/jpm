package dev.jpm.version.impl;

import dev.jpm.version.Version;
import dev.jpm.version.VersionSpec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class NpmRange implements VersionSpec {
    private record Cmp(String op, Version v, String pre) {
        boolean matches(Version x) {
            int c = x.compareTo(v);
            return switch (op) {
                case ">" -> c > 0;
                case ">=" -> c >= 0;
                case "<" -> c < 0;
                case "<=" -> c <= 0;
                default -> c == 0;
            };
        }
    }

    private final String text;
    private final List<List<Cmp>> alternatives;
    private final boolean exact;

    private NpmRange(String text, List<List<Cmp>> alternatives, boolean exact) {
        this.text = text;
        this.alternatives = alternatives;
        this.exact = exact;
    }

    public static boolean looksLikeRange(String s) {
        s = s.trim();
        if (s.isEmpty()) return false;
        if (s.equals("*") || s.equals("latest")) return true;
        if (s.matches("(\\^|~>?|[<>]=?|=)\\s*[vV]?\\d.*")) return true;
        return s.matches("[\\^~<>=v\\d*xX|. -]+") && s.matches(".*[\\d*xX].*");
    }

    public static NpmRange parse(String text) {
        String s = text.trim();
        if (s.equals("latest") || s.isEmpty()) s = "*";
        List<List<Cmp>> alts = new ArrayList<>();
        for (String alt : s.split("\\|\\|")) {
            alt = alt.trim();
            List<Cmp> set = new ArrayList<>();
            String[] hy = alt.split("\\s+-\\s+");
            if (hy.length == 2) {
                Part lo = Part.of(hy[0]);
                set.add(lo.atLeast());
                set.add(upTo(Part.of(hy[1])));
            } else {
                for (String tok : alt.replaceAll("([<>=^~]+)\\s+", "$1").split("\\s+")) {
                    if (tok.isEmpty()) continue;
                    set.addAll(comparators(tok, text));
                }
            }
            if (set.isEmpty()) set.add(ANY);
            alts.add(set);
        }
        boolean exact = alts.size() == 1 && alts.getFirst().size() == 1 && alts.getFirst().getFirst().op.equals("=");
        return new NpmRange(text, alts, exact);
    }

    private static final Pattern VERSION =
            Pattern.compile("(?:(\\d+(?:\\.\\d+)*)(\\.[xX*](?:\\.[xX*0-9]+)*)?|[xX*](?:\\.[xX*0-9]+)*)?(.*)");

    private record Part(long[] n, boolean open, String qualifier) {
        static Part of(String text) {
            String s = text.trim();
            if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
            int plus = s.indexOf('+');
            if (plus >= 0) s = s.substring(0, plus);
            Matcher m = VERSION.matcher(s);
            if (!m.matches() || m.group(1) == null && !m.group(3).isEmpty())
                throw new IllegalArgumentException("Invalid version \"" + text.trim() + "\" in a range");
            String qualifier = m.group(3).isEmpty() ? null : m.group(3);
            if (m.group(1) == null) return new Part(new long[0], true, null);
            String[] parts = m.group(1).split("\\.");
            long[] n = new long[parts.length];
            try {
                for (int i = 0; i < n.length; i++) n[i] = Long.parseLong(parts[i]);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid version \"" + text.trim() + "\" in a range");
            }
            return new Part(n, qualifier == null && (n.length < 3 || m.group(2) != null), qualifier);
        }

        boolean any() {
            return n.length == 0;
        }

        Version filled() {
            return version(n, qualifier);
        }

        Cmp atLeast() {
            return new Cmp(">=", filled(), qualifier);
        }

        Version after(int part) {
            long[] next = Arrays.copyOf(n, part + 1);
            next[part]++;
            return version(next, null);
        }

        Version after() {
            return after(n.length - 1);
        }
    }

    private static Version version(long[] parts, String qualifier) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.max(3, parts.length); i++)
            b.append(i == 0 ? "" : ".").append(i < parts.length ? parts[i] : 0);
        return Version.of(b.append(qualifier == null ? "" : qualifier).toString());
    }

    private static final Cmp ANY = new Cmp(">=", Version.of("0"), null);

    private static Cmp upTo(Part p) {
        if (p.any()) return ANY;
        return p.open() ? new Cmp("<", p.after(), null) : new Cmp("<=", p.filled(), p.qualifier());
    }

    private static List<Cmp> comparators(String tok, String text) {
        int i = 0;
        while (i < tok.length() && "<>=^~".indexOf(tok.charAt(i)) >= 0) i++;
        String op = tok.substring(0, i);
        Part p = Part.of(tok.substring(i));
        if (p.any() && !op.startsWith("<") && !op.equals(">")) return List.of(ANY);
        return switch (op) {
            case "^" -> {
                int kept = 0;
                while (kept < p.n().length - 1 && p.n()[kept] == 0) kept++;
                yield List.of(p.atLeast(), new Cmp("<", p.after(kept), null));
            }
            case "~", "~>" -> List.of(p.atLeast(), new Cmp("<", p.after(Math.min(1, p.n().length - 1)), null));
            case "", "=" -> p.open()
                    ? List.of(p.atLeast(), new Cmp("<", p.after(), null))
                    : List.of(new Cmp("=", p.filled(), p.qualifier()));
            case ">" -> {
                if (p.any()) yield List.of(new Cmp("<", Version.of("0"), null));
                yield List.of(p.open() ? new Cmp(">=", p.after(), null) : new Cmp(">", p.filled(), p.qualifier()));
            }
            case ">=" -> List.of(p.atLeast());
            case "<" -> List.of(new Cmp("<", p.filled(), p.qualifier()));
            case "<=" -> List.of(upTo(p));
            default -> throw new IllegalArgumentException("Invalid range operator \"" + op + "\" in \"" + text + "\"");
        };
    }

    @Override
    public boolean matches(Version version) {
        boolean pre = version.isPreRelease();
        for (List<Cmp> set : alternatives) {
            boolean ok = true;
            for (Cmp c : set) {
                if (!c.matches(version)) {
                    ok = false;
                    break;
                }
            }
            if (!ok) continue;
            if (!pre) return true;
            for (Cmp c : set) {
                if (c.pre != null && sameRelease(version, c.v)) return true;
            }
        }
        return false;
    }

    private static boolean sameRelease(Version a, Version b) {
        return Version.of(numericPart(a.toString())).equals(Version.of(numericPart(b.toString())));
    }

    private static String numericPart(String v) {
        if (v.startsWith("v")) v = v.substring(1);
        int i = 0;
        while (i < v.length() && (Character.isDigit(v.charAt(i)) || v.charAt(i) == '.')) i++;
        String n = v.substring(0, i);
        while (n.endsWith(".")) n = n.substring(0, n.length() - 1);
        return n.isEmpty() ? "0" : n;
    }

    @Override
    public String text() {
        return text;
    }

    @Override
    public boolean isExact() {
        return exact;
    }

    @Override
    public Version exactVersion() {
        return exact ? alternatives.getFirst().getFirst().v : null;
    }

    @Override
    public String toString() {
        return text;
    }
}
