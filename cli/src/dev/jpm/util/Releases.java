package dev.jpm.util;

import dev.jpm.api.log.Log;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Release assets checked against the release's {@code SHA256SUMS}, as {@code jpm upgrade}, the pinned jpm and
 * extensions' binaries download them (ADR 0028). A location is an {@code https://} URL or a {@code file:} URL, for
 * mirrors and tests.
 */
public final class Releases {
    /**
     * The file of a release that lists the SHA-256 of every asset, one {@code <hex>  <asset>} line each, as
     * {@code sha256sum} writes it.
     */
    public static final String SUMS = "SHA256SUMS";

    private Releases() {
    }

    /**
     * Thrown when a downloaded asset does not match its {@code SHA256SUMS}; the download is deleted before.
     */
    public static final class ChecksumMismatch extends JpmException {
        private final String asset;
        private final String expected;
        private final String actual;

        ChecksumMismatch(String asset, String expected, String actual) {
            super("Checksum mismatch for " + asset + " (expected " + expected + ", got " + actual + ")");
            this.asset = asset;
            this.expected = expected;
            this.actual = actual;
        }

        /**
         * The asset's name.
         */
        public String asset() {
            return asset;
        }

        /**
         * The SHA-256 {@code SHA256SUMS} lists.
         */
        public String expected() {
            return expected;
        }

        /**
         * The SHA-256 of what was downloaded.
         */
        public String actual() {
            return actual;
        }
    }

    /**
     * The SHA-256 that {@code sums} (a {@code SHA256SUMS} file) lists for {@code asset}, in lower case; null when it
     * lists none.
     */
    public static String checksum(String sums, String asset) {
        for (String line : sums.split("\r?\n")) {
            String[] p = line.trim().split("\\s+");
            if (p.length >= 2 && (p[1].equals(asset) || p[1].equals("*" + asset))) return p[0].toLowerCase();
        }
        return null;
    }

    /**
     * The text at {@code url}; fails when it cannot be read.
     */
    public static String read(String url) {
        if (url.startsWith("file:")) {
            Path p = Path.of(URI.create(url));
            if (!Files.isRegularFile(p)) throw new JpmException("Not found: " + url);
            return Fs.read(p);
        }
        return Http.getString(url);
    }

    /**
     * The text at {@code url}, or null when there is none there (HTTP 404, or no such file); fails when it cannot be
     * read otherwise.
     */
    public static String readIfFound(String url) {
        if (url.startsWith("file:")) {
            Path p = Path.of(URI.create(url));
            return Files.isRegularFile(p) ? Fs.read(p) : null;
        }
        return Http.getStringIfFound(url);
    }

    /**
     * Downloads {@code url} to {@code target} and returns the SHA-256 of what was downloaded.
     */
    public static String download(String url, Path target, String label) {
        if (url.startsWith("file:")) {
            try {
                Files.createDirectories(target.toAbsolutePath().getParent());
                Files.copy(Path.of(URI.create(url)), target, StandardCopyOption.REPLACE_EXISTING);
                return Hash.sha256(target);
            } catch (IOException e) {
                throw new JpmException("Could not read " + url + ": " + e.getMessage());
            }
        }
        return Http.download(url, target, label);
    }

    /**
     * Downloads the asset {@code asset} of the release at {@code base} to {@code target}, and checks it against
     * {@code expected}, the SHA-256 the release's {@code SHA256SUMS} lists for it.
     *
     * @throws ChecksumMismatch when it does not match; {@code target} is deleted then
     */
    public static void downloadVerified(String base, String asset, String expected, Path target, String label) {
        String actual = download(base + "/" + asset, target, label);
        if (!expected.equalsIgnoreCase(actual)) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException e) {
                Log.debug("Could not delete " + target + ": " + e.getMessage());
            }
            throw new ChecksumMismatch(asset, expected, actual);
        }
    }
}
