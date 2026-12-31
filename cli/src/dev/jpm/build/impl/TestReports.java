package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class TestReports {
    private static final Pattern SUITE = Pattern.compile("<testsuite\\b[^>]*>");
    private static final Pattern CASE =
            Pattern.compile("<testcase name=\"[^\"]*\" classname=\"([^\"]*)\" time=\"([^\"]*)\"");
    private static final Pattern COUNT = Pattern.compile("\\b(tests|skipped|failures|errors)=\"(\\d+)\"");
    private static final Pattern TIME = Pattern.compile("\\btime=\"([^\"]*)\"");
    private static final long NOTICEABLE_MILLIS = 500;

    private TestReports() {
    }

    public static void deleteLeftovers(Path results) {
        if (!Files.isDirectory(results)) return;
        try (Stream<Path> dirs = Files.list(results)) {
            for (Path dir : (Iterable<Path>) dirs::iterator) {
                String pid = dir.getFileName().toString().replaceFirst("-.*", "");
                if (pid.matches("\\d{1,18}") && ProcessHandle.of(Long.parseLong(pid)).isEmpty()) Fs.deleteTree(dir);
            }
        } catch (IOException e) {
            Log.debug("old test results are not deleted: " + e.getMessage());
        }
    }

    public static Map<String, Long> times(List<Path> parts) {
        Map<String, Long> out = new TreeMap<>();
        for (Path part : parts) {
            List<Path> files = files(part);
            if (files.isEmpty()) return null;
            long wall = 0, sum = 0;
            for (Path f : files) {
                String xml = Fs.read(f);
                Matcher suite = SUITE.matcher(xml);
                if (!suite.find()) return null;
                Matcher time = TIME.matcher(suite.group());
                if (time.find()) wall += millis(time.group(1));
                Matcher test = CASE.matcher(xml);
                while (test.find()) {
                    long millis = millis(test.group(2));
                    sum += millis;
                    out.merge(test.group(1).replaceFirst("\\$.*", ""), millis, Long::sum);
                }
            }
            if (sum > NOTICEABLE_MILLIS && wall * 10 < sum * 8) return Map.of();
        }
        return out;
    }

    private static long millis(String seconds) {
        try {
            return new BigDecimal(seconds.replace(",", "")).movePointRight(3).longValue();
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static void collect(List<Path> parts, Path into) {
        Map<String, List<Path>> byName = new TreeMap<>();
        for (Path part : parts)
            for (Path f : files(part))
                byName.computeIfAbsent(f.getFileName().toString(), k -> new ArrayList<>()).add(f);
        byName.forEach((name, files) -> {
            if (files.size() == 1) copy(files.getFirst(), into.resolve(name));
            else Fs.write(into.resolve(name), merge(files.stream().map(Fs::read).toList()));
        });
    }

    private static void copy(Path from, Path to) {
        try {
            Files.copy(from, to);
        } catch (IOException e) {
            throw JpmException.io("Could not write " + to, e);
        }
    }

    static String merge(List<String> reports) {
        String first = reports.getFirst();
        Matcher suite = SUITE.matcher(first);
        if (!suite.find()) return first;
        Map<String, Long> counts = new TreeMap<>();
        String slowest = "0";
        StringBuilder cases = new StringBuilder();
        for (String report : reports) {
            Matcher own = SUITE.matcher(report);
            if (!own.find()) continue;
            for (MatchResult r : COUNT.matcher(own.group()).results().toList())
                counts.merge(r.group(1), Long.parseLong(r.group(2)), Long::sum);
            Matcher time = TIME.matcher(own.group());
            if (time.find() && millis(time.group(1)) > millis(slowest)) slowest = time.group(1);
            int end = report.lastIndexOf("</testsuite>");
            if (end < 0) continue;
            String body = report.substring(own.end(), end);
            int properties = body.indexOf("</properties>");
            if (!cases.isEmpty() && properties >= 0) body = body.substring(properties + "</properties>".length());
            cases.append(body);
        }
        String open = COUNT.matcher(suite.group()).replaceAll(r -> r.group(1) + "=\"" + counts.get(r.group(1)) + "\"");
        open = TIME.matcher(open).replaceFirst(Matcher.quoteReplacement("time=\"" + slowest + "\""));
        return first.substring(0, suite.start()) + open + cases + "</testsuite>\n";
    }

    private static List<Path> files(Path dir) {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(f -> f.toString().endsWith(".xml")).sorted().toList();
        } catch (IOException e) {
            throw JpmException.io("Could not read " + dir, e);
        }
    }
}
