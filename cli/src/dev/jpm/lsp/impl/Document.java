package dev.jpm.lsp.impl;

import dev.jpm.Manifest;

import java.net.URI;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

final class Document {
    final String uri;
    final String key;
    final Path path;
    final String language;
    final int version;
    final String text;
    private final int[] lines;

    Document(String uri, String language, int version, String text) {
        this.uri = uri;
        this.path = path(uri);
        this.key = path == null ? uri : path.toString();
        this.language = language;
        this.version = version;
        this.text = text;
        this.lines = lines(text);
    }

    static Path path(String uri) {
        if (!uri.regionMatches(true, 0, "file:", 0, 5)) return null;
        try {
            return Path.of(URI.create(uri)).toAbsolutePath().normalize();
        } catch (IllegalArgumentException | FileSystemNotFoundException e) {
            return null;
        }
    }

    static String key(String uri) {
        Path p = path(uri);
        return p == null ? uri : p.toString();
    }

    private static int[] lines(String text) {
        List<Integer> starts = new ArrayList<>(List.of(0));
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r' && (i + 1 == text.length() || text.charAt(i + 1) != '\n')) starts.add(i + 1);
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    boolean manifest() {
        return path != null && path.endsWith(Manifest.FILE);
    }

    Document changed(int version, List<?> changes) {
        Document d = this;
        for (Object change : changes) {
            String replacement = Rpc.text(change, "text");
            Object range = Rpc.at(change, "range");
            String next = replacement;
            if (range != null) {
                int start = d.offset(range, "start"), end = Math.max(start, d.offset(range, "end"));
                next = d.text.substring(0, start) + replacement + d.text.substring(end);
            }
            d = new Document(uri, language, version, next);
        }
        return d == this ? new Document(uri, language, version, text) : d;
    }

    int offset(Object from, String position) {
        int line = Rpc.number(from, position, "line"), character = Rpc.number(from, position, "character");
        if (line < 0) return 0;
        if (line >= lines.length) return text.length();
        int end = line + 1 < lines.length ? lines[line + 1] : text.length();
        while (end > lines[line] && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) end--;
        return (int) Math.min(end, lines[line] + (long) Math.max(0, character));
    }

    Map<String, Object> position(int offset) {
        int at = Arrays.binarySearch(lines, offset);
        int line = at >= 0 ? at : -at - 2;
        return Map.of("line", line, "character", offset - lines[line]);
    }

    Map<String, Object> range(int start, int end) {
        return Map.of("start", position(start), "end", position(end));
    }
}
