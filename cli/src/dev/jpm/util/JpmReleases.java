package dev.jpm.util;

/**
 * Where jpm's own releases are: its GitHub repository ({@code JPM_REPO}) or a mirror ({@code JPM_INSTALL_BASE}).
 */
public final class JpmReleases {
    private JpmReleases() {
    }

    /**
     * The GitHub repository, as {@code owner/name}.
     */
    public static String repo() {
        String r = System.getenv("JPM_REPO");
        return r == null || r.isBlank() ? "java-package-manager/jpm" : r;
    }

    /**
     * The mirror that serves one release instead of GitHub, without a trailing slash, or null when none is set.
     */
    public static String mirror() {
        String b = System.getenv("JPM_INSTALL_BASE");
        if (b == null || b.isBlank()) return null;
        return b.endsWith("/") ? b.substring(0, b.length() - 1) : b;
    }

    /**
     * The URL a release's files are below: of {@code version}, or of the latest release when it is null.
     */
    public static String base(String version) {
        if (mirror() != null) return mirror();
        String releases = "https://github.com/" + repo() + "/releases/";
        return version == null ? releases + "latest/download" : releases + "download/" + version;
    }
}
