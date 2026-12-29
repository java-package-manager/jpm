package dev.jpm.version.impl;

import dev.jpm.version.Version;
import dev.jpm.version.VersionSpecs;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MovedSpec {
    private static final Pattern NUMBERS = Pattern.compile("[vV]?(\\d+(?:\\.\\d+)*)(.*)");
    private static final Pattern COMPARATOR = Pattern.compile("(>=|<=|>|<)(\\s*)(\\S+)");
    private static final Pattern HYPHEN = Pattern.compile("(\\S+)(\\s+-\\s+)(\\S+)");
    private static final Pattern PREFIXED = Pattern.compile("(\\^|~>|~|=)(\\s*)(\\S+)");
    private static final Pattern WILDCARD = Pattern.compile("[vV]?\\d+(\\.\\d+)*(\\.[xX*])+");
    private static final Pattern MAVEN_PART = Pattern.compile("([\\[(\\]])([^\\[\\]()]*)([\\])\\[])");

    private final Version newest;
    private final List<Version> older;
    private final boolean bareIsRange;

    private MovedSpec(Version newest, List<Version> older, boolean bareIsRange) {
        this.newest = newest;
        this.older = older;
        this.bareIsRange = bareIsRange;
    }

    public static String move(String text, Version newest, Collection<Version> all, boolean bareIsRange) {
        List<Version> older = all.stream()
                .filter(v -> v.compareTo(newest) < 0 && !v.isPreRelease() && !v.isSnapshot())
                .sorted(Comparator.reverseOrder())
                .toList();
        return new MovedSpec(newest, older, bareIsRange).move(text.trim());
    }

    private String move(String s) {
        int strict = s.indexOf("!!");
        if (strict >= 0) {
            String inner = new MovedSpec(newest, older, false).move(s.substring(0, strict).trim());
            if (inner == null) return null;
            return inner + "!!" + (s.substring(strict + 2).isBlank() ? "" : newest);
        }
        if (MavenRange.isRange(s)) return maven(s);
        if (s.endsWith("+") && !s.contains(" ")) return gradlePrefix(s);
        int last = s.lastIndexOf("||");
        if (last >= 0) {
            String rest = s.substring(last + 2);
            String moved = npm(rest.trim());
            String space = rest.substring(0, rest.length() - rest.stripLeading().length());
            return moved == null ? null : s.substring(0, last + 2) + space + moved;
        }
        return npm(s);
    }

    private String npm(String s) {
        Matcher m = PREFIXED.matcher(s);
        if (m.matches()) {
            String version = m.group(3);
            boolean exact = m.group(1).equals("=") && VersionSpecs.parse(s).isExact();
            String moved = exact ? exact(version) : wildcard(version) ? wildcards(version) : partial(version, newest);
            return moved == null ? null : checked(m.group(1) + m.group(2) + moved);
        }
        if (wildcard(s)) return checked(wildcards(s));
        m = HYPHEN.matcher(s);
        if (m.matches()) {
            String separator = m.group(2);
            return bounded(m.group(1), lower -> lower + separator + newest);
        }
        m = COMPARATOR.matcher(s);
        if (m.find()) return comparators(s);
        if (s.contains(" ")) return null;
        if (bareIsRange && !VersionSpecs.parse(s, true).isExact()) return checked(partial(s, newest));
        return checked(exact(s));
    }

    private String comparators(String s) {
        Matcher m = COMPARATOR.matcher(s);
        String lower = null, upper = null;
        while (m.find()) {
            if (m.group(1).startsWith(">")) lower = m.group(3);
            else upper = m.group(3);
        }
        String low = lower, up = upper;
        return bounded(low, moved -> {
            Matcher c = COMPARATOR.matcher(s);
            return c.replaceAll(r -> Matcher.quoteReplacement(
                    r.group(1) + r.group(2) + switch (r.group(1)) {
                        case ">", ">=" -> moved;
                        case "<=" -> newest.toString();
                        default -> above(low, up);
                    }
            ));
        });
    }

    private String maven(String s) {
        Matcher m = MAVEN_PART.matcher(s);
        int start = -1;
        while (m.find()) start = m.start();
        if (start < 0 || !m.find(start)) return null;
        String head = s.substring(0, start), open = m.group(1), inner = m.group(2), close = m.group(3);
        int comma = inner.indexOf(',');
        if (comma < 0) return checked(head + open + newest + close);
        String lower = inner.substring(0, comma), upper = inner.substring(comma + 1);
        String separator = "," + upper.substring(0, upper.length() - upper.stripLeading().length());
        String low = lower.isBlank() ? null : lower.trim();
        String high = upper.isBlank() ? "" : close.equals("]") ? newest.toString() : above(low, upper.trim());
        return bounded(low, moved -> head + open + (moved == null ? "" : moved) + separator + high + close);
    }

    private String bounded(String lower, Function<String, String> render) {
        if (lower == null) return checked(render.apply(null));
        String first = checked(render.apply(partial(lower, newest)));
        if (first != null) return first;
        for (Version v : older) {
            String moved = checked(render.apply(partial(lower, v)));
            if (moved != null) return moved;
        }
        return null;
    }

    private String gradlePrefix(String s) {
        String prefix = s.substring(0, s.length() - 1);
        String v = prefix.matches("[vV]\\d.*") ? prefix.substring(0, 1) : "";
        String body = prefix.substring(v.length());
        int separators = (int) body.chars().filter(MovedSpec::separator).count();
        boolean open = !body.isEmpty() && separator(body.charAt(body.length() - 1));
        String to = plain(newest);
        int end = 0, seen = 0;
        while (end < to.length()) {
            if (separator(to.charAt(end)) && seen++ == (open ? separators - 1 : separators)) break;
            end++;
        }
        if (open && end == to.length()) return null;
        return checked(v + to.substring(0, open ? end + 1 : end) + "+");
    }

    private static boolean separator(int c) {
        return c == '.' || c == '-' || c == '_';
    }

    private static boolean wildcard(String s) {
        return WILDCARD.matcher(s).matches();
    }

    private String wildcards(String s) {
        String[] parts = s.split("\\.");
        long[] to = numbers(newest.toString());
        if (to == null) return null;
        List<String> out = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) {
            boolean any = parts[i].equalsIgnoreCase("x") || parts[i].equals("*");
            out.add(any ? parts[i] : String.valueOf(at(to, i)));
        }
        return v(s) + String.join(".", out);
    }

    private String exact(String s) {
        return v(s) + plain(newest);
    }

    private static String v(String s) {
        return s.matches("[vV]\\d.*") ? s.substring(0, 1) : "";
    }

    private static String plain(Version version) {
        String raw = version.toString();
        return raw.substring(v(raw).length());
    }

    private static String partial(String written, Version to) {
        Matcher from = NUMBERS.matcher(written);
        Matcher m = NUMBERS.matcher(to.toString());
        if (!from.matches() || !m.matches()) return null;
        long[] n = numbers(to.toString());
        if (n == null) return null;
        int parts = Math.min(from.group(1).split("\\.").length, Math.max(3, n.length));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < parts; i++) out.add(String.valueOf(at(n, i)));
        return v(written) + String.join(".", out) + (from.group(2).isEmpty() ? "" : m.group(2));
    }

    private String above(String lower, String upper) {
        long[] up = numbers(upper), to = numbers(newest.toString());
        if (up == null || to == null) return newest.toString();
        long[] low = lower == null ? null : numbers(lower);
        int at = 0;
        long width = 1;
        if (low == null) {
            for (int i = 0; i < up.length; i++)
                if (up[i] != 0) at = i;
        } else {
            while (at < up.length - 1 && at(up, at) == at(low, at)) at++;
            width = Math.max(1, at(up, at) - at(low, at));
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < up.length; i++)
            out.add(String.valueOf(i < at ? at(to, i) : i == at ? at(to, i) + width : 0));
        return v(upper) + String.join(".", out);
    }

    private static long at(long[] numbers, int i) {
        return i < numbers.length ? numbers[i] : 0;
    }

    private static long[] numbers(String version) {
        Matcher m = NUMBERS.matcher(version);
        if (!m.matches()) return null;
        String[] parts = m.group(1).split("\\.");
        long[] out = new long[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) out[i] = Long.parseLong(parts[i]);
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    private String checked(String spec) {
        if (spec == null) return null;
        try {
            return VersionSpecs.parse(spec, bareIsRange).matches(newest) ? spec : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
