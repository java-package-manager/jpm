package dev.jpm.util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * How child processes (scripts, hooks, extensions) call back into this jpm.
 */
public final class Self {
    /**
     * The other names jpm's binary is installed under, as links or copies, with the command each one runs.
     */
    public static final Map<String, String> PROGRAMS = Map.of("jvm", "jvm", "jpmx", "x");

    private Self() {
    }

    /**
     * The jpm to run: {@code JPM_EXE} when a launcher set it (the jar build runs as {@code java -jar}, which
     * cannot be called back by itself), else this native binary, else {@code jpm} from {@code PATH}.
     */
    public static String exe() {
        String fromLauncher = System.getenv("JPM_EXE");
        if (fromLauncher != null && !fromLauncher.isBlank()) return fromLauncher;
        String cmd = ProcessHandle.current().info().command().orElse(null);
        if (cmd != null) {
            String n = Path.of(cmd).getFileName().toString().toLowerCase();
            if (!n.equals("java") && !n.equals("java.exe")) return jpmBeside(Path.of(cmd)).toString();
        }
        return "jpm";
    }

    /**
     * The {@code jpm} next to {@code binary} when that is a copy of it under another name ({@link #PROGRAMS}), which
     * would take a command as its own argument; else {@code binary}.
     */
    static Path jpmBeside(Path binary) {
        String name = binary.getFileName().toString().toLowerCase(Locale.ROOT);
        String suffix = name.endsWith(".exe") ? ".exe" : "";
        if (!PROGRAMS.containsKey(name.substring(0, name.length() - suffix.length()))) return binary;
        Path jpm = binary.resolveSibling("jpm" + suffix);
        return Files.isRegularFile(jpm) ? jpm : binary;
    }
}
