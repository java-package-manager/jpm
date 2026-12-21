package dev.jpm.cli;

import dev.jpm.api.log.Log;
import dev.jpm.cli.impl.Commands;
import dev.jpm.cli.impl.Completer;
import dev.jpm.cli.impl.PinnedJpm;
import dev.jpm.cli.impl.Shims;
import dev.jpm.cli.impl.Upgrade;
import dev.jpm.util.JpmException;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * {@code jpm} — the Java package manager and build tool.
 */
public final class Main {
    /**
     * From project.jsonc, through jpm's own build-time defines.
     */
    public static final String VERSION = dev.jpm.BuildConfig.VERSION;

    private Main() {
    }


    /**
     * Runs jpm, or a shim when started as {@code java}, {@code javac} and so on, and exits with the command's code.
     */
    public static void main(String[] argv) {
        int code;
        try {
            code = run(new ArrayList<>(Arrays.asList(argv)));
        } catch (JpmException e) {
            report(e);
            Log.stackTrace(e.getCause());
            code = e.exitCode();
        } catch (UncheckedIOException e) {
            report(JpmException.io("A file or network operation failed", e.getCause()));
            Log.stackTrace(e);
            code = 70;
        } catch (RuntimeException e) {
            unexpected(e);
            code = 70;
        } catch (OutOfMemoryError e) {
            report(new JpmException("jpm ran out of memory", e).withHint("JAVA_TOOL_OPTIONS=-Xmx2g gives it more, when it runs on a JVM"));
            Log.stackTrace(e);
            code = 1;
        } catch (Error e) {
            unexpected(e);
            code = 1;
        }
        Log.flush();
        System.exit(code);
    }

    /**
     * Prints a failure: what went wrong, where, and what to do next, all of it with {@code --quiet} too.
     */
    public static void report(JpmException e) {
        Log.error(e.getMessage(), e.file(), e.line());
        if (e.location() != null) Log.tool("  --> " + e.location());
        if (e.hint() != null) Log.tool("  hint: " + e.hint());
    }

    private static void unexpected(Throwable e) {
        Log.error("unexpected failure: " + e);
        Log.stackTrace(e);
        Log.tool("  hint: this is a bug in jpm " + VERSION + "; report it with the command and "
                + (Log.verbose() ? "the stack trace above" : "what it prints with -v") + ": " + ISSUES);
    }

    private static final String ISSUES = "https://github.com/java-package-manager/jpm/issues";

    /**
     * True when started as {@code jvm}: a link or copy of the binary.
     */
    static boolean invokedAsJvm() {
        return isJvmName(invokedName());
    }

    static boolean isJvmName(String path) {
        if (path == null || path.isEmpty()) return false;
        String name = path.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).toLowerCase();
        return name.equals("jvm") || name.equals("jvm.exe");
    }

    /**
     * The name the program was started under. On Linux the executable path resolves symlinks (a `jvm`
     * symlink would read as `jpm`), so argv[0] is taken from /proc/self/cmdline instead.
     */
    static String invokedName() {
        try {
            java.nio.file.Path cmdline = java.nio.file.Path.of("/proc/self/cmdline");
            if (java.nio.file.Files.isReadable(cmdline)) {
                byte[] b = java.nio.file.Files.readAllBytes(cmdline);
                int end = 0;
                while (end < b.length && b[end] != 0) end++;
                if (end > 0) return new String(b, 0, end, java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (java.io.IOException | RuntimeException ignored) {
        }
        try {
            return ProcessHandle.current().info().command().orElse("");
        } catch (RuntimeException e) {
            return "";
        }
    }

    /**
     * Applies the output options anywhere in {@code args} and removes them: {@code -v}/{@code --verbose}
     * (twice, or {@code -vv}, for trace messages), {@code -q}/{@code --quiet} (only before the command, where
     * {@code global} is true) and {@code --color=WHEN}.
     */
    static void logOptions(List<String> args, boolean global) {
        for (int i = 0; i < args.size(); ) {
            if (args.get(i).equals("--")) return;
            if (!logOption(args, i, global)) i++;
        }
    }

    private static boolean logOption(List<String> args, int i, boolean global) {
        String a = args.get(i);
        switch (a) {
            case "-v", "--verbose" -> Log.configure(Log.verbose() ? Log.Level.TRACE : Log.Level.DEBUG, colorFlag);
            case "-vv" -> Log.configure(Log.Level.TRACE, colorFlag);
            case "--quiet" -> Log.configure(Log.Level.WARN, colorFlag);
            case "-q" -> {
                if (!global) return false;
                Log.configure(Log.Level.WARN, colorFlag);
            }
            default -> {
                String when;
                if (a.startsWith("--color=")) when = a.substring(8);
                else if (a.equals("--color") && i + 1 < args.size() && Log.Color.parse(args.get(i + 1)) != null) {
                    when = args.remove(i + 1);
                } else return false;
                Log.Color c = Log.Color.parse(when);
                if (c == null) throw new JpmException("--color takes auto, always or never, not \"" + when + "\"", 2);
                colorFlag = c;
                Log.configure(null, c);
            }
        }
        args.remove(i);
        return true;
    }

    private static Log.Color colorFlag;

    static int run(List<String> args) {
        List<String> argv = List.copyOf(args);
        String as = System.getenv("JPM_AS");
        if (as != null && as.startsWith("shim:")) return Shims.run(as.substring(5), args);
        boolean nativeImage = System.getProperty("org.graalvm.nativeimage.imagecode") != null;
        String invoked = invokedName();
        if (nativeImage && Shims.isTool(invoked)) return Shims.run(invoked, args);
        if (!args.isEmpty() && args.getFirst().equals(Completer.COMMAND)) {
            return Completer.run(Path.of("").toAbsolutePath(), new ArrayList<>(args.subList(1, args.size())));
        }
        if (invokedAsJvm()) {
            logOptions(args, false);
            return Commands.run(Path.of("").toAbsolutePath(), "jvm", args);
        }
        while (!args.isEmpty() && args.getFirst().startsWith("-")) {
            String a = args.getFirst();
            if (a.equals("--offline")) {
                System.setProperty("jpm.offline", "true");
                args.removeFirst();
            } else if (a.equals("-h") || a.equals("--help")) {
                Log.print(Commands.help());
                return 0;
            } else if (a.equals("--version")) return Upgrade.version();
            else if (!logOption(args, 0, true)) break;
        }
        logOptions(args, false);
        if (args.isEmpty()) {
            Log.print(Commands.help());
            return 0;
        }
        String cmd = args.removeFirst();
        Path cwd = Path.of("").toAbsolutePath();
        Integer pinned = PinnedJpm.delegate(cwd, cmd, args, argv);
        if (pinned != null) return pinned;
        return Commands.run(cwd, cmd, args);
    }
}
