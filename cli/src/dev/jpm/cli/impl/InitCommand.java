package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

final class InitCommand extends Command {
    InitCommand(Path cwd) {
        super(cwd);
    }

    @Override
    String name() {
        return "init";
    }

    @Override
    List<Usage> usages() {
        return List.of(new Usage(
                Group.PROJECT,
                "init [name]",
                "Create a project in a new folder <name>, or in the current folder (--license <id> also writes "
                        + "LICENSE)",
                "Create a project in a new folder `<name>` (a path like `apps/hello` creates the folders, and the "
                        + "project is named after the last), or without a name in the current folder, named after it; "
                        + "`--license <SPDX id>` sets its license and writes `LICENSE` (as `jpm license` does)"
        ));
    }

    @Override
    List<String> flags() {
        return List.of("--license", "--author");
    }

    @Override
    List<String> valueOptions() {
        return List.of("--license", "--author");
    }

    @Override
    Completer.Values completeOption(String option) {
        return option.equals("--license") ? Completer.licenses() : Completer.Values.NONE;
    }

    @Override
    Completer.Values completeArgument(List<String> positional, String current) {
        return Completer.Values.NONE;
    }

    @Override
    int run(List<String> args) {
        String license = option(args, "--license");
        String author = option(args, "--author");
        noMoreFlags(args);
        if (license != null) LicenseCommand.validate(license);
        String folder = args.isEmpty() ? null : args.getFirst().replace('\\', '/').replaceAll("/+$", "");
        Path dir = folder == null || folder.isEmpty() ? cwd : cwd.resolve(folder).normalize();
        if (dir.equals(cwd)) folder = null;
        if (folder == null) {
            if (Files.exists(cwd.resolve(Manifest.FILE)))
                throw new JpmException(Manifest.FILE + " already exists here");
        } else {
            checkNewFolder(dir, folder);
        }
        Path named = dir.getFileName();
        String name = named == null ? "app" : named.toString();
        name = name.replaceAll("[^A-Za-z0-9._-]", "-").replaceAll("^[^A-Za-z0-9]+", "");
        if (name.isEmpty()) name = "app";
        String pkg = name.toLowerCase().replaceAll("[^a-z0-9]", "");
        if (pkg.isEmpty() || !Character.isLetter(pkg.charAt(0))) pkg = "app" + pkg;
        int major = 21;
        try {
            Jdk found = Toolchain.find(JavaSpec.any());
            major = found == null ? 21 : found.major();
        } catch (JpmException ignored) {
        }
        String manifest =
                """
                        {
                          "$schema": "%s",
                          "name": "%s",
                          "version": "0.1.0",
                          %s%s"main": "%s.App",
                          "runtime": {},
                          "test": {}
                        }
                        """.formatted(
                        Manifest.SCHEMA_URL,
                        name,
                        license == null ? "" : "\"license\": " + Jsonc.quote(license) + ",\n  ",
                        "\"java\": \"" + major + "\",\n  ",
                        pkg
                );
        Fs.write(dir.resolve(Manifest.FILE), manifest);
        Path app = dir.resolve("src").resolve(pkg).resolve("App.java");
        if (!Files.exists(app)) {
            Fs.write(
                    app,
                    """
                            package %s;

                            public class App {
                                public static String greeting() {
                                    return "Hello from %s!";
                                }

                                public static void main(String[] args) {
                                    System.out.println(greeting());
                                }
                            }
                            """.formatted(
                            pkg,
                            name
                    )
            );
        }
        Path test = dir.resolve("test").resolve(pkg).resolve("AppTest.java");
        if (!Files.exists(test)) {
            Fs.write(
                    test,
                    """
                            package %s;

                            import static org.junit.jupiter.api.Assertions.assertEquals;

                            import org.junit.jupiter.api.Test;

                            class AppTest {
                                @Test
                                void greets() {
                                    assertEquals("Hello from %s!", App.greeting());
                                }
                            }
                            """.formatted(
                            pkg,
                            name
                    )
            );
        }
        if (license != null) LicenseCommand.set(dir, dir.resolve(Manifest.FILE), license, author, false);
        ignoreJpmFolders(dir);
        Log.step(
                "Created",
                Manifest.FILE + ", src/" + pkg + "/App.java and test/" + pkg
                        + "/AppTest.java" + (folder == null ? "" : " in " + folder + "/")
        );
        Log.info(
                folder == null
                        ? "Next: `jpm start` to run it, `jpm test` to test it."
                        : "Next: `cd " + folder + "`, then `jpm start` to run it, `jpm test` to test it."
        );
        return 0;
    }

    private static void checkNewFolder(Path dir, String folder) {
        if (Files.exists(dir.resolve(Manifest.FILE)))
            throw new JpmException(folder + "/" + Manifest.FILE + " already exists")
                    .withHint("`cd " + folder + "` to work on that project");
        if (Files.exists(dir) && !Files.isDirectory(dir))
            throw new JpmException(folder + " already exists and is not a folder");
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> entries = Files.list(dir)) {
            if (entries.findAny().isPresent())
                throw new JpmException("The folder " + folder + " already exists and is not empty").withHint(
                        "pick another name, or run `jpm init` inside " + folder + " to create the project there"
                );
        } catch (IOException e) {
            throw JpmException.io("Could not read " + folder, e);
        }
    }

    static final List<String> IGNORED = List.of(".cache/", "dist/", ".env.local");

    static List<String> ignoreJpmFolders(Path dir) {
        Path gi = dir.resolve(".gitignore");
        String text = Files.exists(gi) ? Fs.read(gi) : "";
        Set<String> have = new HashSet<>();
        for (String l : text.split("\\R")) have.add(l.strip());
        List<String> missing = new ArrayList<>();
        for (String e : IGNORED) {
            String bare = e.endsWith("/") ? e.substring(0, e.length() - 1) : e;
            if (!have.contains(e) && !have.contains(bare) && !have.contains("/" + e) && !have.contains("/" + bare))
                missing.add(e);
        }
        if (missing.isEmpty()) return missing;
        StringBuilder sb = new StringBuilder(text);
        if (!text.isEmpty() && !text.endsWith("\n")) sb.append('\n');
        if (!text.isEmpty()) sb.append("\n# jpm\n");
        for (String e : missing) sb.append(e).append('\n');
        Fs.write(gi, sb.toString());
        return missing;
    }
}
