package dev.jpm.build.impl;

import dev.jpm.api.log.Log;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TestSummary {
    private static final Pattern FINISHED = Pattern.compile("Test run finished after (\\d+) ms\\s*");
    private static final Pattern COUNT = Pattern.compile("\\[ *(\\d+)( (?:containers|tests) \\w+ *])\\s*");
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final Map<String, Long> counts = new LinkedHashMap<>();
    private long millis = -1;
    private boolean summary;

    public void accept(byte[] bytes, boolean stderr) {
        if (stderr) {
            Log.child(bytes, bytes.length, true);
            return;
        }
        int start = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] != '\n') continue;
            line.write(bytes, start, i + 1 - start);
            start = i + 1;
            endLine();
        }
        line.write(bytes, start, bytes.length - start);
    }

    public void endPart() {
        if (line.size() > 0) endLine();
        summary = false;
    }

    private void endLine() {
        byte[] bytes = line.toByteArray();
        line.reset();
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        Matcher finished = FINISHED.matcher(text), count = COUNT.matcher(text);
        if (finished.matches()) {
            millis = Math.max(millis, Long.parseLong(finished.group(1)));
            summary = true;
        } else if (summary && count.matches()) {
            counts.merge(count.group(2), Long.parseLong(count.group(1)), Long::sum);
        } else if (!summary || !text.isBlank()) Log.child(bytes, bytes.length, false);
    }

    public String text() {
        if (millis < 0) return "";
        StringBuilder sb = new StringBuilder("Test run finished after " + millis + " ms\n");
        counts.forEach((label, n) -> sb.append(String.format("[%10d", n)).append(label).append('\n'));
        return sb.append('\n').toString();
    }
}
