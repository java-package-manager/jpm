package dev.jpm.api.log;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * jpm's console output, for jpm and its extensions: the only class that writes to {@code System.out} and
 * {@code System.err}.
 *
 * <p>Messages have a {@link Level} and go to stderr, so stdout carries only what a command produces
 * ({@link #out(String)}): help text, {@code jpm why} and so on. {@code --quiet} shows errors and warnings only,
 * {@code --verbose} adds debug messages, {@code -vv} trace messages too. An extension inherits jpm's level and
 * colors through {@code JPM_VERBOSE} and {@code JPM_COLOR}, so it prints the way the jpm that runs it does.
 *
 * <p>Colors: errors are red, warnings orange (yellow where only 16 colors are known to work), debug messages
 * yellow, trace messages dim. Whether to color is decided once, see {@link Color}: on a terminal, and in the logs
 * of CI services that show colors, such as GitHub Actions.
 *
 * <p>In GitHub Actions ({@code GITHUB_ACTIONS=true}), errors and warnings are also workflow commands
 * ({@code ::error file=...,line=...::...}), so they show up as annotations on the run and on the pull request.
 * {@code JPM_ANNOTATIONS=0} turns that off.
 */
public final class Log {
    private Log() {
    }

    /**
     * How much is printed, from least to most.
     */
    public enum Level {
        /**
         * Errors only: {@code --quiet} shows these and warnings.
         */
        ERROR,
        /**
         * Warnings.
         */
        WARN,
        /**
         * Status lines and plain messages, the default.
         */
        INFO,
        /**
         * Debug messages, with {@code --verbose}.
         */
        DEBUG,
        /**
         * Trace messages, with {@code -vv}.
         */
        TRACE;

        /**
         * Reads {@code JPM_VERBOSE}.
         *
         * @param value the variable's value, or null when it is not set
         * @return {@code INFO} for null, empty, {@code 0} or {@code false}; {@code TRACE} for {@code 2} or
         * {@code trace}; {@code DEBUG} for anything else
         */
        public static Level fromVerboseEnv(String value) {
            if (value == null) return INFO;
            String v = value.strip().toLowerCase(Locale.ROOT);
            if (v.isEmpty() || v.equals("0") || v.equals("false")) return INFO;
            if (v.equals("2") || v.equals("trace")) return TRACE;
            return DEBUG;
        }
    }

    /**
     * When to color output: {@code --color=auto|always|never}.
     */
    public enum Color {
        /**
         * Where colors are known to show.
         */
        AUTO,
        /**
         * Always.
         */
        ALWAYS,
        /**
         * Never.
         */
        NEVER;

        private static final List<String> CI_WITH_COLORS = List.of("GITHUB_ACTIONS", "GITEA_ACTIONS", "GITLAB_CI", "BUILDKITE",
                "CIRCLECI", "TF_BUILD", "DRONE", "TRAVIS", "TEAMCITY_VERSION");

        /**
         * Parses a color mode.
         *
         * @param s {@code auto}, {@code always} (or {@code 1}, {@code true}, {@code yes}) or {@code never} (or
         *          {@code 0}, {@code false}, {@code no})
         * @return the mode, or null for anything else
         */
        public static Color parse(String s) {
            if (s == null) return null;
            return switch (s.strip().toLowerCase(Locale.ROOT)) {
                case "auto" -> AUTO;
                case "always", "1", "true", "yes" -> ALWAYS;
                case "never", "0", "false", "no" -> NEVER;
                default -> null;
            };
        }

        /**
         * Whether to color, from the first that is set: the {@code --color} flag, {@code JPM_COLOR}, {@code NO_COLOR}
         * (never), {@code FORCE_COLOR} (always, unless it is {@code 0}); then a terminal that is not {@code dumb},
         * and the log of a CI service that shows colors ({@link #ci}).
         *
         * @param flag     the {@code --color} flag, or null
         * @param env      the environment
         * @param terminal whether stderr is a terminal
         * @return true to color
         */
        public static boolean decide(Color flag, UnaryOperator<String> env, boolean terminal) {
            Color c = flag != null && flag != AUTO ? flag : null;
            if (c == null) c = parse(env.apply("JPM_COLOR"));
            if (c == null || c == AUTO) {
                if (present(env.apply("NO_COLOR"))) c = NEVER;
                else if (env.apply("FORCE_COLOR") != null)
                    c = "0".equals(env.apply("FORCE_COLOR").strip()) ? NEVER : ALWAYS;
            }
            if (c == null || c == AUTO) return terminal ? !"dumb".equals(env.apply("TERM")) : ci(env);
            return c == ALWAYS;
        }

        /**
         * Whether this is the log of a CI service that shows ANSI colors although it is no terminal.
         *
         * @param env the environment
         * @return true for GitHub Actions, Gitea Actions, GitLab CI, Buildkite, CircleCI, Azure Pipelines, Drone,
         * Travis CI and TeamCity
         */
        public static boolean ci(UnaryOperator<String> env) {
            for (String v : CI_WITH_COLORS)
                if (present(env.apply(v)) && !"false".equalsIgnoreCase(env.apply(v))) return true;
            return false;
        }

        /**
         * Whether 256 colors show, for orange: a {@code 256color} terminal, {@code COLORTERM}, Windows Terminal,
         * a terminal that names itself ({@code TERM_PROGRAM}, such as VS Code's or iTerm2), JetBrains IDEs' terminal,
         * or a CI log ({@link #ci}).
         *
         * @param env the environment
         * @return true when 256 colors show
         */
        public static boolean has256(UnaryOperator<String> env) {
            String term = env.apply("TERM");
            return (term != null && term.contains("256color")) || present(env.apply("COLORTERM")) || present(env.apply("WT_SESSION"))
                    || present(env.apply("TERM_PROGRAM")) || present(env.apply("TERMINAL_EMULATOR")) || ci(env);
        }
    }

    private static boolean present(String s) {
        return s != null && !s.isEmpty();
    }

    private static PrintStream out() {
        return System.out;
    }

    private static PrintStream err() {
        return System.err;
    }

    private static final boolean TERMINAL = System.console() != null;

    private static Level level = Level.fromVerboseEnv(System.getenv("JPM_VERBOSE"));
    private static boolean color = Color.decide(null, System::getenv, TERMINAL);
    private static final boolean COLORS_256 = Color.has256(System::getenv);
    private static final boolean ANNOTATIONS = annotations(System::getenv);
    private static final String WORKSPACE = System.getenv("GITHUB_WORKSPACE");

    /**
     * Whether errors and warnings are also GitHub workflow commands: in GitHub Actions, unless {@code JPM_ANNOTATIONS}
     * is {@code 0}.
     *
     * @param env the environment
     * @return true to annotate
     */
    public static boolean annotations(UnaryOperator<String> env) {
        String off = env.apply("JPM_ANNOTATIONS");
        if (off != null && Color.parse(off) == Color.NEVER) return false;
        return "true".equals(env.apply("GITHUB_ACTIONS"));
    }

    /**
     * Whether errors and warnings are GitHub workflow commands in this process, which carry their file and line
     * themselves, so a message passed with a file should not repeat it.
     *
     * @return true in GitHub Actions, unless {@code JPM_ANNOTATIONS} is {@code 0} or a {@link #sink} takes the messages
     */
    public static boolean annotating() {
        return ANNOTATIONS && sink == null;
    }

    /**
     * Sets the level and color mode from the command line.
     *
     * @param newLevel  the level, or null to keep the one the environment chose
     * @param colorFlag the {@code --color} flag, or null
     */
    public static void configure(Level newLevel, Color colorFlag) {
        if (newLevel != null) level = newLevel;
        color = Color.decide(colorFlag, System::getenv, TERMINAL);
    }

    /**
     * The level messages are shown at.
     *
     * @return the level
     */
    public static Level level() {
        return level;
    }

    /**
     * Whether messages of a level are shown.
     *
     * @param l a level
     * @return true when they are
     */
    public static boolean enabled(Level l) {
        return l.compareTo(level) <= 0;
    }

    /**
     * Whether debug messages and stack traces are shown: {@code --verbose} or {@code JPM_VERBOSE}.
     *
     * @return true when they are
     */
    public static boolean verbose() {
        return enabled(Level.DEBUG);
    }

    /**
     * Whether output is colored. Child processes get {@code JPM_COLOR} from it.
     *
     * @return true when it is
     */
    public static boolean color() {
        return color;
    }

    /**
     * Variables for child processes (scripts, hooks, extensions), so that they, and the jpm they call back into,
     * print the way this one does.
     *
     * @return {@code JPM_COLOR}, and {@code JPM_VERBOSE} when verbose
     */
    public static Map<String, String> childEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("JPM_COLOR", color ? "1" : "0");
        if (enabled(Level.TRACE)) env.put("JPM_VERBOSE", "2");
        else if (enabled(Level.DEBUG)) env.put("JPM_VERBOSE", "1");
        return env;
    }

    /**
     * Where messages go instead of the console, for example to a protocol client (see {@link #sink}).
     */
    public interface Sink {
        /**
         * One message.
         *
         * @param level   its level
         * @param message its text, without colors
         */
        void log(Level level, String message);
    }

    private static volatile Sink sink;

    /**
     * Sends every message, and what would go to stdout, to a sink instead of the console. {@code jpm api} uses it,
     * because its stdout carries protocol messages only.
     *
     * @param s the sink, or null to print again
     */
    public static void sink(Sink s) {
        sink = s;
    }

    /**
     * Hands the process's stdout to the caller (the {@code jpm api} protocol) and points {@code System.out} at
     * stderr, so that nothing else can write to it.
     *
     * @return the process's stdout
     */
    @SuppressWarnings("IOStreamConstructor")
    public static java.io.OutputStream claimStdout() {
        java.io.OutputStream stdout = new java.io.BufferedOutputStream(new java.io.FileOutputStream(java.io.FileDescriptor.out));
        System.setOut(System.err);
        return stdout;
    }

    /**
     * stderr, where output that must not reach stdout goes, such as a child's output under {@code jpm api}.
     *
     * @return stderr
     */
    public static PrintStream stderr() {
        return err();
    }

    /**
     * Whether a {@link #sink(Sink)} receives the messages, so stdout is not the program's to print on.
     *
     * @return true while one does
     */
    public static boolean sunk() {
        return sink != null;
    }

    private static boolean toSink(Level level, String msg) {
        Sink s = sink;
        if (s == null) return false;
        if (enabled(level)) s.log(level, msg);
        return true;
    }

    /**
     * An error, always shown, in red.
     *
     * @param msg what went wrong
     */
    public static void error(String msg) {
        error(msg, null, 0);
    }

    /**
     * An error about a place in a file, always shown, in red; in GitHub Actions an annotation on that line.
     *
     * @param msg  what went wrong
     * @param file the file, or null
     * @param line its 1-based line, or 0 for none
     */
    public static void error(String msg, Path file, int line) {
        if (toSink(Level.ERROR, msg)) return;
        if (ANNOTATIONS) err().println(annotation("error", msg, file, line));
        else err().println(c("1;31", "error:") + " " + c("31", msg));
    }

    /**
     * A warning, shown unless only errors are, in orange.
     *
     * @param msg what is wrong
     */
    public static void warn(String msg) {
        warn(msg, null, 0);
    }

    /**
     * A warning about a place in a file, shown unless only errors are, in orange; in GitHub Actions an annotation
     * on that line.
     *
     * @param msg  what is wrong
     * @param file the file, or null
     * @param line its 1-based line, or 0 for none
     */
    public static void warn(String msg, Path file, int line) {
        if (toSink(Level.WARN, msg)) return;
        if (!enabled(Level.WARN)) return;
        if (ANNOTATIONS) err().println(annotation("warning", msg, file, line));
        else
            err().println(c(COLORS_256 ? "1;38;5;208" : "1;33", "warning:") + " " + c(COLORS_256 ? "38;5;208" : "33", msg));
    }

    /**
     * A GitHub workflow command for an error or a warning.
     *
     * @param kind {@code error} or {@code warning}
     * @param msg  the message
     * @param file the file, or null
     * @param line its 1-based line, or 0 for none
     * @return the command, such as {@code ::error file=project.jsonc,line=3,title=jpm::message}
     */
    public static String annotation(String kind, String msg, Path file, int line) {
        return annotation(kind, msg, file, line, WORKSPACE);
    }

    static String annotation(String kind, String msg, Path file, int line, String workspace) {
        StringBuilder sb = new StringBuilder("::").append(kind).append(' ');
        if (file != null) {
            sb.append("file=").append(property(relativeToWorkspace(file, workspace))).append(',');
            if (line > 0) sb.append("line=").append(line).append(',');
        }
        return sb.append("title=jpm::").append(data(msg)).toString();
    }

    private static String relativeToWorkspace(Path file, String workspace) {
        if (workspace != null && !workspace.isEmpty() && file.isAbsolute()) {
            Path ws = real(Path.of(workspace).toAbsolutePath().normalize());
            Path f = real(file.normalize());
            if (f.startsWith(ws)) return ws.relativize(f).toString().replace('\\', '/');
        }
        return file.toString().replace('\\', '/');
    }

    private static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (java.io.IOException | RuntimeException e) {
            Path parent = p.getParent();
            return parent == null ? p : real(parent).resolve(p.getFileName());
        }
    }

    private static String data(String s) {
        return s.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A");
    }

    private static String property(String s) {
        return data(s).replace(":", "%3A").replace(",", "%2C");
    }

    /**
     * A plain message, for example a next step.
     *
     * @param msg the message
     */
    public static void info(String msg) {
        if (toSink(Level.INFO, msg)) return;
        if (enabled(Level.INFO)) err().println(msg);
    }

    /**
     * A status line: the verb right-aligned in green, then the message ({@code    Compiled app 1.0.0}).
     *
     * @param verb what happened, such as {@code Compiled}
     * @param msg  to what
     */
    public static void step(String verb, String msg) {
        if (toSink(Level.INFO, verb + " " + msg)) return;
        if (enabled(Level.INFO)) err().println(c("1;32", String.format("%12s", verb)) + " " + msg);
    }

    /**
     * A debug message, in yellow, with {@code --verbose}.
     *
     * @param msg the message
     */
    public static void debug(String msg) {
        if (toSink(Level.DEBUG, msg)) return;
        if (enabled(Level.DEBUG)) err().println(c("33", "  " + msg));
    }

    /**
     * A trace message, dim, with {@code -vv}.
     *
     * @param msg the message
     */
    public static void trace(String msg) {
        if (toSink(Level.TRACE, msg)) return;
        if (enabled(Level.TRACE)) err().println(c("2", "  " + msg));
    }

    /**
     * What a command produces, on stdout, at every level: the help text, for example.
     *
     * @param line one line
     */
    public static void out(String line) {
        if (toSink(Level.INFO, line)) return;
        out().println(line);
    }

    /**
     * Like {@link #out(String)}, without a line break.
     *
     * @param text the text
     */
    public static void print(String text) {
        if (toSink(Level.INFO, text.stripTrailing())) return;
        out().print(text);
    }

    /**
     * Output of a tool the program ran, such as javac's errors and warnings, on stderr at every level.
     *
     * @param text the tool's output
     */
    public static void tool(String text) {
        if (text.isEmpty() || toSink(Level.INFO, text)) return;
        err().println(text);
    }

    /**
     * The stack trace of an unexpected failure, shown with {@code --verbose} only.
     *
     * @param t the failure, or null
     */
    public static void stackTrace(Throwable t) {
        if (verbose() && t != null) err().print(stackTraceText(t));
    }

    /**
     * A stack trace as text, in the JDK's format: the failure, its frames, then what it suppressed and its causes.
     *
     * @param t the failure
     * @return the text, one frame per line
     */
    public static String stackTraceText(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        append(sb, t, "", "", seen);
        return sb.toString();
    }

    private static void append(StringBuilder sb, Throwable t, String caption, String indent, Set<Throwable> seen) {
        if (!seen.add(t)) {
            sb.append(indent).append(caption).append("[CIRCULAR REFERENCE: ").append(t).append("]\n");
            return;
        }
        sb.append(indent).append(caption).append(t).append('\n');
        for (StackTraceElement e : t.getStackTrace()) sb.append(indent).append("\tat ").append(e).append('\n');
        for (Throwable s : t.getSuppressed()) append(sb, s, "Suppressed: ", indent + "\t", seen);
        if (t.getCause() != null) append(sb, t.getCause(), "Caused by: ", indent, seen);
    }

    /**
     * Flushes stdout and stderr, before the program exits.
     */
    public static void flush() {
        out().flush();
        err().flush();
    }

    /**
     * A progress line, redrawn in place ({@code  Downloading x 42% of 180 MB}). Nothing is drawn unless stderr is a
     * terminal and info messages are shown, so logs and CI output stay clean.
     *
     * @param verb  what is happening, such as {@code Downloading}
     * @param label to what
     * @return the progress line, to update and close
     */
    public static Progress progress(String verb, String label) {
        return new Progress(TERMINAL && enabled(Level.INFO) && sink == null, verb, label);
    }

    /**
     * See {@link #progress(String, String)}.
     */
    public static final class Progress implements AutoCloseable {
        private final boolean draw;
        private final String verb, label;
        private int last = -1;
        private boolean drawn;

        private Progress(boolean draw, String verb, String label) {
            this.draw = draw;
            this.verb = verb;
            this.label = label;
        }

        /**
         * Shows how far it is; does nothing when the total is unknown.
         *
         * @param done  the bytes done
         * @param total the bytes in all, or 0 or less when unknown
         */
        public void update(long done, long total) {
            if (!draw || total <= 0) return;
            int pct = (int) (done * 100 / total);
            if (pct == last) return;
            last = pct;
            drawn = true;
            err().print("\r" + c("1;32", String.format("%12s", verb)) + " " + label + " " + pct + "% of " + (total >> 20) + " MB");
        }

        /**
         * Clears the line.
         */
        @Override
        public void close() {
            if (drawn) err().print("\r\u001b[K");
        }
    }

    /**
     * Text in bold, when output is colored.
     *
     * @param s the text
     * @return it, bold
     */
    public static String bold(String s) {
        return c("1", s);
    }

    /**
     * Text dimmed, when output is colored.
     *
     * @param s the text
     * @return it, dimmed
     */
    public static String dim(String s) {
        return c("2", s);
    }

    private static String c(String code, String s) {
        return color ? "\u001b[" + code + "m" + s + "\u001b[0m" : s;
    }
}
