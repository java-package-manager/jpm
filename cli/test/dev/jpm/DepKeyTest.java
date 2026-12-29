package dev.jpm;

import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DepKeyTest {
    @Test
    void depKeys() {
        assertEquals("com.google.guava:guava", DepKey.parse("com.google.guava:guava").toString());
        DepKey g = DepKey.parse("github:user/repo/api");
        assertTrue(g.isGit());
        assertEquals("api", g.module());
        assertEquals("github:user/repo", g.repoKey().toString());
        assertThrows(JpmException.class, () -> DepKey.parse("guava"));
        assertThrows(JpmException.class, () -> DepKey.parse("a:b:1.0"));
        assertThrows(JpmException.class, () -> DepKey.parse("github:user"));
    }

    @Test
    void classifiers() {
        DepKey natives = DepKey.parse("org.lwjgl:lwjgl:natives-linux");
        assertEquals("natives-linux", natives.classifier());
        assertEquals("org.lwjgl:lwjgl:natives-linux", natives.toString());
    }

    @Test
    void gitHostsWithAShorthand() {
        for (var e : Map.of(
                "github:u/r",
                "https://github.com/u/r.git",
                "gitlab:u/r",
                "https://gitlab.com/u/r.git",
                "codeberg:u/r",
                "https://codeberg.org/u/r.git",
                "bitbucket:u/r",
                "https://bitbucket.org/u/r.git",
                "gitea:u/r",
                "https://gitea.com/u/r.git",
                "sourcehut:~u/r",
                "https://git.sr.ht/~u/r"
        )
                .entrySet()) {
            DepKey k = DepKey.parse(e.getKey());
            assertTrue(k.isGit(), e.getKey());
            assertEquals(e.getKey(), k.toString());
            assertEquals(e.getValue(), k.publicGitUrl());
        }
        assertTrue(DepKey.parse("gitea:sdk").isMaven(), "a group of that name stays a group");
    }

    @Test
    void gitOnAnyServer() {
        DepKey k = DepKey.parse("git:git.example.com/team/shop/api");
        assertEquals("api", k.module());
        assertEquals("https://git.example.com/team/shop", k.publicGitUrl());
        assertEquals("git:git.example.com/team/shop", k.repoKey().toString());
        DepKey deep = DepKey.parse("git:git.example.com:8443/team/tools/shop.git/api");
        assertEquals("api", deep.module());
        assertEquals("https://git.example.com:8443/team/tools/shop.git", deep.publicGitUrl());
        for (String bad : List.of(
                "git:git.example.com/shop",
                "git:git.example.com/a/b/c/d",
                "git:git.example.com/../shop",
                "git:-oProxyCommand=x/a/b",
                "https://me:secret@git.example.com/team/shop"
        ))
            assertThrows(JpmException.class, () -> DepKey.parse(bad), bad);
    }

    @Test
    void anAddressIsTheKeyOfItsRepository() {
        assertEquals("gitlab:u/r", DepKey.parse("https://gitlab.com/u/r.git").toString());
        assertEquals("github:u/r/api", DepKey.parse("https://github.com/u/r/api").toString());
        assertEquals("git:git.example.com/team/shop", DepKey.parse("https://git.example.com/team/shop").toString());
        DepKey ssh = DepKey.parse("git@git.example.com:team/shop.git");
        assertEquals("ssh://git@git.example.com/team/shop.git", ssh.publicGitUrl());
        assertEquals(ssh, DepKey.parse(ssh.toString()));
    }

    @Test
    void aManifestNamesARepositoryOneWay() {
        assertEquals("gitlab:u/r", DepKey.declared("gitlab:u/r").toString());
        JpmException e = assertThrows(JpmException.class, () -> DepKey.declared("git:gitlab.com/u/r"));
        assertTrue(e.getMessage().contains("write it as \"gitlab:u/r\""), e.getMessage());
    }
}
