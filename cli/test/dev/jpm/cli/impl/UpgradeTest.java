package dev.jpm.cli.impl;

import dev.jpm.util.Fs;
import dev.jpm.util.JpmReleases;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpgradeTest {
    @Test
    void namesTheAssetForThisPlatform() {
        String a = Upgrade.asset();
        assertTrue(a.matches("jpm-(linux|macos|windows)-(x64|arm64|[a-z0-9]+)(\\.exe)?"), a);
    }

    @Test
    void recognizesCanaryVersions() {
        assertTrue(Upgrade.isCanary("0.6.0-beta.0") && Upgrade.isCanary("1.0.0-rc1"), "a canary is any prerelease");
        assertFalse(Upgrade.isCanary("0.5.0"));
        assertEquals("https://github.com/java-package-manager/jpm/releases/download/canary", Upgrade.canaryBase());
    }

    @Test
    void versionTellsWhatIsNewer(@TempDir Path dir) {
        Path latest = dir.resolve("latest"), canary = dir.resolve("canary");
        Fs.write(latest, "0.6.0\n");
        Fs.write(canary, "0.7.0-beta.1\n");
        String l = latest.toUri().toString(), c = canary.toUri().toString();

        assertEquals("jpm 0.6.0 is available. Run `jpm upgrade`.", Upgrade.updateNotice("0.5.0", l, c));
        assertNull(Upgrade.updateNotice("0.6.0", l, c), "releases hear about releases only");
        assertEquals(
                "jpm 0.7.0-beta.1 is the newest prerelease. Run `jpm upgrade --canary`.",
                Upgrade.updateNotice("0.7.0-beta.0", l, c),
                "0.6.0 is older than 0.7.0-beta.0"
        );
        assertEquals(
                "jpm 0.6.0 is available. Run `jpm upgrade`.\njpm 0.7.0-beta.1 is the newest prerelease. Run `jpm "
                        + "upgrade --canary`.",
                Upgrade.updateNotice("0.6.0-beta.2", l, c),
                "0.6.0 is newer than its own prerelease"
        );
        assertNull(Upgrade.updateNotice("0.7.0-beta.1", l, c));
        assertNull(Upgrade.updateNotice("0.5.0", c, c));
        assertNull(Upgrade.updateNotice("0.5.0", dir.resolve("missing").toUri().toString(), c));
    }

    @Test
    void releaseUrlsUsePlainVersionTags() {
        assertEquals("https://github.com/java-package-manager/jpm/releases/download/0.3.0", JpmReleases.base("0.3.0"));
        assertEquals("https://github.com/java-package-manager/jpm/releases/latest/download", JpmReleases.base(null));
    }
}
