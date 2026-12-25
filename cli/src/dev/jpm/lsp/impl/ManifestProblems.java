package dev.jpm.lsp.impl;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.check.Problem;
import dev.jpm.check.ProjectChecks;
import dev.jpm.util.JpmException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class ManifestProblems {
    private static final int ERROR = 1, WARNING = 2;

    private final Document doc;
    private final List<Object> found = new ArrayList<>();
    private Jsonc.Node root;

    private ManifestProblems(Document doc) {
        this.doc = doc;
    }

    static List<Object> of(Document doc, Map<Path, String> unsaved) {
        ManifestProblems p = new ManifestProblems(doc);
        p.check(unsaved);
        return p.found;
    }

    private void check(Map<Path, String> unsaved) {
        try {
            root = Jsonc.parseNode(doc.text);
        } catch (Jsonc.ParseException e) {
            int start = Math.min(doc.text.length(), lineStart(e.line) + e.column - 1);
            boolean visible = start < doc.text.length() && !Character.isWhitespace(doc.text.charAt(start));
            int end = visible ? start + Character.charCount(doc.text.codePointAt(start)) : start;
            add(ERROR, start, end, "manifest", e.getMessage().replaceFirst(" at line \\d+, column \\d+$", ""), null);
            return;
        } catch (NumberFormatException e) {
            add(ERROR, 0, 0, "manifest", "bad unicode escape", null);
            return;
        }
        Project project;
        try {
            project = Project.find(doc.path.getParent(), unsaved);
        } catch (JpmException e) {
            if (!elsewhere(e)) {
                add(e);
                return;
            }
            try {
                Manifest.parse(doc.path, doc.text);
            } catch (JpmException own) {
                add(own);
            }
            return;
        }
        for (Problem p : ProjectChecks.paths(project)) add(p);
        for (Problem p : ProjectChecks.license(project)) add(p);
    }

    private boolean elsewhere(JpmException e) {
        if (e.file() != null) return !same(e.file());
        String message = e.getMessage();
        int end = message.indexOf(Manifest.FILE + ": ");
        return end >= 0 && !message.startsWith(doc.path + ": ");
    }

    private boolean same(Path file) {
        return file.toAbsolutePath().normalize().equals(doc.path);
    }

    private void add(JpmException e) {
        String message = e.getMessage();
        if (message.startsWith(doc.path + ": ")) message = message.substring(doc.path.toString().length() + 2);
        add(ERROR, e.line(), "manifest", message, e.hint());
    }

    private void add(Problem p) {
        if (p.file() == null || !same(p.file())) return;
        add(
                p.severity() == Problem.Severity.ERROR ? ERROR : WARNING,
                p.line() == null ? 0 : p.line(),
                p.check(),
                p.message(),
                p.hint()
        );
    }

    private void add(int severity, int line, String code, String message, String hint) {
        int start = lineStart(Math.max(1, line)), end = doc.text.indexOf('\n', start);
        if (end < 0) end = doc.text.length();
        Span span = new Span(start, end, message);
        if (line > 0) span.search(root);
        Jsonc.Member member = span.member();
        if (member != null) {
            add(severity, member.keyStart, Math.min(end, member.value.end), code, message, hint);
            return;
        }
        while (end > start && Character.isWhitespace(doc.text.charAt(end - 1))) end--;
        while (start < end && Character.isWhitespace(doc.text.charAt(start))) start++;
        add(severity, start, end, code, message, hint);
    }

    private void add(int severity, int start, int end, String code, String message, String hint) {
        int last = end;
        while (last > start && Character.isWhitespace(doc.text.charAt(last - 1))) last--;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("range", doc.range(start, last));
        d.put("severity", severity);
        d.put("source", Diagnostics.JPM);
        d.put("code", code);
        d.put("message", hint == null ? message : message + " (" + hint + ")");
        found.add(d);
    }

    private int lineStart(int line) {
        int at = 0;
        for (int i = 1; i < line; i++) {
            int next = doc.text.indexOf('\n', at);
            if (next < 0) return at;
            at = next + 1;
        }
        return at;
    }

    private static final class Span {
        private final int start, end;
        private final String message;
        private Jsonc.Member best;
        private int rank = -1;
        private boolean unclear;

        Span(int start, int end, String message) {
            this.start = start;
            this.end = end;
            this.message = message;
        }

        Jsonc.Member member() {
            return rank == 0 && unclear ? null : best;
        }

        private int named(Jsonc.Member m) {
            if (message.contains("\"" + m.key + "\"")
                    || message.contains("\"" + m.key.substring(m.key.lastIndexOf(':') + 1) + "\""))
                return 3;
            if (m.key.length() > 2 && message.contains(m.key)) return 2;
            return m.value.value instanceof String s && !s.isEmpty() && message.contains(s) ? 1 : 0;
        }

        void search(Jsonc.Node node) {
            if (node.isObject()) {
                for (Jsonc.Member m : node.members.values()) {
                    if (m.keyStart >= start && m.keyStart < end) {
                        int named = named(m);
                        if (named > rank || named == rank && named > 0) {
                            rank = named;
                            best = m;
                        } else if (rank == 0 && m.keyStart > best.value.end) {
                            unclear = true;
                        }
                    }
                    search(m.value);
                }
            } else if (node.isArray()) {
                for (Jsonc.Node item : node.items) search(item);
            }
        }
    }
}
