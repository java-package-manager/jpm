package dev.jpm;

import dev.jpm.util.JpmException;

import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A dependency name as written in the manifest.
 *
 * <ul>
 *   <li>{@code group:artifact} — Maven; {@code group:artifact:classifier} for a classified jar
 *       such as {@code natives-linux}</li>
 *   <li>{@code github:user/repo} or {@code github:user/repo/module} — Git (also {@code gitlab:},
 *       {@code codeberg:}, {@code bitbucket:}, {@code gitea:} and {@code sourcehut:})</li>
 *   <li>{@code git:host/user/repo} or {@code git:host/user/repo/module} — Git on any other server; {@code .git} ends a
 *       repository whose path has another depth, {@code git:host/group/sub/repo.git/module}</li>
 *   <li>{@code workspace:module} — a sibling module in the same workspace</li>
 *   <li>{@code gradle:api} — the Gradle API, from a Gradle distribution, for Gradle plugins</li>
 *   <li>{@code ext:extension/name} — provided by the extension {@code jpm-extension}, such as {@code ext:paperweight/server}</li>
 * </ul>
 *
 * @param host   the shorthand of a Git host ({@code github}), or the server of a {@code git:} key: its name, with
 *               {@code ssh://user@} or {@code http://} before it when it is not reached over HTTPS
 * @param module the Git module, or the Maven classifier
 */
public record DepKey(
        Kind kind,
        String host,
        String group,
        String artifact,
        String module
) implements Comparable<DepKey> {
    /**
     * Where a dependency comes from: a Maven repository, Git, the workspace, a Gradle plugin or an extension.
     */
    public enum Kind {
        MAVEN, GIT, WORKSPACE, GRADLE, EXTENSION
    }

    /**
     * The hosts with a shorthand, and where each one's repositories are.
     */
    private enum Host {
        GITHUB("https://github.com/"),
        GITLAB("https://gitlab.com/"),
        CODEBERG("https://codeberg.org/"),
        BITBUCKET("https://bitbucket.org/"),
        GITEA("https://gitea.com/"),
        SOURCEHUT("https://git.sr.ht/");

        private final String base;

        Host(String base) {
            this.base = base;
        }

        private String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        private static Host of(String key) {
            for (Host h : values())
                if (h.key().equals(key)) return h;
            return null;
        }

        private static Host at(String server) {
            for (Host h : values())
                if (h.base.equals("https://" + server + "/")) return h;
            return null;
        }
    }

    private static final Pattern SCP = Pattern.compile("([A-Za-z0-9_][A-Za-z0-9._-]*)@([^/:\\s]+):(?!/)(\\S+)");
    private static final Pattern REMOTE =
            Pattern.compile("(?:(https|http|ssh)://)?(?:([A-Za-z0-9_][A-Za-z0-9._-]*)@)?([^/@\\s]+)/(\\S+)");
    private static final Pattern SERVER = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?(:\\d{1,5})?");
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._~+-]+");

    /**
     * Whether {@code s} is a Git repository's address rather than a key: a URL ({@code https://…}, {@code ssh://…}) or
     * {@code git@host:user/repo}.
     */
    public static boolean isGitAddress(String s) {
        return s.startsWith("https://")
                || s.startsWith("http://")
                || s.startsWith("ssh://")
                || SCP.matcher(s).matches();
    }

    /**
     * Whether {@code s} starts like a key of a Git dependency: a host's shorthand or {@code git:}, with a path.
     */
    public static boolean looksLikeGit(String s) {
        int colon = s.indexOf(':');
        if (colon <= 0 || s.indexOf('/') < 0) return false;
        String prefix = s.substring(0, colon).toLowerCase(Locale.ROOT);
        return prefix.equals("git") || Host.of(prefix) != null;
    }

    private static DepKey git(String s, String address) {
        String where = address;
        Matcher scp = SCP.matcher(where);
        if (scp.matches()) where = "ssh://" + scp.group(1) + "@" + scp.group(2) + "/" + scp.group(3);
        Matcher m = REMOTE.matcher(where);
        if (!m.matches() || !SERVER.matcher(m.group(3)).matches()) throw invalidGit(s);
        String scheme = m.group(1) == null ? "https" : m.group(1), user = m.group(2);
        String server = m.group(3).toLowerCase(Locale.ROOT);
        boolean ssh = scheme.equals("ssh");
        if (user != null && !ssh) {
            throw new JpmException("Invalid Git dependency \"" + s + "\": a login does not belong in a project's files")
                    .withHint("leave it out; Git's credential helpers know it");
        }
        String path = m.group(4).endsWith("/") ? m.group(4).substring(0, m.group(4).length() - 1) : m.group(4);
        String[] parts = path.split("/", -1);
        int end = -1;
        for (int i = 0; i < parts.length; i++) {
            if (!SEGMENT.matcher(parts[i]).matches()
                    || parts[i].equals(".")
                    || parts[i].equals("..")
                    || parts[i].equals(".git"))
                throw invalidGit(s);
            if (end < 0 && parts[i].endsWith(".git")) end = i + 1;
        }
        if (end < 0 && (parts.length == 2 || parts.length == 3)) end = 2;
        if (end < 0 || parts.length > end + 1) throw invalidGit(s);
        String group = String.join("/", Arrays.copyOf(parts, end - 1)), repo = parts[end - 1];
        String module = parts.length > end ? parts[end] : null;
        Host known = ssh ? null : Host.at(server);
        if (known != null && end == 2 && scheme.equals("https"))
            return new DepKey(Kind.GIT, known.key(), group, withoutSuffix(repo), module);
        String host = ssh
                ? "ssh://" + (user == null ? "" : user + "@") + server
                : scheme.equals("http") ? "http://" + server : server;
        return new DepKey(Kind.GIT, host, group, repo, module);
    }

    private static JpmException invalidGit(String s) {
        return new JpmException("Invalid Git dependency \"" + s
                + "\": expected git:<host>/<user>/<repo> or git:<host>/<user>/<repo>/<module>")
                .withHint("a repository at another depth ends in .git, as in git:git.example.com/team/tools/repo.git");
    }

    private static String withoutSuffix(String repo) {
        return repo.endsWith(".git") ? repo.substring(0, repo.length() - 4) : repo;
    }

    /**
     * Parses a dependency key that a manifest declares. A repository has one key there, which is how jpm finds the entry
     * again to change it, so another spelling of it fails.
     */
    public static DepKey declared(String s) {
        DepKey key = parse(s);
        boolean address = isGitAddress(s.trim()) || s.trim().toLowerCase(Locale.ROOT).startsWith("git:");
        if (key.isGit() && address && !key.toString().equals(s))
            throw new JpmException("Invalid Git dependency \"" + s + "\": write it as \"" + key + "\"");
        return key;
    }

    /**
     * Parses a dependency key as written in {@code project.jsonc}; see the class description for the forms.
     */
    public static DepKey parse(String s) {
        s = s.trim();
        if (isGitAddress(s)) return git(s, s);
        int colon = s.indexOf(':');
        if (colon <= 0)
            throw new JpmException("Invalid dependency \"" + s + "\": expected group:artifact or github:user/repo");
        String prefix = s.substring(0, colon).toLowerCase(Locale.ROOT);
        String rest = s.substring(colon + 1);
        switch (prefix) {
            case "git" -> {
                return rest.contains("/") ? git(s, rest) : maven(s);
            }
            case "github", "gitlab", "codeberg", "bitbucket", "gitea", "sourcehut" -> {
                if (!rest.contains("/") && Host.of(prefix).ordinal() > Host.CODEBERG.ordinal()) return maven(s);
                String[] parts = rest.split("/");
                if (parts.length < 2 || parts.length > 3 || parts[0].isEmpty() || parts[1].isEmpty()) {
                    throw new JpmException("Invalid Git dependency \"" + s + "\": expected " + prefix
                            + ":user/repo or " + prefix + ":user/repo/module");
                }
                return new DepKey(
                        Kind.GIT,
                        prefix,
                        parts[0],
                        withoutSuffix(parts[1]),
                        parts.length == 3 ? parts[2] : null
                );
            }
            case "gradle" -> {
                if (!rest.equals("api")) {
                    throw new JpmException("Invalid Gradle dependency \"" + s
                            + "\": the only one is gradle:api, the Gradle API of a"
                            + " Gradle distribution (the version is the Gradle version)");
                }
                return new DepKey(Kind.GRADLE, null, null, "api", null);
            }
            case "ext" -> {
                if (!rest.contains("/")) return maven(s);
                String[] parts = rest.split("/", -1);
                if (parts.length != 2
                        || !parts[0].matches("[A-Za-z0-9][A-Za-z0-9_-]*")
                        || !parts[1].matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
                    throw new JpmException("Invalid extension dependency \"" + s
                            + "\": expected ext:<extension>/<name>, e.g. ext:paperweight/server");
                }
                return new DepKey(Kind.EXTENSION, null, parts[0], parts[1], null);
            }
            case "workspace" -> {
                if (rest.isEmpty() || rest.contains(":"))
                    throw new JpmException("Invalid workspace dependency \"" + s + "\"");
                return new DepKey(Kind.WORKSPACE, null, null, rest, null);
            }
            default -> {
                return maven(s);
            }
        }
    }

    private static DepKey maven(String s) {
        String[] parts = s.split(":", -1);
        boolean ok = parts.length >= 2 && parts.length <= 3;
        for (String p : parts) ok &= !p.isEmpty();
        if (!ok || (parts.length == 3 && Character.isDigit(parts[2].charAt(0)))) {
            throw new JpmException("Invalid Maven dependency \"" + s
                    + "\": expected group:artifact or group:artifact:classifier"
                    + " (put the version on the right-hand side)");
        }
        return new DepKey(Kind.MAVEN, null, parts[0], parts[1], parts.length == 3 ? parts[2] : null);
    }

    /**
     * The key of a Maven package {@code group:artifact}.
     */
    public static DepKey maven(String group, String artifact) {
        return new DepKey(Kind.MAVEN, null, group, artifact, null);
    }

    /**
     * The key of a Maven package with a classifier, {@code group:artifact:classifier}; a null classifier means none.
     */
    public static DepKey maven(String group, String artifact, String classifier) {
        return new DepKey(
                Kind.MAVEN,
                null,
                group,
                artifact,
                classifier == null || classifier.isEmpty() ? null : classifier
        );
    }

    /**
     * Maven classifier, or null.
     */
    public String classifier() {
        return kind == Kind.MAVEN ? module : null;
    }

    /**
     * True for keys of Git repositories: {@code github:}, the other hosts' shorthands and {@code git:}.
     */
    public boolean isGit() {
        return kind == Kind.GIT;
    }

    /**
     * True for Maven packages.
     */
    public boolean isMaven() {
        return kind == Kind.MAVEN;
    }

    /**
     * True for {@code workspace:<module>}.
     */
    public boolean isWorkspace() {
        return kind == Kind.WORKSPACE;
    }

    /**
     * True for {@code gradle:api}.
     */
    public boolean isGradle() {
        return kind == Kind.GRADLE;
    }

    /**
     * True for {@code ext:<extension>/<name>}.
     */
    public boolean isExtension() {
        return kind == Kind.EXTENSION;
    }

    /**
     * The repository part of a Git key without the module, e.g. {@code github:user/repo}.
     */
    public DepKey repoKey() {
        return new DepKey(kind, host, group, artifact, null);
    }

    /**
     * The same key with another Git module (or Maven classifier).
     */
    public DepKey withModule(String m) {
        return new DepKey(kind, host, group, artifact, m);
    }

    /**
     * The URL to clone a Git dependency from; {@code JPM_GIT_BASE_<HOST>} replaces the host (ADR 0007).
     */
    public String gitUrl() {
        String override =
                System.getenv("JPM_GIT_BASE_" + serverName().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_"));
        return override == null || override.isBlank()
                ? publicGitUrl()
                : gitUrl(override.endsWith("/") ? override : override + "/");
    }

    /**
     * The URL of a Git dependency's repository on its own host, whatever {@code JPM_GIT_BASE_<HOST>} says.
     */
    public String publicGitUrl() {
        Host known = Host.of(host);
        return gitUrl(known != null ? known.base : (host.contains("://") ? host : "https://" + host) + "/");
    }

    private String gitUrl(String base) {
        Host known = Host.of(host);
        return base + path() + (known != null && known != Host.SOURCEHUT && base.startsWith("http") ? ".git" : "");
    }

    private String path() {
        return group.isEmpty() ? artifact : group + "/" + artifact;
    }

    private String serverName() {
        return host.replaceFirst("^[a-z]+://", "").replaceFirst("^[^@]*@", "");
    }

    /**
     * The folder of a Git dependency's repository below a cache folder: its host, user and name.
     */
    public String gitFolder() {
        return host.replaceAll("[^A-Za-z0-9._-]+", "_") + "/" + (group.isEmpty() ? "" : group + "/")
                + withoutSuffix(artifact);
    }

    /**
     * Where the GitHub release of {@code tag} has its assets, {@code https://github.com/<owner>/<repo>/releases/download/<tag>};
     * {@code JPM_RELEASE_BASE_GITHUB} replaces {@code https://github.com/} (ADR 0028). Null for a key of another host,
     * or without a tag.
     */
    public String releaseUrl(String tag) {
        if (kind != Kind.GIT || !host.equals("github") || tag == null || tag.isBlank()) return null;
        String base = System.getenv("JPM_RELEASE_BASE_GITHUB");
        if (base == null || base.isBlank()) base = "https://github.com/";
        else if (!base.endsWith("/")) base = base + "/";
        return base + group + "/" + artifact + "/releases/download/" + tag;
    }

    /**
     * Maven-style coordinates under which a Git dependency is cached and resolved.
     */
    public String mavenGroup() {
        return switch (kind) {
            case MAVEN -> group;
            case GIT ->
                    ("git." + host.replaceAll("[^A-Za-z0-9.-]+", "-") + "." + (group.isEmpty() ? "" : group + ".")
                            + withoutSuffix(artifact))
                            .replace('/', '.')
                            .toLowerCase(Locale.ROOT);
            case WORKSPACE -> "workspace";
            case GRADLE -> "gradle";
            case EXTENSION -> "ext." + group;
        };
    }

    /**
     * The artifact id under which the package is cached and published: a Git dependency's module, or its repository.
     */
    public String mavenArtifact() {
        return switch (kind) {
            case MAVEN, WORKSPACE, GRADLE, EXTENSION -> artifact;
            case GIT -> module != null ? module : withoutSuffix(artifact);
        };
    }

    @Override
    public String toString() {
        return switch (kind) {
            case MAVEN -> group + ":" + artifact + (module != null ? ":" + module : "");
            case GIT -> (Host.of(host) != null ? host + ":" : "git:" + host + "/") + path()
                    + (module != null ? "/" + module : "");
            case WORKSPACE -> "workspace:" + artifact;
            case GRADLE -> "gradle:" + artifact;
            case EXTENSION -> "ext:" + group + "/" + artifact;
        };
    }

    @Override
    public int compareTo(DepKey o) {
        return toString().compareTo(o.toString());
    }
}
