package dev.jpm.resolve;

import dev.jpm.Manifest;
import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Extensions declared in the root manifest are resolved on their own and pinned in project.lock's "extensions" section.
 */
class ProjectExtensionsTest {
    private static String dep(String a, String v) {
        return "<dependency><groupId>g</groupId><artifactId>" + a + "</artifactId><version>" + v
                + "</version></dependency>";
    }

    private Path project(Path dir, String extensions) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        Path repo = dir.resolve("repo");
        TestRepo r = new TestRepo(repo);
        r.artifact("g:annotations:1.0").publish();
        r.artifact("g:annotations:2.0").publish();
        r.artifact("g:lib:1.0").dependenciesXml(dep("annotations", "1.0")).publish();
        r.artifact("g:jpm-tool:1.0").dependenciesXml(dep("annotations", "2.0")).publish();
        r.artifact("g:jpm-tool:1.1").dependenciesXml(dep("annotations", "2.0")).publish();
        Path p = dir.resolve("p");
        Fs.write(
                p.resolve("project.jsonc"),
                "{ \"name\": \"p\", \"version\": \"1.0.0\", \"repositories\": [\"" + repo.toUri() + "\"],"
                        + " \"runtime\": { \"g:lib\": \"1.0\" }, \"extensions\": " + extensions + " }"
        );
        return p;
    }

    @Test
    void anExtensionIsResolvedOnItsOwnAndLocked(@TempDir Path dir) {
        Path p = project(dir, "{ \"g:jpm-tool\": \"1.0\" }");
        Project project = Project.load(p);
        assertEquals("tool", project.root.declaredExtensions.getFirst().name());
        Graph g = Install.run(project, new MavenRepo(project.root.repositories), Install.Options.normal());
        assertEquals("1.0", g.get("g:annotations").version, "the project keeps its own versions");
        assertNull(g.get("g:jpm-tool"));
        Graph tool = g.extensions.get("tool");
        assertNotNull(tool);
        assertEquals("1.0", tool.get("g:jpm-tool").version);
        assertEquals("2.0", tool.get("g:annotations").version);
        Lockfile lock = Lockfile.read(project.lockFile());
        assertEquals("1.0", lock.graph.extensions.get("tool").get("g:jpm-tool").version);
        assertTrue(
                Fs.read(project.lockFile()).contains("\"extensions\": {\n    \"tool\": { \"packages\": {"),
                Fs.read(project.lockFile())
        );
        Graph again = Install.run(
                Project.load(p),
                new MavenRepo(project.root.repositories),
                new Install.Options(true, false, Set.of(), true)
        );
        assertEquals(
                "1.0",
                again.extensions.get("tool").get("g:jpm-tool").version,
                "--frozen accepts the locked extension"
        );
    }

    @Test
    void changingAnExtensionsVersionMakesTheLockStale(@TempDir Path dir) {
        Path p = project(dir, "{ \"g:jpm-tool\": \"1.0\" }");
        Project project = Project.load(p);
        Install.run(project, new MavenRepo(project.root.repositories), Install.Options.normal());
        Fs.write(
                p.resolve("project.jsonc"),
                Fs.read(p.resolve("project.jsonc")).replace("\"g:jpm-tool\": \"1.0\"", "\"g:jpm-tool\": \"1.1\"")
        );
        Project changed = Project.load(p);
        MavenRepo repo = new MavenRepo(changed.root.repositories);
        assertThrows(
                JpmException.class,
                () -> Install.run(changed, repo, new Install.Options(true, false, Set.of(), true))
        );
        assertEquals(
                "1.1",
                Install.run(changed, repo, Install.Options.normal()).extensions.get("tool").get("g:jpm-tool").version
        );
    }

    @Test
    void removingTheDeclarationDropsItsSection(@TempDir Path dir) {
        Path p = project(dir, "{ \"g:jpm-tool\": \"1.0\" }");
        Project project = Project.load(p);
        Install.run(project, new MavenRepo(project.root.repositories), Install.Options.normal());
        Fs.write(
                p.resolve("project.jsonc"),
                Fs.read(p.resolve("project.jsonc")).replace("\"g:jpm-tool\": \"1.0\"", "")
        );
        Project without = Project.load(p);
        Install.run(without, new MavenRepo(without.root.repositories), Install.Options.normal());
        assertFalse(Fs.read(project.lockFile()).contains("extensions"));
    }

    @Test
    void declarationsAreChecked(@TempDir Path dir) {
        JpmException version =
                assertThrows(JpmException.class, () -> Manifest.load(project(dir, "{ \"g:jpm-tool\": { \"v\": 1 } }")));
        assertTrue(version.getMessage().contains("needs a version"), version.getMessage());
        JpmException settings =
                assertThrows(JpmException.class, () -> Manifest.load(project(dir, "{ \"tool\": \"1.0\" }")));
        assertTrue(settings.getMessage().contains("\"tool\" in extensions is not an extension"), settings.getMessage());
        JpmException twice = assertThrows(
                JpmException.class,
                () -> Manifest.load(project(dir, "{ \"g:jpm-tool\": \"1\", \"h:tool\": \"1\" }"))
        );
        assertTrue(twice.getMessage().contains("would both be locked as tool"), twice.getMessage());
        JpmException workspace =
                assertThrows(JpmException.class, () -> Manifest.load(project(dir, "{ \"workspace:a\": \"*\" }")));
        assertTrue(workspace.getMessage().contains("cannot be an extension"), workspace.getMessage());
    }

    @Test
    void onlyTheRootDeclaresExtensions(@TempDir Path dir) {
        Path ws = dir.resolve("ws");
        Fs.write(ws.resolve("project.jsonc"), "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"workspace\": [\"a\"] }");
        Fs.write(ws.resolve("a/project.jsonc"), "{ \"name\": \"a\", \"extensions\": { \"g:jpm-tool\": \"1.0\" } }");
        JpmException e = assertThrows(JpmException.class, () -> Project.load(ws));
        assertTrue(e.getMessage().contains("declare extensions in the workspace root"), e.getMessage());
    }

    @Test
    void theManifestMakesAProjectAnExtension(@TempDir Path dir) {
        Fs.write(
                dir.resolve("e/project.jsonc"),
                "{ \"name\": \"x\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/x\" } }"
        );
        Manifest m = Manifest.load(dir.resolve("e"));
        assertTrue(m.isExtension);
        assertEquals("me/x", m.extension.id());
        assertEquals("x", m.extension.shortName());
        Fs.write(dir.resolve("f/project.jsonc"), "{ \"name\": \"x\", \"version\": \"1.0.0\", \"extension\": true }");
        assertThrows(JpmException.class, () -> Manifest.load(dir.resolve("f")));
    }

    @Test
    void theScopeOfAnExtension(@TempDir Path dir) {
        for (Manifest.ExtensionScope scope : Manifest.ExtensionScope.values()) {
            Fs.write(
                    dir.resolve("s/project.jsonc"),
                    "{ \"name\": \"x\", \"extension\": { \"id\": \"me/x\", \"scope\": \""
                            + scope.name().toLowerCase(Locale.ROOT) + "\" } }"
            );
            assertEquals(scope, Manifest.load(dir.resolve("s")).extension.scope());
        }
        Fs.write(dir.resolve("s/project.jsonc"), "{ \"name\": \"x\", \"extension\": { \"id\": \"me/x\" } }");
        assertEquals(Manifest.ExtensionScope.ANY, Manifest.load(dir.resolve("s")).extension.scope());
        String wrong = error(dir, "{ \"id\": \"me/x\", \"scope\": \"PROJECT\" }");
        assertTrue(wrong.contains("extension.scope must be \"project\"") && wrong.contains("not \"PROJECT\""), wrong);
    }

    private static JpmException descriptorError(Path dir, String descriptor) {
        Fs.write(
                dir.resolve("d/project.jsonc"),
                "{ \"name\": \"lint\", \"version\": \"1.0.0\",\n\"extension\": " + descriptor + " }"
        );
        return assertThrows(JpmException.class, () -> Manifest.load(dir.resolve("d")));
    }

    private static String error(Path dir, String descriptor) {
        return descriptorError(dir, descriptor).getMessage();
    }

    @Test
    void readsTheManifest(@TempDir Path dir) {
        Fs.write(dir.resolve("e/project.jsonc"), """
                { "name": "lint", "version": "1.0.0", "extension": {
                  "id": "me/lint",
                  "description": "Lints",
                  "native": true,
                  "commands": {
                    "lint": {
                      "run": ["java:lint.Main"],
                      "requires": ["build --bundle"],
                      "aliases": ["verify"],
                      "parallel": true,
                      "breaks": ["you/verify"],
                      "arguments": [{ "name": "path", "argument": "file", "repeatable": true }],
                      "options": { "--module": { "argument": "module", "repeatable": true, "breaks": ["them/x"], "short": "-m" }, "--fix": {} }
                    },
                    "lint report": { "run": ["bin/lint-{os}-{arch}", "report"] }
                  },
                  "after": { "test": ["java:lint.After"], "build:release": ["lint"] },
                  "resolve": ["java:lint.Resolve"],
                  "checks": { "style": {}, "own": { "description": "Own", "run": ["lint", "--own"] } }
                } }
                """);
        Manifest.ExtensionDescriptor d = Manifest.load(dir.resolve("e")).extension;
        assertEquals("me/lint", d.id());
        assertEquals("Lints", d.description());
        Manifest.ExtensionCommand lint = d.command("lint");
        assertEquals(List.of("java:lint.Main"), lint.run());
        assertEquals(List.of("build --bundle"), lint.requires());
        assertEquals(List.of("verify"), lint.aliases());
        assertTrue(lint.parallel());
        assertEquals(List.of("you/verify"), lint.breaks());
        assertEquals(new Manifest.ExtensionArgument("path", "file", null, true, false), lint.arguments().getFirst());
        assertEquals(
                new Manifest.ExtensionOption("--module", "module", true, null, List.of("them/x"), "-m"),
                lint.option("--module")
        );
        assertEquals(new Manifest.ExtensionOption("--fix", null, false, null, List.of(), null), lint.option("--fix"));
        assertEquals(List.of("bin/lint-{os}-{arch}", "report"), d.command("lint report").run());
        assertEquals(List.of("test", "build:release"), List.copyOf(d.after().keySet()));
        assertEquals(List.of("java:lint.Resolve"), d.resolve());
        assertEquals(
                List.of("java:lint.Main", "check", "style"),
                d.checks().getFirst().run(),
                "a check runs the first command by default"
        );
        assertEquals(List.of("lint", "--own"), d.checks().get(1).run());
        assertTrue(d.nativeImage());
        assertEquals(
                List.of("lint.Main", "lint.After", "lint.Resolve"),
                d.javaMains(),
                "every distinct java: class of its commands, checks, after and resolve"
        );
        Fs.write(
                dir.resolve("f/project.jsonc"),
                "{ \"name\": \"x\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/x\" } }"
        );
        assertFalse(Manifest.load(dir.resolve("f")).extension.nativeImage(), "native is false unless declared");
    }

    @Test
    void readsTheSettings(@TempDir Path dir) {
        Fs.write(
                dir.resolve("e/project.jsonc"),
                "{ \"name\": \"lint\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/lint\","
                        + " \"settings\": { \"file\": \"lint.jsonc\", \"schema\": \"./schema//lint.schema.json\" } } "
                        + "}"
        );
        Manifest.ExtensionSettings s = Manifest.load(dir.resolve("e")).extension.settings();
        assertEquals(
                new Manifest.ExtensionSettings("lint.jsonc", "schema/lint.schema.json", false),
                s,
                "the path is normalized"
        );
        assertFalse(s.schemaIsUrl());
        assertEquals(
                List.of(),
                Manifest.load(dir.resolve("e")).extension.checks(),
                "settings without a check are a warning on install, not a manifest error"
        );
        Fs.write(
                dir.resolve("e/project.jsonc"),
                "{ \"name\": \"lint\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/lint\","
                        + " \"settings\": { \"file\": \".lint.jsonc\", \"schema\": "
                        + "\"https://example.com/lint.schema.json\" } } }"
        );
        s = Manifest.load(dir.resolve("e")).extension.settings();
        assertEquals(new Manifest.ExtensionSettings(".lint.jsonc", "https://example.com/lint.schema.json", false), s);
        assertTrue(s.schemaIsUrl());
        Fs.write(
                dir.resolve("e/project.jsonc"),
                "{ \"name\": \"lint\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/lint\","
                        + " \"settings\": { \"file\": \"lint.jsonc\", \"schema\": \"lint.schema.json\", "
                        + "\"affectsBuild\": true } } }"
        );
        assertTrue(Manifest.load(dir.resolve("e")).extension.settings().affectsBuild());
        Fs.write(
                dir.resolve("f/project.jsonc"),
                "{ \"name\": \"x\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/x\" } }"
        );
        assertNull(Manifest.load(dir.resolve("f")).extension.settings(), "settings are optional");
    }

    @Test
    void checksTheSettings(@TempDir Path dir) {
        String ext = "{ \"id\": \"me/lint\", \"settings\": ";
        JpmException notObject = descriptorError(dir, ext + "\"lint.jsonc\" }");
        assertTrue(notObject.getMessage().contains("extension.settings must be an object"), notObject.getMessage());
        assertEquals(dir.resolve("d/project.jsonc") + ":2", notObject.location());
        assertTrue(error(dir, ext + "{ \"schema\": \"s.json\" } }").contains("extension.settings needs a \"file\""));
        assertTrue(
                error(dir, ext + "{ \"file\": \"lint.jsonc\" } }").contains("extension.settings needs a \"schema\"")
        );
        assertTrue(error(dir, ext + "{ \"file\": \"lint.jsonc\", \"schema\": \"s.json\", \"files\": [] } }")
                .contains("unknown field \"files\" in extension.settings"));
        assertTrue(
                error(dir, ext + "{ \"file\": \"lint.jsonc\", \"schema\": \"s.json\", \"affectsBuild\": 1 } }")
                        .contains("affectsBuild must be true or false")
        );
        for (String file : List.of("config/lint.jsonc", "config\\\\lint.jsonc", "..", "", "lint jsonc", "1")) {
            String value = file.equals("1") ? "1" : "\"" + file + "\"";
            assertTrue(
                    error(dir, ext + "{ \"file\": " + value + ", \"schema\": \"s.json\" } }")
                            .contains("extension.settings.file must be a file name"),
                    file
            );
        }
        assertTrue(error(dir, ext + "{ \"file\": \"project.jsonc\", \"schema\": \"s.json\" } }")
                .contains("which is jpm's own"));
        for (String schema : List.of(
                "../s.json",
                "schema/../../s.json",
                "/etc/s.json",
                "C:/s.json",
                "schema\\\\s.json",
                "",
                "./"
        )) {
            String m = error(dir, ext + "{ \"file\": \"lint.jsonc\", \"schema\": \"" + schema + "\" } }");
            assertTrue(m.contains("extension.settings.schema"), schema + ": " + m);
        }
        assertTrue(error(dir, ext + "{ \"file\": \"lint.jsonc\", \"schema\": \"../s.json\" } }")
                .contains("must stay inside the extension"));
        assertTrue(
                error(dir, ext + "{ \"file\": \"lint.jsonc\", \"schema\": \"http://example.com/s.json\" } }")
                        .contains("a path in the extension or an https:// URL")
        );
        assertTrue(error(dir, ext + "{ \"file\": \"lint.jsonc\", \"schema\": \"https:///s.json\" } }")
                .contains("is not a valid URL"));
    }

    @Test
    void checksTheManifest(@TempDir Path dir) {
        JpmException noId = descriptorError(dir, "{ \"commands\": {} }");
        assertTrue(noId.getMessage().contains("needs an \"id\""), noId.getMessage());
        assertEquals(dir.resolve("d/project.jsonc") + ":2", noId.location());
        assertTrue(error(dir, "{ \"id\": \"lint\" }").contains("extension.id must be \"<owner>/<name>\""));
        String cmd = "{ \"id\": \"me/lint\", \"commands\": { ";
        assertTrue(error(dir, cmd + "\"lint\": {} } }").contains("needs a \"run\""));
        assertTrue(error(dir, cmd + "\"Lint\": { \"run\": [\"x\"] } } }").contains("must be lowercase"));
        assertTrue(error(dir, cmd + "\"lint\": { \"run\": [] } } }").contains("must be a list of strings"));
        assertTrue(error(dir, cmd + "\"lint\": { \"run\": [\"java:not a class\"] } } }")
                .contains("java: takes a fully qualified class name"));
        assertTrue(error(dir, cmd + "\"lint\": { \"run\": [\"x\"], \"options\": { \"fix\": {} } } } }")
                .contains("must start with -"));
        assertTrue(error(dir, cmd + "\"lint\": { \"run\": [\"x\"], \"options\": { \"--parallel\": {} } } } }")
                .contains("is jpm's own"));
        assertTrue(
                error(dir, cmd + "\"lint\": { \"run\": [\"x\"], \"options\": { \"--x\": { \"value\": 1 } } } } }")
                        .contains("unknown field \"value\" in the option --x")
        );
        String opts = cmd + "\"lint\": { \"run\": [\"x\"], \"options\": { ";
        assertTrue(error(dir, opts + "\"--message\": { \"short\": \"-mm\" } } } } }")
                .contains("short must be - and one letter or digit"));
        assertTrue(error(dir, opts + "\"--message\": { \"short\": \"m\" } } } } }")
                .contains("short must be - and one letter or digit"));
        assertTrue(error(dir, opts + "\"--message\": { \"short\": \"--m\" } } } } }")
                .contains("short must be - and one letter or digit"));
        assertTrue(error(dir, opts + "\"--message\": { \"short\": 1 } } } } }")
                .contains("short must be - and one letter or digit"));
        assertTrue(error(dir, opts + "\"--hint\": { \"short\": \"-h\" } } } } }")
                .contains("cannot have the short form -h, which is jpm's help"));
        assertTrue(error(dir, opts + "\"-x\": { \"short\": \"-y\" } } } } }")
                .contains("only a --long option has a \"short\""));
        assertTrue(
                error(dir, opts + "\"--message\": { \"short\": \"-m\" }, \"--module\": { \"short\": \"-m\" } } } } }")
                        .contains("the option --module has the short form -m, which --message has already")
        );
        assertTrue(error(dir, opts + "\"-m\": {}, \"--module\": { \"short\": \"-m\" } } } } }")
                .contains("the option --module has the short form -m, which -m has already"));
        assertTrue(error(dir, opts + "\"--module\": { \"short\": \"-m\" }, \"-m\": {} } } } }")
                .contains("the option -m is the short form of --module already"));
        assertTrue(error(dir, cmd + "\"lint\": { \"run\": [\"x\"], \"breaks\": [\"nobody\"] } } }")
                .contains("breaks takes extension ids"));
        assertTrue(
                error(
                        dir,
                        cmd + "\"lint\": { \"run\": [\"x\"], \"arguments\": [{ \"name\": \"a\", \"repeatable\": "
                                + "true }, { \"name\": \"b\" }] } } }"
                )
                        .contains("only the last argument can repeat")
        );
        assertTrue(
                error(
                        dir,
                        cmd + "\"lint\": { \"run\": [\"x\"], \"arguments\": [{ \"name\": \"a\" }, { \"name\": "
                                + "\"b\", \"required\": true }] } } }"
                )
                        .contains("is required but follows an optional one")
        );
        assertTrue(
                error(
                        dir,
                        cmd + "\"lint\": { \"run\": [\"x\"] }, \"check\": { \"run\": [\"x\"], \"aliases\": "
                                + "[\"lint\"] } } }"
                )
                        .contains("is also an alias")
        );
        assertTrue(error(dir, "{ \"id\": \"me/lint\", \"after\": { \"deploy\": [\"x\"] } }")
                .contains("extension.after takes a built-in command"));
        assertTrue(
                error(dir, "{ \"id\": \"me/lint\", \"checks\": { \"Style\": {} } }").contains("a check id is lowercase")
        );
        assertTrue(error(dir, "{ \"id\": \"me/lint\", \"checks\": { \"style\": {} } }").contains("needs a \"run\""));
        assertTrue(error(dir, "{ \"id\": \"me/lint\", \"command\": {} }")
                .contains("unknown field \"command\" in extension"));
        assertTrue(error(dir, "{ \"id\": \"me/lint\", \"description\": 1 }").contains("description must be a string"));
        assertTrue(error(dir, "{ \"id\": \"me/lint\", \"native\": \"yes\" }").contains("native must be true or false"));
    }

    @Test
    void updatingTheExtensionsLeavesTheDependenciesAsLocked(@TempDir Path dir) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        Path repo = dir.resolve("repo");
        TestRepo r = new TestRepo(repo);
        r.artifact("g:lib:1.0").publish();
        r.artifact("g:jpm-tool:1.0").publish();
        Path p = dir.resolve("p");
        Fs.write(
                p.resolve("project.jsonc"),
                "{ \"name\": \"p\", \"version\": \"1.0.0\", \"repositories\": [\"" + repo.toUri() + "\"],"
                        + " \"runtime\": { \"g:lib\": \"[1.0,2.0)\" }, \"extensions\": { \"g:jpm-tool\": \"[1.0,2.0)\" "
                        + "} }"
        );
        Project project = Project.load(p);
        MavenRepo mr = new MavenRepo(project.root.repositories);
        Install.run(project, mr, Install.Options.normal());
        r.artifact("g:lib:1.1").publish();
        r.artifact("g:jpm-tool:1.1").publish();
        MavenRepo fresh = new MavenRepo(project.root.repositories);
        fresh.setRefreshMetadata(true);
        Graph g = Install.run(project, fresh, new Install.Options(false, false, Set.of(), true, true));
        assertEquals("1.1", g.extensions.get("tool").get("g:jpm-tool").version);
        assertEquals("1.0", g.get("g:lib").version, "the project's own packages stay as locked");
    }

    @Test
    void refusesSettingsInExtensions(@TempDir Path dir) {
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"app\",\n  \"extensions\": { \"g:jpm-tool\": \"1.0\",\n"
                        + "    \"tool\": { \"strict\": true } } }"
        );
        JpmException e = assertThrows(JpmException.class, () -> Project.load(dir));
        assertEquals(dir.resolve("project.jsonc") + ":3", e.location());
        assertTrue(e.getMessage().contains("\"tool\" in extensions is not an extension"), e.getMessage());
        assertTrue(e.getMessage().contains("reads its settings from its own files"), e.getMessage());
    }
}
