package dev.jpm.lsp.impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class JsonCursor {
    static final String ITEM = "[]";

    enum Kind {
        KEY, VALUE, NONE
    }

    private enum State {
        KEY, COLON, VALUE, DONE
    }

    private static final class Frame {
        final boolean object;
        final Set<String> keys = new LinkedHashSet<>();
        State state;
        String key;

        Frame(boolean object) {
            this.object = object;
            this.state = object ? State.KEY : State.VALUE;
        }
    }

    final Kind kind;
    final List<String> path;
    final String token;
    final int start, end;
    final Set<String> siblings;

    private JsonCursor(Kind kind, List<String> path, String token, int start, int end, Set<String> siblings) {
        this.kind = kind;
        this.path = path;
        this.token = token;
        this.start = start;
        this.end = end;
        this.siblings = siblings;
    }

    static JsonCursor at(String text, int offset) {
        Deque<Frame> stack = new ArrayDeque<>();
        State top = State.VALUE;
        JsonCursor found = null;
        Frame within = null;
        int i = 0, n = text.length();
        while (true) {
            int s = i;
            while (s < n && (Character.isWhitespace(text.charAt(s)) || text.charAt(s) == '\uFEFF')) s++;
            if (s + 1 < n && text.charAt(s) == '/' && (text.charAt(s + 1) == '/' || text.charAt(s + 1) == '*')) {
                boolean line = text.charAt(s + 1) == '/';
                int close = line ? text.indexOf('\n', s) : text.indexOf("*/", s + 2);
                int e = close < 0 ? n : line ? close : close + 2;
                if (found == null && offset > s && (offset < e || line && offset == e)) return none(offset);
                if (found == null && offset <= s) {
                    found = empty(stack, top, offset);
                    if (found.kind != Kind.KEY) return found;
                    within = stack.peek();
                }
                i = e;
                continue;
            }
            char c = s < n ? text.charAt(s) : 0;
            boolean word = s < n && "{}[],:".indexOf(c) < 0;
            int e = s >= n ? n : c == '"' ? stringEnd(text, s) : word ? wordEnd(text, s) : s + 1;
            Frame frame = stack.peek();
            State state = frame == null ? top : frame.state;
            boolean key = frame != null && frame.object && state != State.VALUE;
            if (found == null && (word ? offset <= e : offset <= s)) {
                found = offset < s
                        ? empty(stack, top, offset)
                        : word ? token(stack, key, text.substring(s, e), s, e) : empty(stack, top, offset);
                if (found.kind != Kind.KEY) return found;
                within = frame;
                if (word && offset >= s) {
                    if (frame != null) {
                        frame.state = State.COLON;
                        frame.key = unquoted(text.substring(s, e));
                    }
                    i = e;
                    continue;
                }
            }
            if (s >= n) return found;
            i = e;
            if (word) {
                if (key) {
                    frame.key = unquoted(text.substring(s, e));
                    frame.keys.add(frame.key);
                    frame.state = State.COLON;
                } else if (frame != null) frame.state = State.DONE;
                else top = State.DONE;
                continue;
            }
            switch (c) {
                case '{', '[' -> stack.push(new Frame(c == '{'));
                case '}', ']' -> {
                    if (frame == null) continue;
                    if (found != null && frame == within) return found;
                    stack.pop();
                    if (stack.peek() != null) stack.peek().state = State.DONE;
                    else top = State.DONE;
                }
                case ':' -> {
                    if (frame != null && frame.object) frame.state = State.VALUE;
                }
                default -> {
                    if (frame != null) frame.state = frame.object ? State.KEY : State.VALUE;
                }
            }
        }
    }

    private static JsonCursor none(int offset) {
        return new JsonCursor(Kind.NONE, List.of(), "", offset, offset, Set.of());
    }

    private static JsonCursor empty(Deque<Frame> stack, State top, int offset) {
        Frame frame = stack.peek();
        State state = frame == null ? top : frame.state;
        if (frame == null || state == State.COLON || !frame.object && state == State.DONE) return none(offset);
        return token(stack, frame.object && state != State.VALUE, "", offset, offset);
    }

    private static JsonCursor token(Deque<Frame> stack, boolean key, String token, int start, int end) {
        List<String> path = new ArrayList<>();
        for (Iterator<Frame> it = stack.descendingIterator(); it.hasNext(); ) {
            Frame f = it.next();
            if (key && !it.hasNext()) break;
            path.add(f.object ? f.key : ITEM);
        }
        return new JsonCursor(key ? Kind.KEY : Kind.VALUE, path, token, start, end, key ? stack.peek().keys : Set.of());
    }

    private static int stringEnd(String text, int start) {
        for (int i = start + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') i++;
            else if (c == '"') return i + 1;
            else if (c == '\n' || c == '\r') return i;
        }
        return text.length();
    }

    private static int wordEnd(String text, int start) {
        int i = start + 1;
        while (i < text.length()
                && "{}[],:\"/".indexOf(text.charAt(i)) < 0
                && !Character.isWhitespace(text.charAt(i)))
            i++;
        return i;
    }

    static String unquoted(String token) {
        if (!token.startsWith("\"")) return token;
        boolean closed = token.length() > 1 && token.endsWith("\"") && !token.endsWith("\\\"");
        return token.substring(1, closed ? token.length() - 1 : token.length());
    }

    String word() {
        return unquoted(token);
    }
}
