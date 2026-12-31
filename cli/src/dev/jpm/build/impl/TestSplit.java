package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class TestSplit {
    static final long JVM_MILLIS = 500;
    private static final int MOST_CHARACTERS = 12_000;

    private TestSplit() {
    }

    public static Map<String, Long> times(Path file, Path testClasses) {
        Map<String, Long> out = new TreeMap<>();
        if (!Files.isRegularFile(file)) return out;
        try {
            for (String line : Fs.read(file).split("\n")) {
                int tab = line.indexOf('\t');
                if (tab < 1 || tab > 9 || !line.substring(0, tab).matches("\\d+")) continue;
                String name = line.substring(tab + 1);
                if (Files.isRegularFile(testClasses.resolve(name.replace('.', '/') + ".class")))
                    out.put(name, Long.parseLong(line.substring(0, tab)));
            }
        } catch (JpmException e) {
            Log.debug(e.getMessage());
        }
        return out;
    }

    public static void save(Path file, Map<String, Long> times) {
        StringBuilder text = new StringBuilder();
        new TreeMap<>(times).forEach((name, millis) -> text.append(millis).append('\t').append(name).append('\n'));
        try {
            Fs.write(file, text.toString());
        } catch (JpmException e) {
            Log.debug("the times of the tests are not remembered: " + e.getMessage());
        }
    }

    public static List<List<List<String>>> plan(List<Map<String, Long>> modules, int jobs) {
        int[] parts = new int[modules.size()];
        Arrays.fill(parts, 1);
        while (true) {
            int longest = -1;
            long most = 0, all = 0;
            for (int i = 0; i < parts.length; i++) {
                long time = longest(modules.get(i), parts[i]);
                all += modules.get(i).values().stream().mapToLong(t -> t).sum() + parts[i] * JVM_MILLIS;
                if (time > most) {
                    most = time;
                    longest = i;
                }
            }
            if (longest < 0 || parts[longest] >= jobs || most * jobs <= all) break;
            if (most - longest(modules.get(longest), parts[longest] + 1) < JVM_MILLIS) break;
            parts[longest]++;
        }
        List<List<List<String>>> out = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) out.add(moved(modules.get(i), parts[i]));
        return out;
    }

    private static long longest(Map<String, Long> times, int parts) {
        long[] load = new long[parts];
        share(times, load);
        return Arrays.stream(load).max().orElse(0) + JVM_MILLIS;
    }

    static List<List<String>> moved(Map<String, Long> times, int parts) {
        List<List<String>> all = share(times, new long[parts]);
        return all.subList(1, parts).stream().filter(p -> !p.isEmpty()).toList();
    }

    private static List<List<String>> share(Map<String, Long> times, long[] load) {
        List<List<String>> out = new ArrayList<>();
        for (int i = 0; i < load.length; i++) out.add(new ArrayList<>());
        List<Map.Entry<String, Long>> slowest = new ArrayList<>(times.entrySet());
        slowest.sort(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                .thenComparing(Map.Entry.comparingByKey()));
        int characters = 0;
        for (Map.Entry<String, Long> e : slowest) {
            characters += e.getKey().length();
            int part = 0;
            if (characters <= MOST_CHARACTERS && e.getValue() > 0)
                for (int i = 1; i < load.length; i++)
                    if (load[i] < load[part]) part = i;
            load[part] += e.getValue();
            out.get(part).add(e.getKey());
        }
        return out;
    }
}
