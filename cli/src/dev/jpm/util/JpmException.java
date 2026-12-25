package dev.jpm.util;

import java.io.IOException;
import java.nio.file.Path;

/**
 * A failure the user can act on. jpm prints it without a stack trace (unless {@code --verbose}): the
 * message says what went wrong, the location where (a file and line, for manifest errors), and the hint
 * what to do next.
 */
public class JpmException extends RuntimeException {
    private final int exitCode;
    private final String location;
    private final String hint;

    /**
     * A failure with exit code 1.
     */
    public JpmException(String message) {
        this(message, 1);
    }

    /**
     * A failure with an exit code (2 for wrong usage).
     */
    public JpmException(String message, int exitCode) {
        this(message, null, exitCode, null, null);
    }

    /**
     * A failure caused by another exception, whose stack trace {@code --verbose} shows.
     */
    public JpmException(String message, Throwable cause) {
        this(message, cause, 1, null, null);
    }

    private JpmException(String message, Throwable cause, int exitCode, String location, String hint) {
        super(message, cause);
        this.exitCode = exitCode;
        this.location = location;
        this.hint = hint;
    }

    /**
     * A failure at a line of a file, such as a field in {@code project.jsonc}.
     */
    public static JpmException at(Path file, int line, String message) {
        return new JpmException(message, null, 1, file + (line > 0 ? ":" + line : ""), null);
    }

    /**
     * A file, network or process operation that failed: {@code what}, then why in words, and what to do about it when
     * that is known.
     *
     * @param what what jpm could not do, such as {@code Could not read project.jsonc}
     */
    public static JpmException io(String what, IOException e) {
        Path file = Reasons.file(e);
        String at = file == null || what.contains(file.toString()) || file.toString().endsWith(".tmp")
                ? ""
                : " (" + file + ")";
        return new JpmException(what + ": " + Reasons.reason(e) + at, e, 1, null, Reasons.hint(e));
    }

    /**
     * Like {@link #io(String, IOException)} for a jar or another archive: a broken one in jpm's cache can be deleted.
     */
    public static JpmException archive(String what, Path archive, IOException e) {
        JpmException x = io(what + " " + archive, e);
        String corrupt = Reasons.corrupt(archive, e);
        return corrupt == null ? x : x.withHint(corrupt);
    }

    /**
     * The same failure in other words, for example with what it was for; the location, the hint and the cause stay.
     */
    public JpmException withMessage(String message) {
        return new JpmException(message, getCause() == null ? this : getCause(), exitCode, location, hint);
    }

    /**
     * The same failure at a line of a file, unless it has a location already.
     */
    public JpmException in(Path file, int line) {
        return location != null
                ? this
                : new JpmException(getMessage(), getCause(), exitCode, at(file, line, "").location, hint);
    }

    /**
     * The same failure with what to do next, for example the command that fixes it.
     */
    public JpmException withHint(String hint) {
        return new JpmException(getMessage(), getCause(), exitCode, location, hint);
    }

    /**
     * The message and, in parentheses, the hint: for a warning that goes on without what failed.
     */
    public String summary() {
        return getMessage() + (hint == null ? "" : " (" + hint + ")");
    }

    /**
     * The exit code jpm ends with.
     */
    public int exitCode() {
        return exitCode;
    }

    /**
     * Where the failure is, as {@code file:line}, or null.
     */
    public String location() {
        return location;
    }

    /**
     * The file of {@link #location()}, or null when there is none.
     */
    public Path file() {
        if (location == null) return null;
        int colon = location.lastIndexOf(':');
        return Path.of(
                colon > 0 && location.substring(colon + 1).matches("\\d+") ? location.substring(0, colon) : location
        );
    }

    /**
     * The 1-based line of {@link #location()}, or 0 when it names none.
     */
    public int line() {
        if (location == null) return 0;
        int colon = location.lastIndexOf(':');
        return colon > 0 && location.substring(colon + 1).matches("\\d+")
                ? Integer.parseInt(location.substring(colon + 1))
                : 0;
    }

    /**
     * What to do next, or null.
     */
    public String hint() {
        return hint;
    }
}
