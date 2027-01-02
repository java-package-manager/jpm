package dev.jpm.api.log;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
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
 *
 * @since 0.21.0
 */
public final class Log {
    private Log() {
    }

    /**
     * How much is printed, from least to most.
     *
     * @since 0.21.0
     */
    public enum Level {
        /**
         * Errors only: {@code --quiet} shows these and warnings.
         *
         * @since 0.21.0
         */
        ERROR,
        /**
         * Warnings.
         *
         * @since 0.21.0
         */
        WARN,
        /**
         * Status lines and plain messages, the default.
         *
         * @since 0.21.0
         */
        INFO,
        /**
         * Debug messages, with {@code --verbose}.
         *
         * @since 0.21.0
         */
        DEBUG,
        /**
         * Trace messages, with {@code -vv}.
         *
         * @since 0.21.0
         */
        TRACE;

        /**
         * Reads {@code JPM_VERBOSE}.
         *
         * @param value the variable's value, or null when it is not set
         * @return {@code INFO} for null, empty, {@code 0} or {@code false}; {@code TRACE} for {@code 2} or
         * {@code trace}; {@code DEBUG} for anything else
         * @since 0.21.0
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
     *
     * @since 0.21.0
     */
    public enum Color {
        /**
         * Where colors are known to show.
         *
         * @since 0.21.0
         */
        AUTO,
        /**
         * Always.
         *
         * @since 0.21.0
         */
        ALWAYS,
        /**
         * Never.
         *
         * @since 0.21.0
         */
        NEVER;

        private static final List<String> CI_WITH_COLORS = List.of(
                "GITHUB_ACTIONS",
                "GITEA_ACTIONS",
                "GITLAB_CI",
                "BUILDKITE",
                "CIRCLECI",
                "TF_BUILD",
                "DRONE",
                "TRAVIS",
                "TEAMCITY_VERSION"
        );

        /**
         * Parses a color mode.
         *
         * @param s {@code auto}, {@code always} (or {@code 1}, {@code true}, {@code yes}) or {@code never} (or
         *          {@code 0}, {@code false}, {@code no})
         * @return the mode, or null for anything else
         * @since 0.21.0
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
         * @since 0.21.0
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
         * @since 0.21.0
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
         * @since 0.21.0
         */
        public static boolean has256(UnaryOperator<String> env) {
            String term = env.apply("TERM");
            return (term != null && term.contains("256color"))
                    || present(env.apply("COLORTERM"))
                    || present(env.apply("WT_SESSION"))
                    || present(env.apply("TERM_PROGRAM"))
                    || present(env.apply("TERMINAL_EMULATOR"))
                    || ci(env);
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
     * @since 0.21.0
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
     * @since 0.21.0
     */
    public static boolean annotating() {
        return ANNOTATIONS && sink == null;
    }

    /**
     * Sets the level and color mode from the command line.
     *
     * @param newLevel  the level, or null to keep the one the environment chose
     * @param colorFlag the {@code --color} flag, or null
     * @since 0.21.0
     */
    public static void configure(Level newLevel, Color colorFlag) {
        if (newLevel != null) level = newLevel;
        color = Color.decide(colorFlag, System::getenv, TERMINAL);
    }

    /**
     * The level messages are shown at.
     *
     * @return the level
     * @since 0.21.0
     */
    public static Level level() {
        return level;
    }

    /**
     * Whether messages of a level are shown.
     *
     * @param l a level
     * @return true when they are
     * @since 0.21.0
     */
    public static boolean enabled(Level l) {
        return l.compareTo(level) <= 0;
    }

    /**
     * Whether debug messages and stack traces are shown: {@code --verbose} or {@code JPM_VERBOSE}.
     *
     * @return true when they are
     * @since 0.21.0
     */
    public static boolean verbose() {
        return enabled(Level.DEBUG);
    }

    /**
     * Whether output is colored. Child processes get {@code JPM_COLOR} from it.
     *
     * @return true when it is
     * @since 0.21.0
     */
    public static boolean color() {
        return color;
    }

    /**
     * Variables for child processes (scripts, hooks, extensions), so that they, and the jpm they call back into,
     * print the way this one does.
     *
     * @return {@code JPM_COLOR}, and {@code JPM_VERBOSE} when verbose
     * @since 0.21.0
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
     *
     * @since 0.21.0
     */
    public interface Sink {
        /**
         * One message.
         *
         * @param level   its level
         * @param message its text, without colors
         * @since 0.21.0
         */
        void log(Level level, String message);
    }

    private static volatile Sink sink;

    /**
     * Sends every message, and what would go to stdout, to a sink instead of the console. {@code jpm api} uses it,
     * because its stdout carries protocol messages only.
     *
     * @param s the sink, or null to print again
     * @since 0.21.0
     */
    public static void sink(Sink s) {
        sink = s;
    }

    /**
     * Hands the process's stdout to the caller (the {@code jpm api} protocol) and points {@code System.out} at
     * stderr, so that nothing else can write to it.
     *
     * @return the process's stdout
     * @since 0.21.0
     */
    @SuppressWarnings("IOStreamConstructor")
    public static OutputStream claimStdout() {
        OutputStream stdout = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out));
        System.setOut(System.err);
        return stdout;
    }

    /**
     * stderr, where output that must not reach stdout goes, such as a child's output under {@code jpm api}.
     *
     * @return stderr
     * @since 0.21.0
     */
    public static PrintStream stderr() {
        return err();
    }

    /**
     * Whether a {@link #sink(Sink)} receives the messages, so stdout is not the program's to print on.
     *
     * @return true while one does
     * @since 0.21.0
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
     * @since 0.21.0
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
     * @since 0.21.0
     */
    public static void error(String msg, Path file, int line) {
        if (toSink(Level.ERROR, msg)) return;
        if (ANNOTATIONS) line(err(), annotation("error", msg, file, line));
        else line(err(), c("1;31", "error:") + " " + c("31", msg));
    }

    /**
     * A warning, shown unless only errors are, in orange.
     *
     * @param msg what is wrong
     * @since 0.21.0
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
     * @since 0.21.0
     */
    public static void warn(String msg, Path file, int line) {
        if (toSink(Level.WARN, msg)) return;
        if (!enabled(Level.WARN)) return;
        if (ANNOTATIONS) line(err(), annotation("warning", msg, file, line));
        else
            line(
                    err(),
                    c(COLORS_256 ? "1;38;5;208" : "1;33", "warning:") + " " + c(COLORS_256 ? "38;5;208" : "33", msg)
            );
    }

    /**
     * A GitHub workflow command for an error or a warning.
     *
     * @param kind {@code error} or {@code warning}
     * @param msg  the message
     * @param file the file, or null
     * @param line its 1-based line, or 0 for none
     * @return the command, such as {@code ::error file=project.jsonc,line=3,title=jpm::message}
     * @since 0.21.0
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
        } catch (IOException | RuntimeException e) {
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
     * @since 0.21.0
     */
    public static void info(String msg) {
        if (toSink(Level.INFO, msg)) return;
        if (enabled(Level.INFO)) line(err(), msg);
    }

    /**
     * A status line: the verb right-aligned in green, then the message ({@code    Compiled app 1.0.0}).
     *
     * @param verb what happened, such as {@code Compiled}
     * @param msg  to what
     * @since 0.21.0
     */
    public static void step(String verb, String msg) {
        if (toSink(Level.INFO, verb + " " + msg)) return;
        if (enabled(Level.INFO)) line(err(), c("1;32", String.format("%12s", verb)) + " " + msg);
    }

    /**
     * A debug message, in yellow, with {@code --verbose}.
     *
     * @param msg the message
     * @since 0.21.0
     */
    public static void debug(String msg) {
        if (toSink(Level.DEBUG, msg)) return;
        if (enabled(Level.DEBUG)) line(err(), c("33", "  " + msg));
    }

    /**
     * A trace message, dim, with {@code -vv}.
     *
     * @param msg the message
     * @since 0.21.0
     */
    public static void trace(String msg) {
        if (toSink(Level.TRACE, msg)) return;
        if (enabled(Level.TRACE)) line(err(), c("2", "  " + msg));
    }

    /**
     * What a command produces, on stdout, at every level: the help text, for example.
     *
     * @param line one line
     * @since 0.21.0
     */
    public static void out(String line) {
        if (toSink(Level.INFO, line)) return;
        line(out(), line);
    }

    /**
     * Like {@link #out(String)}, without a line break.
     *
     * @param text the text
     * @since 0.21.0
     */
    public static void print(String text) {
        if (toSink(Level.INFO, text.stripTrailing())) return;
        synchronized (LOCK) {
            clearBar();
            out().print(text);
            out().flush();
            if (!text.isEmpty()) midLine = !text.endsWith("\n");
            drawBar();
        }
    }

    /**
     * Output of a child process, passed on unchanged at every level, above the progress line. The progress line stays
     * away until the child has ended its line.
     *
     * @param bytes  what the child wrote
     * @param length how many of the bytes count
     * @param stderr whether the child wrote it to stderr
     * @since 0.35.0
     */
    public static void child(byte[] bytes, int length, boolean stderr) {
        if (length <= 0) return;
        synchronized (LOCK) {
            clearBar();
            PrintStream stream = stderr || sink != null ? err() : out();
            stream.write(bytes, 0, length);
            stream.flush();
            midLine = bytes[length - 1] != '\n';
            drawBar();
        }
    }

    /**
     * Output of a tool the program ran, such as javac's errors and warnings, on stderr at every level.
     *
     * @param text the tool's output
     * @since 0.21.0
     */
    public static void tool(String text) {
        if (text.isEmpty() || toSink(Level.INFO, text)) return;
        line(err(), text);
    }

    /**
     * The stack trace of an unexpected failure, shown with {@code --verbose} only.
     *
     * @param t the failure, or null
     * @since 0.21.0
     */
    public static void stackTrace(Throwable t) {
        if (verbose() && t != null) line(err(), stackTraceText(t).stripTrailing());
    }

    /**
     * A stack trace as text, in the JDK's format: the failure, its frames, then what it suppressed and its causes.
     *
     * @param t the failure
     * @return the text, one frame per line
     * @since 0.21.0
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
     *
     * @since 0.21.0
     */
    public static void flush() {
        out().flush();
        err().flush();
    }

    private static final Object LOCK = new Object();
    private static final ArrayDeque<Progress> BARS = new ArrayDeque<>();
    private static final long BAR_DELAY_NANOS = 150_000_000L;
    private static int paused;
    private static String shownBar;
    private static boolean midLine;
    private static volatile int columns;
    private static ScheduledExecutorService ticker;
    private static ScheduledFuture<?> ticking;

    private static void line(PrintStream stream, String text) {
        synchronized (LOCK) {
            clearBar();
            stream.println(text);
            midLine = false;
            if (!BARS.isEmpty()) {
                stream.flush();
                drawBar();
            }
        }
    }

    private static void clearBar() {
        if (shownBar == null) return;
        err().print("\r\u001b[K");
        err().flush();
        shownBar = null;
    }

    private static void drawBar() {
        Progress p = BARS.peek();
        if (p == null || paused > 0 || midLine || System.nanoTime() - p.started < BAR_DELAY_NANOS) return;
        String text = c("1;32", String.format("%12s", p.verb)) + " " + fit(p.text(), columns() - 13);
        if (text.equals(shownBar)) return;
        err().print("\r" + text + "\u001b[K");
        err().flush();
        shownBar = text;
    }

    private static String fit(String s, int width) {
        if (width <= 1) return "";
        return s.length() <= width ? s : s.substring(0, width);
    }

    private static int columns() {
        return columns == 0 ? 80 : columns;
    }

    /**
     * The terminal's width in columns, for output that wraps its lines: {@code COLUMNS}, else what the terminal
     * reports, else 80.
     *
     * @return the width
     * @since 0.28.0
     */
    public static int width() {
        if (columns == 0) columns = terminalColumns(System::getenv);
        return columns;
    }

    static int terminalColumns(UnaryOperator<String> env) {
        String c = env.apply("COLUMNS");
        if (c != null && c.strip().matches("[1-9]\\d{0,4}")) return Integer.parseInt(c.strip());
        File tty = new File("/dev/tty");
        if (!tty.exists()) return 80;
        try {
            Process p = new ProcessBuilder("stty", "size")
                    .redirectInput(tty)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (p.waitFor() == 0 && out.matches("\\d+ [1-9]\\d{0,4}"))
                return Integer.parseInt(out.substring(out.indexOf(' ') + 1));
            return 80;
        } catch (IOException e) {
            return 80;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 80;
        }
    }

    private static void startTicker() {
        if (ticker == null) {
            ticker = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "jpm-progress");
                t.setDaemon(true);
                return t;
            });
        }
        if (ticking == null) {
            ticking = ticker.scheduleAtFixedRate(() -> {
                synchronized (LOCK) {
                    drawBar();
                }
            }, 50, 100, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * A progress line for bytes, redrawn in place at the bottom of the terminal
     * ({@code  Downloading [=====>       ] 75.2/180.0 MB Temurin 21}), with other messages printed above it.
     * Nothing is drawn unless stderr is a terminal and info messages are shown, so logs and CI output stay clean;
     * nor for the first 150 milliseconds, so what is quick does not flicker.
     *
     * @param verb  what is happening, such as {@code Downloading}
     * @param label to what
     * @return the progress line, to update and close
     * @since 0.21.0
     */
    public static Progress progress(String verb, String label) {
        return start(new Progress(verb, label, true, 0));
    }

    /**
     * A progress line for a number of things, such as packages or modules, drawn like
     * {@link #progress(String, String)}: {@code    Building [=====>     ] 2/5 modules: app}.
     *
     * @param verb  what is happening, such as {@code Building}
     * @param label what is counted, such as {@code modules}, or null
     * @param total how many there are, or 0 when that is not known yet
     * @return the progress line, to {@link Progress#advance advance} and close
     * @since 0.21.0
     */
    public static Progress progress(String verb, String label, long total) {
        return start(new Progress(verb, label, false, total));
    }

    /**
     * A progress line for one thing that takes a while and has nothing to count, drawn like
     * {@link #progress(String, String)}: {@code     Cloning https://github.com/me/shop.git (12s)}.
     *
     * @param verb what is happening, such as {@code Cloning}
     * @param what to what
     * @return the progress line, to close
     * @since 0.35.0
     */
    public static Progress working(String verb, String what) {
        Progress p = new Progress(verb, what, false, 0);
        p.timed = true;
        return start(p);
    }

    /**
     * Whether a progress line is open, so that work that is a part of what it shows needs none of its own.
     *
     * @return true when there is one, drawn or about to be
     * @since 0.41.0
     */
    public static boolean progressing() {
        synchronized (LOCK) {
            return !BARS.isEmpty();
        }
    }

    /**
     * Whether progress lines are drawn: on a terminal that is not {@code dumb}, when info messages are shown and no
     * {@link #sink} takes them.
     *
     * @return true when they are
     * @since 0.35.0
     */
    public static boolean interactive() {
        return TERMINAL && !"dumb".equals(System.getenv("TERM")) && enabled(Level.INFO) && sink == null;
    }

    private static Progress start(Progress p) {
        if (!interactive()) return p;
        if (columns == 0) columns = terminalColumns(System::getenv);
        synchronized (LOCK) {
            p.draw = true;
            BARS.push(p);
            clearBar();
            startTicker();
        }
        return p;
    }

    /**
     * Hides the progress line until the result is closed, for a child process that writes to the terminal itself.
     *
     * @return what shows the progress line again when closed
     * @since 0.21.0
     */
    public static Paused pause() {
        synchronized (LOCK) {
            paused++;
            clearBar();
        }
        return new Paused();
    }

    /**
     * See {@link #pause()}.
     *
     * @since 0.21.0
     */
    public static final class Paused implements AutoCloseable {
        private boolean closed;

        private Paused() {
        }

        /**
         * Shows the progress line again, unless something else still hides it.
         */
        @Override
        public void close() {
            synchronized (LOCK) {
                if (closed) return;
                closed = true;
                paused--;
                drawBar();
            }
        }
    }

    /**
     * See {@link #progress(String, String)} and {@link #progress(String, String, long)}. Safe to use from several
     * threads at once.
     *
     * @since 0.21.0
     */
    public static final class Progress implements AutoCloseable {
        private final String verb, label;
        private final boolean bytes;
        private final long started = System.nanoTime();
        private long done, total;
        private String item;
        private boolean draw, closed, timed;

        private Progress(String verb, String label, boolean bytes, long total) {
            this.verb = verb;
            this.label = label;
            this.bytes = bytes;
            this.total = Math.max(0, total);
        }

        /**
         * Shows how far it is.
         *
         * @param done  the bytes (or things) done
         * @param total the bytes (or things) in all, or 0 or less when unknown
         * @since 0.21.0
         */
        public void update(long done, long total) {
            synchronized (LOCK) {
                this.done = done;
                this.total = Math.max(0, total);
            }
        }

        /**
         * Counts one more thing as done.
         *
         * @since 0.21.0
         */
        public void advance() {
            synchronized (LOCK) {
                done++;
            }
        }

        /**
         * Counts one more thing as done and shows it as the latest.
         *
         * @param item what was done, such as {@code com.google.guava:guava 33.4.0-jre}
         * @since 0.21.0
         */
        public void advance(String item) {
            synchronized (LOCK) {
                done++;
                this.item = item;
            }
        }

        /**
         * Shows what is being worked on now, without counting it.
         *
         * @param item what, such as a module's name, or null for nothing
         * @since 0.21.0
         */
        public void item(String item) {
            synchronized (LOCK) {
                this.item = item;
            }
        }

        /**
         * How many things (or bytes) are done.
         *
         * @return the count
         * @since 0.21.0
         */
        public long done() {
            synchronized (LOCK) {
                return done;
            }
        }

        private String text() {
            if (timed) return timed(label, (System.nanoTime() - started) / 1_000_000_000L);
            return render(label, item, done, total, bytes);
        }

        /**
         * Takes the line away, and shows the one it was drawn over, if any.
         */
        @Override
        public void close() {
            if (!draw) return;
            synchronized (LOCK) {
                if (closed) return;
                closed = true;
                boolean top = BARS.peek() == this;
                BARS.remove(this);
                if (top) {
                    clearBar();
                    drawBar();
                }
                if (BARS.isEmpty() && ticking != null) {
                    ticking.cancel(false);
                    ticking = null;
                }
            }
        }
    }

    static String timed(String what, long seconds) {
        if (seconds < 2) return what;
        return what + (seconds < 60 ? " (" + seconds + "s)" : " (" + seconds / 60 + "m " + seconds % 60 + "s)");
    }

    static String render(String label, String item, long done, long total, boolean bytes) {
        StringBuilder sb = new StringBuilder();
        if (total > 0) {
            int width = 24;
            int filled = (int) Math.min(width, Math.max(0, done) * width / total);
            sb.append('[').append("=".repeat(filled));
            if (filled < width) sb.append('>').append(" ".repeat(width - filled - 1));
            sb.append("] ").append(bytes ? megabytes(done) + "/" + megabytes(total) + " MB" : done + "/" + total);
        } else sb.append(bytes ? megabytes(done) + " MB" : done);
        if (label != null && !label.isEmpty()) sb.append(' ').append(label);
        if (item != null && !item.isEmpty()) sb.append(bytes || label == null ? " " : ": ").append(item);
        return sb.toString();
    }

    private static String megabytes(long n) {
        return String.format(Locale.ROOT, "%.1f", n / 1048576.0);
    }

    /**
     * Text in bold, when output is colored.
     *
     * @param s the text
     * @return it, bold
     * @since 0.21.0
     */
    public static String bold(String s) {
        return c("1", s);
    }

    /**
     * Text dimmed, when output is colored.
     *
     * @param s the text
     * @return it, dimmed
     * @since 0.21.0
     */
    public static String dim(String s) {
        return c("2", s);
    }

    private static String c(String code, String s) {
        return color ? "\u001b[" + code + "m" + s + "\u001b[0m" : s;
    }
}
