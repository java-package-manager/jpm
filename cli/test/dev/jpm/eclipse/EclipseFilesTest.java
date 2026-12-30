package dev.jpm.eclipse;

import dev.jpm.api.model.Folders;
import dev.jpm.api.model.Jdk;
import dev.jpm.api.model.Module;
import dev.jpm.api.model.ModuleSplit;
import dev.jpm.api.model.Package;
import dev.jpm.api.model.Project;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EclipseFilesTest {
    private static final String JDT = ".settings/org.eclipse.jdt.core.prefs";

    @TempDir
    Path tmp;

    private Path dir() {
        return tmp.toAbsolutePath().normalize().resolve("app");
    }

    private Module module(int release, List<Path> sources, List<Package> packages, ModuleSplit split, String... args) {
        Folders folders = new Folders(
                sources,
                List.of(dir().resolve("src/assets")),
                List.of(dir().resolve("test")),
                List.of(),
                List.of(),
                List.of()
        );
        return module(folders, release, packages, split, args);
    }

    private Module module(Folders folders, int release, List<Package> packages, ModuleSplit split, String... args) {
        return new Module(
                "a<pp",
                null,
                "1",
                null,
                null,
                null,
                dir(),
                "app",
                "public",
                "jar",
                "flat",
                Map.of(),
                folders,
                dir().resolve("app.jar"),
                new Jdk(null, null, release, null),
                List.of(),
                packages,
                List.of(),
                List.of(),
                split,
                List.of(args)
        );
    }

    private Module module(Package... packages) {
        return module(21, List.of(dir().resolve("src")), List.of(packages), null);
    }

    private static Package library(String jar, String scope) {
        return new Package("g:a", "maven", "1", null, scope, null, List.of(Path.of(jar)), null, null, List.of());
    }

    private static Project project(Module module) {
        return new Project(module.dir().getParent(), "p", "1", false, List.of(), List.of(), List.of(module), false);
    }

    private static void contains(String text, String... parts) {
        for (String part : parts) assertTrue(text.contains(part), part + " is not in\n" + text);
    }

    @Test
    void foldersKeepTheirResourcesAndTestsApart() {
        String classpath = EclipseFiles.describe(module(library("t.jar", "test")), List.of()).get(".classpath");
        contains(
                classpath,
                "path=\"src\" excluding=\"assets/\" output=\".cache/eclipse/classes\"",
                "path=\"src/assets\" excluding=\"**/*.java\"",
                "path=\"test\" output=\".cache/eclipse/test-classes\"",
                "path=\"t.jar\"><attributes><attribute name=\"test\" value=\"true\"/>"
        );
    }

    @Test
    void workspaceModulesAreProjects() {
        Package core = new Package("w", "workspace", "1", null, "compile", "core", List.of(), null, null, List.of());
        contains(
                EclipseFiles.describe(module(core), List.of()).get(".classpath"),
                "kind=\"src\" path=\"/core\" combineaccessrules=\"false\"><attributes><attribute "
                        + "name=\"without_test_code\""
        );
    }

    @Test
    void classesOfOtherLanguagesAreLibraries() {
        Folders f = module().folders();
        Folders folders = new Folders(
                f.sources(),
                f.resources(),
                f.tests(),
                f.testResources(),
                f.generatedSources(),
                f.exclude(),
                List.of(dir().resolve(".cache/build/app/kotlin-classes")),
                List.of(tmp.toAbsolutePath().normalize().resolve("elsewhere/test-scala-classes"))
        );
        contains(
                EclipseFiles.describe(module(folders, 21, List.of(), null), List.of()).get(".classpath"),
                "kind=\"lib\" exported=\"true\" path=\".cache/build/app/kotlin-classes\"><attributes><attribute "
                        + "name=\"optional\" value=\"true\"/></attributes>",
                "test-scala-classes\"><attributes><attribute name=\"optional\" value=\"true\"/><attribute "
                        + "name=\"test\" value=\"true\"/>"
        );
    }

    @Test
    void foldersOutsideTheModuleAreLinked() {
        Module m = module(21, List.of(dir(), dir().resolveSibling("shared")), List.of(), null);
        Map<String, String> files = EclipseFiles.describe(m, List.of());
        contains(files.get(".classpath"), "path=\"\" excluding=\".cache/|dist/|", "path=\"linked/0\"");
        contains(files.get(".project"), "<name>linked/0</name>", "<name>a&lt;pp</name>");
    }

    @Test
    void theModulePathAndModuleOptionsReachJava() {
        ModuleSplit split = new ModuleSplit(
                "m",
                List.of(Path.of("a.jar")),
                List.of(Path.of("b.jar")),
                List.of("--add-reads", "m=ALL-UNNAMED"),
                List.of("auto")
        );
        List<Package> packages = List.of(library("a.jar", "compile"), library("b.jar", "compile"));
        Module m =
                module(21, List.of(), packages, split, "--add-exports=java.base/x=m", "--add-exports", "java.base/y=m");
        Map<String, String> files = EclipseFiles.describe(m, List.of());
        contains(
                files.get(".classpath"),
                "JavaSE-21\"><attributes><attribute name=\"module\" value=\"true\"/>",
                "name=\"add-exports\" value=\"java.base/x=m:java.base/y=m\"",
                "name=\"add-reads\" value=\"m=ALL-UNNAMED:auto=ALL-UNNAMED\"",
                "path=\"a.jar\"><attributes><attribute name=\"module\"",
                "path=\"b.jar\"/>"
        );
        contains(files.get(JDT), "compiler.release=disabled");
    }

    @Test
    void theCompilerFollowsTheReleaseAndTheOptions() {
        Map<String, String> old = EclipseFiles.describe(module(8, List.of(), List.of(), null), List.of());
        contains(old.get(JDT), "compiler.source=1.8", "compiler.release=enabled");
        contains(old.get(".classpath"), "JavaSE-1.8");
        Module preview = module(21, List.of(), List.of(), null, "--enable-preview", "-parameters");
        contains(
                EclipseFiles.describe(preview, List.of()).get(JDT),
                "enablePreviewFeatures=enabled",
                "methodParameters=generate",
                "APILeak=ignore"
        );
        Module linted = module(21, List.of(), List.of(), null, "-Xlint:all,-exports");
        contains(EclipseFiles.describe(linted, List.of()).get(JDT), "APILeak=ignore", "unstableAutoModuleName=warning");
    }

    @Test
    void annotationProcessorsAreDescribedWhenThereAreSome() {
        Module m = module(21, List.of(), List.of(), null, "-Akey=value");
        assertFalse(EclipseFiles.describe(m, List.of()).containsKey(".factorypath"));
        Map<String, String> files = EclipseFiles.describe(m, List.of(Path.of("p.jar")));
        contains(files.get(".factorypath"), "kind=\"EXTJAR\" id=\"p.jar\"");
        contains(files.get(".settings/org.eclipse.jdt.apt.core.prefs"), "processorOptions/key=value");
    }

    @Test
    void filesAreWrittenOnlyWhenTheDescriptionChanges() {
        Module before = module(), after = module(library("a.jar", "compile"));
        assertEquals(List.of(dir()), EclipseFiles.write(project(before), Map.of()).created());
        Fs.write(dir().resolve(".classpath"), "in Eclipse's own style");
        assertEquals(List.of(), EclipseFiles.write(project(before), Map.of()).changed());
        assertEquals(List.of(dir()), EclipseFiles.write(project(after), Map.of()).changed());
        contains(Fs.read(dir().resolve(".classpath")), "a.jar");
        EclipseFiles.write(project(after), Map.of("a<pp", List.of(Path.of("p.jar"))));
        assertTrue(Files.exists(dir().resolve(".factorypath")));
        EclipseFiles.write(project(after), Map.of());
        assertFalse(Files.exists(dir().resolve(".factorypath")));
    }

    @Test
    void filesOfSomebodyElseStay() {
        Path project = dir().resolve(".project");
        Fs.write(project, "<projectDescription/>");
        assertEquals(List.of(dir()), EclipseFiles.write(project(module()), Map.of()).foreign());
        assertEquals("<projectDescription/>", Fs.read(project));
        assertFalse(Files.exists(dir().resolve(".classpath")));
    }
}
