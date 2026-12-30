package dev.jpm.eclipse;

import dev.jpm.api.json.Jsonc;
import dev.jpm.api.model.Folders;
import dev.jpm.api.model.Module;
import dev.jpm.api.model.Package;
import dev.jpm.api.model.Project;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Describes a project's modules to Eclipse's Java language server, which most editors use for Java: a
 * {@code .project}, a {@code .classpath} and compiler settings in each module's folder. The jpm extension for VS Code
 * writes the same files.
 */
public final class EclipseFiles {
    /**
     * The comment of every project jpm writes, which Eclipse keeps; one without it is somebody else's.
     */
    public static final String MARKER = "Written by jpm";

    private static final String OUTPUT = ".cache/eclipse";
    private static final String RECORD = OUTPUT + "/written.json";
    private static final String CORE = "org.eclipse.jdt.core.compiler.";
    private static final List<String> OPTIONAL = List.of(".factorypath", ".settings/org.eclipse.jdt.apt.core.prefs");
    private static final List<String> IGNORED = List.of("/.project", "/.classpath", "/.factorypath", "/.settings/");

    private EclipseFiles() {
    }

    /**
     * What {@link #write} did with the modules' folders.
     *
     * @param created those that had no files, which a Java server that already runs does not find
     * @param changed those whose files say something else now, which a running Java server reads again
     * @param foreign those left alone, because their files are not jpm's
     */
    public record Written(List<Path> created, List<Path> changed, List<Path> foreign) {
    }

    /**
     * Writes the files of every module whose description changed since they were last written, and keeps them out of
     * Git.
     *
     * @param project    the loaded project
     * @param processors the annotation processors' jars of the modules that have some, by the module's name
     */
    public static Written write(Project project, Map<String, List<Path>> processors) {
        Written out = new Written(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (Module m : project.modules()) {
            Map<String, String> files = describe(m, processors.getOrDefault(m.name(), List.of()));
            Path file = m.dir().resolve(".project");
            boolean exists = Files.exists(file);
            if (exists ? !Fs.read(file).contains(MARKER) : Files.exists(m.dir().resolve(".classpath")))
                out.foreign().add(m.dir());
            else if (write(m.dir(), files)) (exists ? out.changed() : out.created()).add(m.dir());
        }
        if (!out.created().isEmpty() || !out.changed().isEmpty()) keepOutOfGit(project.dir());
        return out;
    }

    private static boolean write(Path dir, Map<String, String> files) {
        List<Object> entries = new ArrayList<>();
        files.forEach((name, text) -> entries.add(List.of(name, text)));
        String record = Jsonc.write(entries);
        Path last = dir.resolve(RECORD);
        boolean complete = files.keySet().stream().allMatch(name -> Files.exists(dir.resolve(name)));
        if (complete && Files.exists(last) && Fs.read(last).equals(record)) return false;
        for (String name : OPTIONAL) {
            try {
                if (!files.containsKey(name)) Files.deleteIfExists(dir.resolve(name));
            } catch (IOException e) {
                throw JpmException.io("Could not delete " + dir.resolve(name), e);
            }
        }
        for (Map.Entry<String, String> e : files.entrySet())
            if (!e.getKey().equals(".project")) Fs.write(dir.resolve(e.getKey()), e.getValue());
        Fs.write(dir.resolve(".project"), files.get(".project"));
        Fs.write(last, record);
        return true;
    }

    private static void keepOutOfGit(Path root) {
        if (Exec.which("git") == null) return;
        if (Exec.capture(root, Exec.cmd("git", "check-ignore", "-q", "--no-index", ".classpath")).exit() != 1) return;
        Exec.Result top = Exec.capture(root, Exec.cmd("git", "rev-parse", "--show-prefix"));
        Exec.Result path = Exec.capture(root, Exec.cmd("git", "rev-parse", "--git-path", "info/exclude"));
        if (!top.ok() || !path.ok()) return;
        Path file = root.resolve(path.out().strip());
        String text = Files.exists(file) ? Fs.read(file) : "";
        Set<String> present = new HashSet<>(text.lines().toList());
        List<String> lines = IGNORED.stream()
                .map(name -> "/" + top.out().strip() + "**" + name)
                .filter(line -> !present.contains(line))
                .toList();
        if (lines.isEmpty()) return;
        Fs.write(
                file,
                text + (text.isEmpty() || text.endsWith("\n") ? "" : "\n") + "# " + MARKER
                        + "\n" + String.join("\n", lines) + "\n"
        );
    }

    /**
     * What each file of a module says, by its path below the module's folder.
     *
     * @param module     the module
     * @param processors the jars of its annotation processors
     */
    public static Map<String, String> describe(Module module, List<Path> processors) {
        Map<String, String> links = new LinkedHashMap<>(), files = new LinkedHashMap<>();
        List<String> args = new ArrayList<>(module.javacArgs() == null ? List.of() : module.javacArgs());
        if (module.modulePath() != null) args.addAll(module.modulePath().options());
        List<String> entries = classpath(module, args, links);
        files.put(".project", project(module.name(), links));
        files.put(".classpath", xml("classpath", entries));
        files.put(".settings/org.eclipse.jdt.core.prefs", preferences(compiler(module, args, !processors.isEmpty())));
        files.put(".settings/org.eclipse.core.resources.prefs", preferences(Map.of("encoding/<project>", "UTF-8")));
        if (processors.isEmpty()) return files;
        files.put(".settings/org.eclipse.jdt.apt.core.prefs", preferences(processing(args)));
        files.put(
                ".factorypath",
                xml(
                        "factorypath",
                        processors.stream()
                                .map(jar -> "<factorypathentry kind=\"EXTJAR\" id=\"" + escape(jar.toString())
                                        + "\" enabled=\"true\" runInBatchMode=\"false\"/>")
                                .toList()
                )
        );
        return files;
    }

    private record Kind(List<Path> folders, boolean test, boolean resources, boolean generated) {
    }

    private static List<String> classpath(Module module, List<String> args, Map<String, String> links) {
        Folders f = module.folders();
        List<Kind> kinds = List.of(
                new Kind(f.sources(), false, false, false),
                new Kind(f.generatedSources(), false, false, true),
                new Kind(f.resources(), false, true, false),
                new Kind(f.tests(), true, false, false),
                new Kind(f.testResources(), true, true, false)
        );
        List<Path> all = kinds.stream().flatMap(k -> k.folders().stream()).toList();
        Set<Path> seen = new HashSet<>();
        List<String> out = new ArrayList<>();
        for (Kind kind : kinds) {
            for (Path folder : kind.folders()) {
                if (!seen.add(folder)) continue;
                Set<String> excluded = new LinkedHashSet<>();
                if (kind.resources()) excluded.add("**/*.java");
                if (folder.equals(module.dir())) excluded.addAll(List.of(".cache/", "dist/"));
                for (Path other : all)
                    if (inside(folder, other)) excluded.add(relative(folder, other) + "/");
                Map<String, String> own = new LinkedHashMap<>(), more = new LinkedHashMap<>();
                own.put("path", place(module.dir(), folder, links));
                if (!excluded.isEmpty()) own.put("excluding", String.join("|", excluded));
                own.put("output", OUTPUT + (kind.test() ? "/test-classes" : "/classes"));
                more.put("optional", "true");
                if (kind.test()) more.put("test", "true");
                if (kind.generated()) more.put("ignore_optional_problems", "true");
                out.add(entry("src", own, more));
            }
        }
        boolean named = module.modulePath() != null;
        Map<String, String> jre = new LinkedHashMap<>();
        if (named) jre.put("module", "true");
        for (String option : List.of("add-exports", "add-opens", "add-reads")) {
            List<String> values = new ArrayList<>(values(args, option));
            if (named && option.equals("add-reads") && !module.modulePath().classPath().isEmpty())
                for (String name : module.modulePath().automatic()) values.add(name + "=ALL-UNNAMED");
            if (!values.isEmpty()) jre.put(option, String.join(":", values));
        }
        out.add(entry(
                "con",
                Map.of(
                        "path",
                        "org.eclipse.jdt.launching.JRE_CONTAINER/org.eclipse.jdt.internal.debug.ui.launcher"
                                + ".StandardVMType/JavaSE-" + level(module)
                ),
                jre
        ));
        Set<Path> modular = named ? new HashSet<>(module.modulePath().modulePath()) : Set.of();
        for (Package p : module.packages()) dependency(p, named, modular, out);
        for (Path folder : f.otherClasses()) out.add(compiled(module.dir(), folder, false));
        for (Path folder : f.otherTestClasses()) out.add(compiled(module.dir(), folder, true));
        out.add(entry("output", Map.of("path", OUTPUT + "/classes"), Map.of()));
        return out;
    }

    private static String compiled(Path module, Path folder, boolean test) {
        Map<String, String> own = new LinkedHashMap<>(), more = new LinkedHashMap<>();
        own.put("exported", "true");
        own.put("path", inside(module, folder) ? relative(module, folder) : folder.toString());
        more.put("optional", "true");
        if (test) more.put("test", "true");
        return entry("lib", own, more);
    }

    private static void dependency(Package p, boolean named, Set<Path> modular, List<String> out) {
        boolean test = "test".equals(p.scope());
        Map<String, String> more = new LinkedHashMap<>();
        if (test) more.put("test", "true");
        if (p.module() != null) {
            if (!test) more.put("without_test_code", "true");
            if (named) more.put("module", "true");
            Map<String, String> own = new LinkedHashMap<>();
            own.put("path", "/" + p.module());
            own.put("combineaccessrules", "false");
            out.add(entry("src", own, more));
            return;
        }
        for (Path jar : p.jars()) {
            Map<String, String> own = new LinkedHashMap<>(), attributes = new LinkedHashMap<>(more);
            own.put("path", jar.toString());
            if (p.sources() != null) own.put("sourcepath", p.sources().toString());
            if (modular.contains(jar)) attributes.put("module", "true");
            out.add(entry("lib", own, attributes));
        }
    }

    private static Map<String, String> compiler(Module module, List<String> args, boolean processors) {
        String level = level(module);
        Map<String, String> out = new TreeMap<>();
        for (String name : List.of("codegen.targetPlatform", "compliance", "source")) out.put(CORE + name, level);
        out.put(CORE + "release", enabled(values(args, "add-exports").isEmpty()));
        out.put(CORE + "problem.enablePreviewFeatures", enabled(args.contains("--enable-preview")));
        out.put(CORE + "problem.reportPreviewFeatures", "ignore");
        out.put(CORE + "codegen.methodParameters", args.contains("-parameters") ? "generate" : "do not generate");
        out.put(CORE + "problem.APILeak", linted(args, "exports") ? "warning" : "ignore");
        out.put(CORE + "problem.unstableAutoModuleName", linted(args, "requires-automatic") ? "warning" : "ignore");
        out.put(CORE + "processAnnotations", enabled(processors));
        return out;
    }

    private static Map<String, String> processing(List<String> args) {
        Map<String, String> out = new TreeMap<>();
        out.put("org.eclipse.jdt.apt.aptEnabled", "true");
        out.put("org.eclipse.jdt.apt.reconcileEnabled", "true");
        out.put("org.eclipse.jdt.apt.genSrcDir", OUTPUT + "/generated");
        out.put("org.eclipse.jdt.apt.genTestSrcDir", OUTPUT + "/generated-tests");
        for (String arg : args) {
            if (!arg.startsWith("-A") || arg.length() == 2) continue;
            String[] option = arg.substring(2).split("=", 2);
            out.put("org.eclipse.jdt.apt.processorOptions/" + option[0], option.length == 1 ? "" : option[1]);
        }
        return out;
    }

    private static boolean linted(List<String> args, String category) {
        List<String> enabled = args.stream()
                .filter(a -> a.equals("-Xlint") || a.startsWith("-Xlint:"))
                .flatMap(a -> a.equals("-Xlint") ? Stream.of("all") : Stream.of(a.substring(7).split(",")))
                .toList();
        return enabled.contains(category) || enabled.contains("all") && !enabled.contains("-" + category);
    }

    private static String enabled(boolean on) {
        return on ? "enabled" : "disabled";
    }

    private static String level(Module module) {
        Integer release = module.jdk().release();
        if (release == null) throw new JpmException(module.name() + " has no JDK: " + module.jdk().error());
        return release < 9 ? "1." + release : release.toString();
    }

    private static List<String> values(List<String> args, String option) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--" + option) && i + 1 < args.size()) out.add(args.get(i + 1));
            else if (arg.startsWith("--" + option + "=")) out.add(arg.substring(option.length() + 3));
        }
        return List.copyOf(out);
    }

    private static boolean inside(Path folder, Path other) {
        return other.startsWith(folder) && !other.equals(folder);
    }

    private static String relative(Path folder, Path other) {
        return Fs.slash(folder.relativize(other));
    }

    private static String place(Path module, Path folder, Map<String, String> links) {
        if (folder.equals(module)) return "";
        if (inside(module, folder)) return relative(module, folder);
        String name = "linked/" + links.size();
        links.put(name, Fs.slash(folder));
        return name;
    }

    private static String project(String name, Map<String, String> links) {
        Stream<String> linked = links.entrySet().stream().map(e -> "<link><name>" + e.getKey()
                + "</name><type>2</type><location>" + escape(e.getValue()) + "</location></link>");
        List<String> lines = new ArrayList<>(List.of(
                "<name>" + escape(name) + "</name>",
                "<comment>" + MARKER + "</comment>",
                "<projects/>",
                "<buildSpec><buildCommand><name>org.eclipse.jdt.core.javabuilder</name><arguments/></buildCommand>"
                        + "</buildSpec>",
                "<natures><nature>org.eclipse.jdt.core.javanature</nature></natures>"
        ));
        if (!links.isEmpty()) lines.add("<linkedResources>" + String.join("", linked.toList()) + "</linkedResources>");
        return xml("projectDescription", lines);
    }

    private static String entry(String kind, Map<String, String> own, Map<String, String> more) {
        StringBuilder out = new StringBuilder("<classpathentry kind=\"" + kind + '"');
        own.forEach((k, v) -> out.append(' ').append(k).append("=\"").append(escape(v)).append('"'));
        if (more.isEmpty()) return out.append("/>").toString();
        out.append("><attributes>");
        more.forEach((k, v) -> out.append("<attribute name=\"")
                .append(k)
                .append("\" value=\"")
                .append(escape(v))
                .append("\"/>"));
        return out.append("</attributes></classpathentry>").toString();
    }

    private static String xml(String root, List<String> lines) {
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<" + root + ">\n");
        for (String line : lines) out.append('\t').append(line).append('\n');
        return out.append("</").append(root).append(">\n").toString();
    }

    private static String preferences(Map<String, String> values) {
        StringBuilder out = new StringBuilder("eclipse.preferences.version=1\n");
        new TreeMap<>(values).forEach((k, v) -> out.append(k).append('=').append(v.replace("\\", "\\\\")).append('\n'));
        return out.toString();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
