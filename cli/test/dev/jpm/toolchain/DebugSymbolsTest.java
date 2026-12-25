package dev.jpm.toolchain;

import com.sun.net.httpserver.HttpServer;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DebugSymbolsTest {
    private HttpServer server;
    private String base;
    private final Map<String, byte[]> files = new LinkedHashMap<>();
    private final List<String> requests = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            synchronized (requests) {
                requests.add(ex.getRequestMethod() + " " + path);
            }
            byte[] body = files.get(path);
            boolean head = ex.getRequestMethod().equals("HEAD");
            if (body == null) {
                ex.sendResponseHeaders(404, -1);
            } else {
                ex.sendResponseHeaders(200, head ? -1 : body.length);
                if (!head) {
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(body);
                    }
                }
            }
            ex.close();
        });
        server.start();
        base = "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void findsTheSymbolsBesideEachVendorsDownload() {
        String gh = "https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.5%2B11/";
        DebugSymbols.Source t =
                DebugSymbols.source("temurin", gh + "OpenJDK21U-jdk_x64_linux_hotspot_21.0.5_11.tar.gz");
        assertEquals(gh + "OpenJDK21U-debugimage_x64_linux_hotspot_21.0.5_11.tar.gz", t.url());
        assertEquals(t.url() + ".sha256.txt", t.checksumUrl());
        assertEquals(
                "ibm-semeru-open-debugimage_x64_linux_21.0.5.tar.gz",
                file(DebugSymbols.source("semeru", "https://x/ibm-semeru-open-jdk_x64_linux_21.0.5.tar.gz").url())
        );
        DebugSymbols.Source sap =
                DebugSymbols.source("sap_machine", "https://x/sapmachine-jdk-21.0.5_windows-x64_bin.zip");
        assertEquals("sapmachine-jdk-21.0.5_windows-x64_bin-symbols.tar.gz", file(sap.url()));
        assertEquals("sapmachine-jdk-21.0.5_windows-x64_bin-symbols.sha256.txt", file(sap.checksumUrl()));
        DebugSymbols.Source ms =
                DebugSymbols.source("microsoft", "https://aka.ms/download-jdk/microsoft-jdk-21.0.5-linux-x64.tar.gz");
        assertEquals("https://aka.ms/download-jdk/microsoft-jdk-debugsymbols-21.0.5-linux-x64.tar.gz", ms.url());
        assertEquals(ms.url() + ".sha256sum.txt", ms.checksumUrl());
        DebugSymbols.Source corretto = DebugSymbols.source(
                "corretto",
                "https://corretto.aws/downloads/resources/21.0.5.11.1/amazon-corretto-21.0.5.11.1-linux-x64.tar.gz"
        );
        assertEquals("amazon-corretto-debugsymbols-21.0.5.11.1-linux-x64.tar.gz", file(corretto.url()));
        assertNull(corretto.checksumUrl(), "Corretto publishes no checksum file");
        DebugSymbols.Source jbr = DebugSymbols.source("jetbrains", "https://x/jbrsdk-21.0.5-linux-x64-b631.8.tar.gz");
        assertEquals("jbrsdk-21.0.5-linux-x64-b631.8_diz.tar.gz", file(jbr.url()));
        assertEquals("SHA-512", jbr.algorithm());
        for (String none : List.of(
                "zulu",
                "liberica",
                "graalvm_community",
                "graalvm",
                "oracle",
                "dragonwell",
                "kona"
        )) {
            assertNull(DebugSymbols.source(none, "https://x/some-jdk.tar.gz"), none);
        }
    }

    private static String file(String url) {
        return url.substring(url.lastIndexOf('/') + 1);
    }

    @Test
    void mergesTemurinsDebugImageIntoTheJdkOnce() throws Exception {
        Jdk jdk =
                managedJdk("temurin", "Eclipse Adoptium", "/temurin/OpenJDK21U-jdk_x64_windows_hotspot_21.0.5_11.zip");
        byte[] image = zip(Map.of(
                "jdk-21.0.5+11-debug-image/jdk-21.0.5+11/lib/server/libjvm.debuginfo",
                bytes("jvm symbols"),
                "jdk-21.0.5+11-debug-image/jdk-21.0.5+11/bin/java.debuginfo",
                bytes("java symbols")
        ));
        files.put("/temurin/OpenJDK21U-debugimage_x64_windows_hotspot_21.0.5_11.zip", image);
        files.put(
                "/temurin/OpenJDK21U-debugimage_x64_windows_hotspot_21.0.5_11.zip.sha256.txt",
                bytes(hex("SHA-256", image) + "  OpenJDK21U-debugimage_x64_windows_hotspot_21.0.5_11.zip\n")
        );

        assertFalse(jdk.debugSymbols());
        DebugSymbols.add(jdk);
        assertEquals("jvm symbols", Fs.read(jdk.home().resolve("lib/server/libjvm.debuginfo")));
        assertEquals("java symbols", Fs.read(jdk.home().resolve("bin/java.debuginfo")));
        Jdk again = Jdk.probe(jdk.home());
        assertTrue(again.debugSymbols());
        assertTrue(
                Fs.read(jdk.home().resolve(Jdk.METADATA)).startsWith("temurin\n21.0.5\n"),
                "the JDK's own lines stay"
        );
        assertFalse(Files.exists(Jdk.managedRoot().resolve(".tmp-debug-temurin-21.0.5")));
        assertFalse(
                Files.exists(Fs.home().resolve("downloads/OpenJDK21U-debugimage_x64_windows_hotspot_21.0.5_11.zip"))
        );

        requests.clear();
        DebugSymbols.add(again);
        assertEquals(List.of(), requests, "symbols already there are not downloaded again");
    }

    @Test
    void unpacksZippedSymbolsAndChecksSha512() throws Exception {
        Jdk jdk = managedJdk("jetbrains", "JetBrains s.r.o.", "/jbr/jbrsdk-21.0.5-windows-x64-b631.8.zip");
        byte[] diz = zip(Map.of("libjvm.debuginfo", bytes("jvm symbols")));
        byte[] archive = zip(Map.of("jbrsdk-21.0.5-windows-x64-b631.8_diz/lib/server/libjvm.diz", diz));
        files.put("/jbr/jbrsdk-21.0.5-windows-x64-b631.8_diz.zip", archive);
        files.put(
                "/jbr/jbrsdk-21.0.5-windows-x64-b631.8_diz.zip.checksum",
                bytes(hex("SHA-512", archive) + "  x.zip\n")
        );

        DebugSymbols.add(jdk);
        assertEquals("jvm symbols", Fs.read(jdk.home().resolve("lib/server/libjvm.debuginfo")));
        assertFalse(Files.exists(jdk.home().resolve("lib/server/libjvm.diz")), "debuggers do not read .diz");
        assertTrue(Jdk.probe(jdk.home()).debugSymbols());
    }

    @Test
    void aWrongChecksumLeavesTheJdkAlone() throws Exception {
        Jdk jdk = managedJdk("microsoft", "Microsoft", "/ms/microsoft-jdk-21.0.5-windows-x64.zip");
        files.put("/ms/microsoft-jdk-debugsymbols-21.0.5-windows-x64.zip", zip(Map.of("x/bin/java.pdb", bytes("pdb"))));
        files.put("/ms/microsoft-jdk-debugsymbols-21.0.5-windows-x64.zip.sha256sum.txt", bytes("00ff  x.zip"));

        JpmException e = assertThrows(JpmException.class, () -> DebugSymbols.add(jdk));
        assertTrue(e.getMessage().contains("Checksum mismatch"), e.getMessage());
        assertFalse(Files.exists(jdk.home().resolve("bin/java.pdb")));
        assertFalse(Jdk.probe(jdk.home()).debugSymbols());
    }

    @Test
    void withoutPublishedSymbolsTheJdkStaysAsItIs() throws Exception {
        Jdk zulu = managedJdk("zulu", "Azul Systems, Inc.", "/zulu/zulu21.38.21-ca-jdk21.0.5-linux_x64.tar.gz");
        DebugSymbols.add(zulu);
        assertEquals(List.of(), requests, "Zulu publishes none, so jpm does not ask");
        assertFalse(Jdk.probe(zulu.home()).debugSymbols());

        Fs.deleteTree(Jdk.managedRoot());
        Jdk corretto = managedJdk("corretto", "Amazon.com Inc.", "/c/amazon-corretto-21.0.5.11.1-windows-x64-jdk.zip");
        DebugSymbols.add(corretto);
        assertEquals(List.of("HEAD /c/amazon-corretto-debugsymbols-21.0.5.11.1-windows-x64-jdk.zip"), requests);
        assertFalse(Jdk.probe(corretto.home()).debugSymbols());

        Jdk foreign = new Jdk(Path.of("/usr/lib/jvm/x"), 21, "21.0.5", false, "temurin", false);
        requests.clear();
        DebugSymbols.add(foreign);
        assertEquals(List.of(), requests, "jpm adds symbols only to JDKs it installed");
    }

    @Test
    void findsTheHomeInsideTheArchive(@TempDir Path dir) {
        Fs.write(
                dir.resolve("a/jdk-21-debug-image/jdk-21/Contents/Home/lib/libjvm.dylib.dSYM/Contents/Info.plist"),
                ""
        );
        assertEquals(
                dir.resolve("a/jdk-21-debug-image/jdk-21/Contents/Home"),
                DebugSymbols.imageRoot(dir.resolve("a"))
        );
        Fs.write(dir.resolve("b/jdk8u-debug-image/jdk8u/jre/bin/java.debuginfo"), "");
        assertEquals(dir.resolve("b/jdk8u-debug-image/jdk8u"), DebugSymbols.imageRoot(dir.resolve("b")));
        Fs.write(dir.resolve("c/one/x.txt"), "");
        Fs.write(dir.resolve("c/two/y.txt"), "");
        assertThrows(JpmException.class, () -> DebugSymbols.imageRoot(dir.resolve("c")));
    }

    private Jdk managedJdk(String distribution, String implementor, String path) {
        String version = "21.0.5";
        Path home = Jdk.managedRoot().resolve(distribution + "-" + version);
        String javac = System.getProperty("os.name").toLowerCase().contains("win") ? "javac.exe" : "javac";
        Fs.write(home.resolve("bin").resolve(javac), "");
        Fs.write(home.resolve("release"), "IMPLEMENTOR=\"" + implementor + "\"\nJAVA_VERSION=\"" + version + "\"\n");
        Fs.write(home.resolve(Jdk.METADATA), distribution + "\n" + version + "\n" + base + path + "\n");
        Jdk j = Jdk.probe(home);
        assertTrue(j.managed());
        return j;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static String hex(String algorithm, byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(data));
    }
}
