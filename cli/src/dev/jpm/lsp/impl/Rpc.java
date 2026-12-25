package dev.jpm.lsp.impl;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Rpc {
    static final int PARSE_ERROR = -32700;
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INVALID_PARAMS = -32602;
    static final int INTERNAL_ERROR = -32603;
    static final int NOT_INITIALIZED = -32002;
    static final int CANCELLED = -32800;
    static final int CONTENT_MODIFIED = -32801;
    static final int REQUEST_FAILED = -32803;

    private Rpc() {
    }

    static final class Failure extends RuntimeException {
        final int code;

        Failure(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    static Map<String, Object> request(Object id, String method, Object params) {
        Map<String, Object> m = notification(method, params);
        m.put("id", id);
        return m;
    }

    static Map<String, Object> notification(String method, Object params) {
        Map<String, Object> m = message();
        m.put("method", method);
        if (params != null) m.put("params", params);
        return m;
    }

    static Map<String, Object> result(Object id, Object result) {
        Map<String, Object> m = message();
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    static Map<String, Object> error(Object id, int code, String message) {
        Map<String, Object> m = message();
        m.put("id", id);
        m.put("error", Map.of("code", code, "message", String.valueOf(message)));
        return m;
    }

    private static Map<String, Object> message() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        return m;
    }

    static Object at(Object from, String... path) {
        Object v = from;
        for (String key : path) v = v instanceof Map<?, ?> m ? m.get(key) : null;
        return v;
    }

    static String text(Object from, String... path) {
        if (at(from, path) instanceof String s) return s;
        throw invalid(path, "a string");
    }

    static int number(Object from, String... path) {
        if (at(from, path) instanceof Number n) return n.intValue();
        throw invalid(path, "a number");
    }

    static List<?> list(Object from, String... path) {
        if (at(from, path) instanceof List<?> l) return l;
        throw invalid(path, "a list");
    }

    private static Failure invalid(String[] path, String what) {
        return new Failure(INVALID_PARAMS, "\"" + String.join(".", path) + "\" must be " + what);
    }

    static boolean isRange(Object range) {
        for (String side : List.of("start", "end")) {
            for (String part : List.of("line", "character")) {
                if (!(at(range, side, part) instanceof Number n) || n.intValue() < 0) return false;
            }
        }
        return true;
    }

    static boolean isEdit(Object edit) {
        return isRange(at(edit, "range")) && at(edit, "newText") instanceof String;
    }
}
