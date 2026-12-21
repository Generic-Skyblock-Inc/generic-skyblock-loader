package dev.gsm.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ReleaseUpdaterTest {
    private HttpServer server;
    private URI baseUri;
    private final AtomicReference<String> currentTag = new AtomicReference<>("v0.1.11");
    private final AtomicReference<String> checksumsOverride = new AtomicReference<>();
    private final AtomicReference<Integer> latestStatus = new AtomicReference<>(302);
    private final AtomicReference<Integer> checksumsStatus = new AtomicReference<>(200);
    private final AtomicReference<String> apiJsonOverride = new AtomicReference<>();
    private final Map<String, byte[]> jarsByPath = new ConcurrentHashMap<>();
    private final AtomicInteger latestHits = new AtomicInteger();
    private final AtomicInteger checksumHits = new AtomicInteger();
    private final AtomicInteger jarHits = new AtomicInteger();
    private final AtomicInteger apiHits = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());

        server.createContext("/releases/latest", exchange -> {
            latestHits.incrementAndGet();
            int status = latestStatus.get();
            if (status == 302) {
                exchange.getResponseHeaders().add("Location", baseUri + "/releases/tag/" + currentTag.get());
                exchange.sendResponseHeaders(302, -1);
            } else {
                exchange.sendResponseHeaders(status, -1);
            }
            exchange.close();
        });

        server.createContext("/releases/download/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/SHA256SUMS.txt")) {
                checksumHits.incrementAndGet();
                int status = checksumsStatus.get();
                if (status != 200) {
                    exchange.sendResponseHeaders(status, -1);
                    exchange.close();
                    return;
                }
                byte[] body = checksumsOverride.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            jarHits.incrementAndGet();
            byte[] data = jarsByPath.get(path);
            if (data == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });

        server.createContext("/api/releases/latest", exchange -> {
            apiHits.incrementAndGet();
            String json = apiJsonOverride.get();
            if (json == null) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void downloadsVerifiesCachesAndUpdatesWithoutRestart(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", jar11);
        checksumsOverride.set(sha11 + "  gsm-26.2-0.1.11.jar\n" + sha11 + "  gsm-26.2.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);

        ResolvedJar first = updater.resolve("26.2", false);
        assertFalse(first.fromCache());
        assertEquals("0.1.11", first.version());
        assertEquals(sha11, first.sha256());
        assertTrue(Files.isRegularFile(first.jarPath()));
        assertEquals(1, latestHits.get());
        assertEquals(1, checksumHits.get());
        assertEquals(1, jarHits.get());

        ResolvedJar second = updater.resolve("26.2", false);
        assertTrue(second.fromCache());
        assertEquals(first.jarPath(), second.jarPath());
        assertEquals(2, latestHits.get());
        assertEquals(1, checksumHits.get());
        assertEquals(1, jarHits.get());

        byte[] jar12 = fakeGsmJar("gsm", "0.1.12");
        String sha12 = sha256(jar12);
        currentTag.set("v0.1.12");
        jarsByPath.put("/releases/download/v0.1.12/gsm-26.2-0.1.12.jar", jar12);
        checksumsOverride.set(sha12 + "  gsm-26.2-0.1.12.jar\n");

        ResolvedJar third = updater.resolve("26.2", false);
        assertFalse(third.fromCache());
        assertEquals("0.1.12", third.version());
        assertTrue(Files.isRegularFile(third.jarPath()));
        assertFalse(Files.exists(first.jarPath()));
        assertEquals(2, jarHits.get());
    }

    @Test
    void readsLatestVersionWithoutDownloadingReleaseFiles(@TempDir Path cacheDir) throws Exception {
        ReleaseUpdater updater = newUpdater(cacheDir);
        assertEquals("0.1.11", updater.latestVersion());
        assertEquals(0, apiHits.get());

        latestStatus.set(500);
        apiJsonOverride.set("{\"tag_name\":\"v0.1.12\",\"draft\":false,\"prerelease\":false,\"assets\":[]}");
        assertEquals("0.1.12", updater.latestVersion());
        assertEquals(1, apiHits.get());

        apiJsonOverride.set(null);
        assertThrows(IOException.class, updater::latestVersion);
        assertEquals(0, checksumHits.get());
        assertEquals(0, jarHits.get());
    }

    @Test
    void loaderNoticeLinksTheReleasedLoaderJar() {
        ReleaseConfig config = ReleaseConfig.loaderFromSystemProperties("0.1.2");
        var parts = LiveUpdates.loaderNotice("0.1.3", "0.1.2", config);
        assertTrue(parts.get(0).text().contains("gsm loader 0.1.3 is out (you have 0.1.2)"));
        String releases = "https://github.com/Generic-Skyblock-Inc/generic-skyblock-loader/releases/";
        assertEquals(URI.create(releases + "download/v0.1.3/gsm-loader.jar"), parts.get(1).url());
        assertEquals(URI.create(releases + "tag/v0.1.3"), parts.get(3).url());
    }

    @Test
    void redownloadsWhenCachedJarIsCorrupted(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", jar11);
        checksumsOverride.set(sha11 + "  gsm-26.2-0.1.11.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        ResolvedJar first = updater.resolve("26.2", false);
        Files.writeString(first.jarPath(), "corrupted");

        ResolvedJar repaired = updater.resolve("26.2", false);
        assertFalse(repaired.fromCache());
        assertEquals(sha11, JarVerifier.sha256(repaired.jarPath()));
        assertEquals(2, jarHits.get());
    }

    @Test
    void rejectsSha256MismatchAndDeletesPartFile(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", jar11);
        checksumsOverride.set("0".repeat(64) + "  gsm-26.2-0.1.11.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        assertThrows(LoaderException.class, () -> updater.resolve("26.2", false));
        try (var files = Files.list(cacheDir)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".part")));
        }
    }

    @Test
    void rejectsTamperedModIdOrVersion(@TempDir Path cacheDir) throws Exception {
        byte[] wrongMod = fakeGsmJar("not-gsm", "0.1.11");
        String sha = sha256(wrongMod);
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", wrongMod);
        checksumsOverride.set(sha + "  gsm-26.2-0.1.11.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        assertThrows(LoaderException.class, () -> updater.resolve("26.2", false));
    }

    @Test
    void fallsBackToGitHubApiWhenChecksumsUnavailable(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", jar11);
        checksumsStatus.set(404);
        apiJsonOverride.set("""
            {
              "tag_name": "v0.1.11",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "gsm-26.2-0.1.11.jar",
                  "browser_download_url": "%s/releases/download/v0.1.11/gsm-26.2-0.1.11.jar",
                  "digest": "sha256:%s"
                }
              ]
            }
            """.formatted(baseUri, sha11));

        ReleaseUpdater updater = newUpdater(cacheDir);
        ResolvedJar resolved = updater.resolve("26.2", false);
        assertEquals("0.1.11", resolved.version());
        assertEquals(sha11, resolved.sha256());
        assertEquals(1, apiHits.get());
    }

    @Test
    void fallsBackToCachedJarWhenOfflineOrServerDown(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", jar11);
        checksumsOverride.set(sha11 + "  gsm-26.2-0.1.11.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        ResolvedJar initial = updater.resolve("26.2", false);

        ResolvedJar offline = updater.resolve("26.2", true);
        assertTrue(offline.fromCache());
        assertEquals(initial.jarPath(), offline.jarPath());

        latestStatus.set(503);
        apiJsonOverride.set(null);
        ResolvedJar degraded = updater.resolve("26.2", false);
        assertTrue(degraded.fromCache());
        assertEquals(initial.jarPath(), degraded.jarPath());
    }

    @Test
    void reportsAvailableVersionsWhenMinecraftVersionUnsupported(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        checksumsOverride.set(sha11 + "  gsm-26.2-0.1.11.jar\n" + sha11 + "  gsm-26.3-0.1.11.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        LoaderException error = assertThrows(LoaderException.class, () -> updater.resolve("26.4", false));
        assertTrue(error.getMessage().contains("26.4"));
        assertTrue(error.getMessage().contains("26.2"));
        assertTrue(error.getMessage().contains("26.3"));
    }

    @Test
    void rejectsDisallowedHostsSchemesPortsAndRedirects(@TempDir Path cacheDir) {
        ReleaseConfig prod = ReleaseConfig.production("0.1.0");
        ReleaseHttpClient client = new ReleaseHttpClient(prod);
        assertThrows(IOException.class, () -> client.validateUri(URI.create("https://evil.example.com/gsm.jar"), prod.downloadHosts()));
        assertThrows(IOException.class, () -> client.validateUri(URI.create("http://github.com/gsm.jar"), prod.downloadHosts()));
        assertThrows(IOException.class, () -> client.validateUri(URI.create("https://github.com:8443/gsm.jar"), prod.downloadHosts()));
        assertThrows(IOException.class, () -> client.validateUri(URI.create("https://user:pass@github.com/gsm.jar"), prod.downloadHosts()));

        server.createContext("/evil-redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "https://evil.example.com/gsm.jar");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        ReleaseConfig testConfig = ReleaseConfig.loopbackForTests(baseUri, "0.1.0");
        ReleaseHttpClient testClient = new ReleaseHttpClient(testConfig);
        assertThrows(
            IOException.class,
            () -> testClient.downloadToPart(baseUri.resolve("/evil-redirect"), cacheDir.resolve("bad.part"), ReleaseHttpClient.MAX_JAR_BYTES)
        );
    }

    @Test
    void rejectsNonLoopbackTestBaseUrl() {
        assertThrows(
            IllegalArgumentException.class,
            () -> ReleaseConfig.loopbackForTests(URI.create("http://evil.example.com"), "0.1.0")
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> ReleaseConfig.loopbackForTests(URI.create("https://127.0.0.1:8443"), "0.1.0")
        );
    }

    @Test
    void normalizesTagPrefixAndSupportsRollbackWhenLatestYanked(@TempDir Path cacheDir) throws Exception {
        byte[] jar12 = fakeGsmJar("gsm", "0.1.12");
        String sha12 = sha256(jar12);
        currentTag.set("v0.1.12");
        jarsByPath.put("/releases/download/v0.1.12/gsm-26.2-0.1.12.jar", jar12);
        checksumsOverride.set(sha12 + "  gsm-26.2-0.1.12.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        ResolvedJar first = updater.resolve("26.2", false);
        assertEquals("0.1.12", first.version());
        assertEquals(1, jarHits.get());

        currentTag.set("0.1.12");
        ResolvedJar sameNoPrefix = updater.resolve("26.2", false);
        assertTrue(sameNoPrefix.fromCache());
        assertEquals(1, checksumHits.get());
        assertEquals(1, jarHits.get());

        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        currentTag.set("v0.1.11");
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", jar11);
        checksumsOverride.set(sha11 + "  gsm-26.2-0.1.11.jar\n");

        ResolvedJar rolledBack = updater.resolve("26.2", false);
        assertFalse(rolledBack.fromCache());
        assertEquals("0.1.11", rolledBack.version());
        assertFalse(Files.exists(first.jarPath()));
        assertTrue(Files.exists(rolledBack.jarPath()));
    }

    @Test
    void picksHighestSemverFromCacheWhenStateFileIsMissingOrCorrupt(@TempDir Path cacheDir) throws Exception {
        Files.write(cacheDir.resolve("gsm-26.2-0.1.9.jar"), fakeGsmJar("gsm", "0.1.9"));
        Files.write(cacheDir.resolve("gsm-26.2-0.1.10.jar"), fakeGsmJar("gsm", "0.1.10"));
        Files.writeString(cacheDir.resolve("gsm-26.2-0.1.99.jar.part"), "incomplete");
        Files.writeString(cacheDir.resolve("state-26.2.properties"), "corrupt=true\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        ResolvedJar resolved = updater.resolve("26.2", true);
        assertTrue(resolved.fromCache());
        assertEquals("0.1.10", resolved.version());
    }

    @Test
    void shortCircuitsApiFallbackWhenHostIsUnreachableAndCacheExists(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", jar11);
        checksumsOverride.set(sha11 + "  gsm-26.2-0.1.11.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        ResolvedJar seeded = updater.resolve("26.2", false);
        assertEquals("0.1.11", seeded.version());

        server.stop(0);
        server = null;

        ResolvedJar fallback = updater.resolve("26.2", false);
        assertTrue(fallback.fromCache());
        assertEquals(seeded.jarPath(), fallback.jarPath());
        assertEquals(0, apiHits.get());
    }

    @Test
    void rejectsDraftAndPrereleaseFromGitHubApiAndKeepsCacheWhenMcDropped(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2-0.1.11.jar", jar11);
        checksumsOverride.set(sha11 + "  gsm-26.2-0.1.11.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        ResolvedJar initial = updater.resolve("26.2", false);

        latestStatus.set(500);
        apiJsonOverride.set("""
            {
              "tag_name": "v0.2.0-beta.1",
              "draft": false,
              "prerelease": true,
              "assets": []
            }
            """);
        ResolvedJar stayedOnStable = updater.resolve("26.2", false);
        assertTrue(stayedOnStable.fromCache());
        assertEquals(initial.jarPath(), stayedOnStable.jarPath());

        latestStatus.set(302);
        currentTag.set("v0.2.0");
        checksumsOverride.set(sha11 + "  gsm-26.3-0.2.0.jar\n");
        ResolvedJar keptForDroppedMc = updater.resolve("26.2", false);
        assertTrue(keptForDroppedMc.fromCache());
        assertEquals("0.1.11", keptForDroppedMc.version());
    }

    @Test
    void downloadsUnversionedAssetIntoVersionedCacheFile(@TempDir Path cacheDir) throws Exception {
        byte[] jar11 = fakeGsmJar("gsm", "0.1.11");
        String sha11 = sha256(jar11);
        jarsByPath.put("/releases/download/v0.1.11/gsm-26.2.jar", jar11);
        checksumsOverride.set(sha11 + "  gsm-26.2.jar\n");

        ReleaseUpdater updater = newUpdater(cacheDir);
        ResolvedJar resolved = updater.resolve("26.2", false);
        assertEquals("gsm-26.2-0.1.11.jar", resolved.jarPath().getFileName().toString());
        assertEquals("0.1.11", resolved.version());
    }

    private ReleaseUpdater newUpdater(Path cacheDir) {
        ReleaseConfig config = ReleaseConfig.loopbackForTests(baseUri, "0.1.0");
        return new ReleaseUpdater(new ReleaseHttpClient(config), new ReleaseCache(cacheDir));
    }

    private static byte[] fakeGsmJar(String id, String version) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("fabric.mod.json"));
            String json = "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"" + version + "\"}";
            zip.write(json.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private static String sha256(byte[] data) {
        var digest = JarVerifier.newSha256();
        digest.update(data);
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
}
