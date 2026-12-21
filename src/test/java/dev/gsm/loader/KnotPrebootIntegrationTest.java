package dev.gsm.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.gsm.loader.harness.TestModJarBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class KnotPrebootIntegrationTest {
    private static final String DEFAULT_EXTRA_MODS =
        "fabric-api=0.161.0+26.2,fabric-language-kotlin=1.13.10+kotlin.2.3.20";

    private HttpServer server;
    private URI baseUri;
    private final AtomicReference<String> latestTag = new AtomicReference<>("v0.1.11");
    private final AtomicReference<String> checksums = new AtomicReference<>("");
    private final Map<String, byte[]> downloads = new ConcurrentHashMap<>();
    private final AtomicInteger jarDownloads = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());

        server.createContext("/releases/latest", exchange -> {
            exchange.getResponseHeaders().add("Location", baseUri + "/releases/tag/" + latestTag.get());
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        server.createContext("/releases/download/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/SHA256SUMS.txt")) {
                byte[] body = checksums.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            jarDownloads.incrementAndGet();
            byte[] data = downloads.get(path);
            if (data == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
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
    void downloadsInjectsMixinsEntrypointsNestedJarsAndUpdatesBeforeGameInit(@TempDir Path tempDir) throws Exception {
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(tempDir.resolve("build"));
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));

        byte[] gsm11 = TestModJarBuilder.buildSyntheticGsmJar(tempDir.resolve("build"), dummyGameJar, "0.1.11");
        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", gsm11);

        KnotRunResult firstRun = runKnot(gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic");
        assertEquals(0, firstRun.exitCode(), firstRun.output());
        assertEquals("true", firstRun.report().getProperty("gsmLoaded"), firstRun.report().toString());
        assertEquals("0.1.11", firstRun.report().getProperty("gsmVersion"), firstRun.report().toString());
        assertEquals("true", firstRun.report().getProperty("preLaunchRegistered"));
        assertEquals("true", firstRun.report().getProperty("clientRegistered"));
        assertEquals("true", firstRun.report().getProperty("preLaunchRan"));
        assertEquals("true", firstRun.report().getProperty("clientInitRan"));
        assertEquals("true", firstRun.report().getProperty("nestedLoaded"));
        assertEquals("nested-ok", firstRun.report().getProperty("nestedValue"));
        assertEquals("true", firstRun.report().getProperty("assetFound"));
        assertEquals("mixin-applied-0.1.11", firstRun.report().getProperty("mixinGreeting"));
        assertEquals(1, jarDownloads.get());

        KnotRunResult cachedRun = runKnot(gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic");
        assertEquals(0, cachedRun.exitCode(), cachedRun.output());
        assertEquals("0.1.11", cachedRun.report().getProperty("gsmVersion"));
        assertEquals("mixin-applied-0.1.11", cachedRun.report().getProperty("mixinGreeting"));
        assertEquals(1, jarDownloads.get());

        byte[] gsm12 = TestModJarBuilder.buildSyntheticGsmJar(tempDir.resolve("build"), dummyGameJar, "0.1.12");
        publishRelease("v0.1.12", "gsm-26.2-0.1.12.jar", gsm12);

        KnotRunResult updatedRun = runKnot(gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic");
        assertEquals(0, updatedRun.exitCode(), updatedRun.output());
        assertEquals("0.1.12", updatedRun.report().getProperty("gsmVersion"));
        assertEquals("mixin-applied-0.1.12", updatedRun.report().getProperty("mixinGreeting"));
        assertEquals(2, jarDownloads.get());
        assertFalse(Files.exists(gameDir.resolve("gsm/loader/gsm-26.2-0.1.11.jar")));
        assertTrue(Files.exists(gameDir.resolve("gsm/loader/gsm-26.2-0.1.12.jar")));
    }

    @Test
    void reportsNewerLoaderWhileHotReloadIsDisabled(@TempDir Path tempDir) throws Exception {
        server.createContext("/loader/releases/latest", exchange -> {
            exchange.getResponseHeaders().add("Location", baseUri + "/loader/releases/tag/v99.0.0");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(tempDir.resolve("build"));
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));
        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", TestModJarBuilder.buildSyntheticGsmJar(tempDir.resolve("build"), dummyGameJar, "0.1.11"));

        KnotRunResult run = runKnot(defaultJavaBin(), gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic",
            List.of("-Dhotreload.disable=true", "-Dgsm.test.waitMillis=7000"));
        assertEquals(0, run.exitCode(), run.output());
        assertTrue(run.output().contains("gsm-loader update check: available 99.0.0 (you have "), run.output());
        assertFalse(run.output().contains("gsm update check:"), run.output());
    }

    @Test
    void skipsInjectionWhenGsmAlreadyExistsInModsFolder(@TempDir Path tempDir) throws Exception {
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(tempDir.resolve("build"));
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));

        byte[] manualGsm = TestModJarBuilder.buildSyntheticGsmJar(tempDir.resolve("build"), dummyGameJar, "0.1.10");
        Files.write(modsDir.resolve("gsm-26.2-0.1.10.jar"), manualGsm);

        byte[] remoteGsm = TestModJarBuilder.buildSyntheticGsmJar(tempDir.resolve("build"), dummyGameJar, "0.1.11");
        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", remoteGsm);

        KnotRunResult run = runKnot(gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic");
        assertEquals(0, run.exitCode(), run.output());
        assertEquals("0.1.10", run.report().getProperty("gsmVersion"));
        assertEquals("mixin-applied-0.1.10", run.report().getProperty("mixinGreeting"));
        assertEquals(0, jarDownloads.get());
    }

    @Test
    void failsCleanlyWhenRequiredGsmDependencyIsMissing(@TempDir Path tempDir) throws Exception {
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(tempDir.resolve("build"));
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));

        byte[] gsm11 = TestModJarBuilder.buildSyntheticGsmJar(tempDir.resolve("build"), dummyGameJar, "0.1.11");
        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", gsm11);

        KnotRunResult run = runKnot(gameDir, dummyGameJar, "26.2", "fabric-api=0.161.0+26.2", "synthetic");
        assertNotEquals(0, run.exitCode(), "Expected launch to fail when fabric-language-kotlin is missing");
        assertTrue(run.output().contains("fabric-language-kotlin"), run.output());
    }

    @Test
    void coexistsCleanlyWithOtherModsAdaptersMixinsAccessWidenersAndSharedNestedJars(@TempDir Path tempDir) throws Exception {
        Path buildDir = tempDir.resolve("build");
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(buildDir);
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));
        Files.write(modsDir.resolve("alpha-mod-1.0.0.jar"), TestModJarBuilder.buildCompanionAlphaMod(buildDir, dummyGameJar));
        Files.write(modsDir.resolve("zebra-mod-1.0.0.jar"), TestModJarBuilder.buildCompanionZebraMod(buildDir, dummyGameJar));

        byte[] gsm10 = TestModJarBuilder.buildSyntheticGsmJar(buildDir, dummyGameJar, "0.1.10");
        publishRelease("v0.1.10", "gsm-26.2-0.1.10.jar", gsm10);

        KnotRunResult run1 = runKnot(gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic");
        assertEquals(0, run1.exitCode(), run1.output());
        assertEquals("true", run1.report().getProperty("gsmLoaded"), run1.report().toString());
        assertEquals("0.1.10", run1.report().getProperty("gsmVersion"), run1.report().toString());
        assertEquals("mixin-applied-0.1.10", run1.report().getProperty("mixinGreeting"), run1.report().toString());
        assertEquals("true", run1.report().getProperty("alphaPreLaunch"), run1.report().toString());
        assertEquals("true", run1.report().getProperty("alphaClient"), run1.report().toString());
        assertEquals("widened-ok", run1.report().getProperty("alphaWidened"), run1.report().toString());
        assertEquals("alpha-asset-ok", run1.report().getProperty("alphaAsset"), run1.report().toString());
        assertEquals("true", run1.report().getProperty("zebraPreLaunch"), run1.report().toString());
        assertEquals("true", run1.report().getProperty("zebraClient"), run1.report().toString());
        assertEquals("true", run1.report().getProperty("zebraSeesGsm"), run1.report().toString());
        assertEquals("2.0.0", run1.report().getProperty("nestedVersion"), run1.report().toString());
        assertEquals("nested-v2-from-alpha", run1.report().getProperty("nestedValue"), run1.report().toString());
        assertEquals("false", run1.report().getProperty("duplicateModIds"), run1.report().toString());
        assertEquals("true", run1.report().getProperty("allModRootsOk"), run1.report().toString());
        String chain1 = run1.report().getProperty("mixinChain");
        assertTrue(chain1.contains("+alpha") && chain1.contains("+zebra"), "Both companion mixins should apply: " + chain1);

        byte[] gsm11 = TestModJarBuilder.buildSyntheticGsmJar(buildDir, dummyGameJar, "0.1.11");
        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", gsm11);

        KnotRunResult run2 = runKnot(gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic");
        assertEquals(0, run2.exitCode(), run2.output());
        assertEquals("0.1.11", run2.report().getProperty("gsmVersion"), run2.report().toString());
        assertEquals("mixin-applied-0.1.11", run2.report().getProperty("mixinGreeting"), run2.report().toString());
        assertEquals("widened-ok", run2.report().getProperty("alphaWidened"), run2.report().toString());
        assertEquals("2.0.0", run2.report().getProperty("nestedVersion"), run2.report().toString());
        assertEquals("false", run2.report().getProperty("duplicateModIds"), run2.report().toString());
    }

    @Test
    void detectsReverseBreaksConflictDeclaredByAnotherMod(@TempDir Path tempDir) throws Exception {
        Path buildDir = tempDir.resolve("build");
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(buildDir);
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));
        Files.write(modsDir.resolve("breaks-old-gsm-1.0.0.jar"), TestModJarBuilder.buildBreaksGsmMod("<0.1.12"));

        byte[] gsm11 = TestModJarBuilder.buildSyntheticGsmJar(buildDir, dummyGameJar, "0.1.11");
        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", gsm11);

        KnotRunResult blocked = runKnot(gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic");
        assertNotEquals(0, blocked.exitCode(), "Expected launch to fail when another mod breaks gsm <0.1.12");
        assertTrue(blocked.output().contains("breaks-old-gsm") && blocked.output().contains("conflicts with gsm"), blocked.output());

        byte[] gsm12 = TestModJarBuilder.buildSyntheticGsmJar(buildDir, dummyGameJar, "0.1.12");
        publishRelease("v0.1.12", "gsm-26.2-0.1.12.jar", gsm12);

        KnotRunResult allowed = runKnot(gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic");
        assertEquals(0, allowed.exitCode(), allowed.output());
        assertEquals("0.1.12", allowed.report().getProperty("gsmVersion"));
    }

    @Test
    void enforcesMinecraftVersionRangeOnPatchVersionFallback(@TempDir Path tempDir) throws Exception {
        Path buildDir = tempDir.resolve("build");
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(buildDir);
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));

        byte[] compatJar = TestModJarBuilder.buildSyntheticGsmJar(buildDir, dummyGameJar, "0.1.11", ">=26.2 <26.3");
        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", compatJar);

        KnotRunResult ok = runKnot(gameDir, dummyGameJar, "26.2.1", DEFAULT_EXTRA_MODS, "synthetic");
        assertEquals(0, ok.exitCode(), ok.output());
        assertEquals("0.1.11", ok.report().getProperty("gsmVersion"));
        assertEquals("mixin-applied-0.1.11", ok.report().getProperty("mixinGreeting"));

        byte[] strictJar = TestModJarBuilder.buildSyntheticGsmJar(buildDir, dummyGameJar, "0.1.12", "26.2");
        publishRelease("v0.1.12", "gsm-26.2-0.1.12.jar", strictJar);

        KnotRunResult rejected = runKnot(gameDir, dummyGameJar, "26.2.1", DEFAULT_EXTRA_MODS, "synthetic");
        assertNotEquals(0, rejected.exitCode(), "Expected strict minecraft=26.2 pin to fail on 26.2.1");
        assertTrue(rejected.output().contains("requires minecraft") && rejected.output().contains("26.2.1"), rejected.output());
    }

    @Test
    void respectsSkipOfflineAndDisableModIdsProperties(@TempDir Path tempDir) throws Exception {
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(tempDir.resolve("build"));
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));

        byte[] gsm11 = TestModJarBuilder.buildSyntheticGsmJar(tempDir.resolve("build"), dummyGameJar, "0.1.11");
        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", gsm11);

        KnotRunResult skipped = runKnot(defaultJavaBin(), gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic", List.of("-Dgsm.loader.skip=true"));
        assertEquals(0, skipped.exitCode(), skipped.output());
        assertEquals("false", skipped.report().getProperty("gsmLoaded"));
        assertEquals("vanilla", skipped.report().getProperty("mixinGreeting"));
        assertEquals(0, jarDownloads.get());

        KnotRunResult disabled = runKnot(defaultJavaBin(), gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic", List.of("-Dfabric.debug.disableModIds=gsm"));
        assertEquals(0, disabled.exitCode(), disabled.output());
        assertEquals("false", disabled.report().getProperty("gsmLoaded"));
        assertEquals(0, jarDownloads.get());

        KnotRunResult seeded = runKnot(defaultJavaBin(), gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic", List.of());
        assertEquals(0, seeded.exitCode(), seeded.output());
        assertEquals("mixin-applied-0.1.11", seeded.report().getProperty("mixinGreeting"));
        assertEquals(1, jarDownloads.get());

        server.stop(0);
        server = null;

        KnotRunResult offline = runKnot(defaultJavaBin(), gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "synthetic", List.of("-Dgsm.loader.offline=true"));
        assertEquals(0, offline.exitCode(), offline.output());
        assertEquals("true", offline.report().getProperty("gsmLoaded"));
        assertEquals("0.1.11", offline.report().getProperty("gsmVersion"));
        assertEquals("mixin-applied-0.1.11", offline.report().getProperty("mixinGreeting"));
    }

    @Test
    void loadsRealGsmJarWhenConfigured(@TempDir Path tempDir) throws Exception {
        String realJarProp = System.getProperty("gsm.loader.realGsmJar");
        org.junit.jupiter.api.Assumptions.assumeTrue(realJarProp != null && !realJarProp.isBlank());
        Path realGsmJar = Path.of(realJarProp);
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(realGsmJar));

        String javaBin = System.getProperty("gsm.loader.java25Bin", defaultJavaBin());
        String realMcJar = System.getProperty("gsm.loader.realMcJar");

        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(tempDir.resolve("build"));
        Path gameDir = tempDir.resolve("game");
        Path modsDir = gameDir.resolve("mods");
        Files.createDirectories(modsDir);
        Files.copy(builtLoaderJar(), modsDir.resolve("gsm-loader-0.1.0.jar"));

        byte[] realBytes = Files.readAllBytes(realGsmJar);
        JarVerifier.ModIdentity identity = JarVerifier.verifyModJar(realGsmJar, null);
        String tag = "v" + identity.version();
        String fileName = "gsm-26.2-" + identity.version() + ".jar";
        publishRelease(tag, fileName, realBytes);

        List<String> extraProps = new ArrayList<>();
        if (realMcJar != null && !realMcJar.isBlank()) {
            extraProps.add("-Dgsm.test.extraGameJar=" + realMcJar);
        }

        KnotRunResult run = runKnot(javaBin, gameDir, dummyGameJar, "26.2", DEFAULT_EXTRA_MODS, "real-gsm", extraProps);
        assertTrue(run.output().contains("loaded gsm " + identity.version() + " (+2 nested)"), run.output());
        if (realMcJar != null && !realMcJar.isBlank()) {
            assertEquals(0, run.exitCode(), run.output());
            assertEquals("true", run.report().getProperty("gsmLoaded"), run.report().toString());
            assertEquals(identity.version(), run.report().getProperty("gsmVersion"), run.report().toString());
            assertEquals("true", run.report().getProperty("preLaunchRegistered"), run.report().toString());
            assertEquals("true", run.report().getProperty("clientRegistered"), run.report().toString());
            assertEquals("true", run.report().getProperty("skijaSharedLoaded"), run.report().toString());
            assertEquals("true", run.report().getProperty("skijaTypesLoaded"), run.report().toString());
            assertEquals("io.github.humbleui.types.Rect", run.report().getProperty("skijaRectClass"), run.report().toString());
            assertEquals("true", run.report().getProperty("assetFound"), run.report().toString());
            assertEquals("true", run.report().getProperty("gsmMixinDeclared"), run.report().toString());
        } else {
            assertTrue(run.output().contains("gsm.mixins.json:SkijaGuiMixin from mod gsm"), run.output());
        }
    }

    @Test
    void resolvesLiveGitHubReleaseWhenEnabled(@TempDir Path cacheDir) {
        org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("gsm.loader.liveGitHub"));
        ReleaseConfig config = ReleaseConfig.production("0.1.0");
        ReleaseUpdater updater = new ReleaseUpdater(new ReleaseHttpClient(config), new ReleaseCache(cacheDir));

        ResolvedJar jar262 = updater.resolve("26.2", false);
        assertFalse(jar262.fromCache());
        assertTrue(Files.isRegularFile(jar262.jarPath()));

        ResolvedJar jar262Cached = updater.resolve("26.2", false);
        assertTrue(jar262Cached.fromCache());
        assertEquals(jar262.jarPath(), jar262Cached.jarPath());

        ResolvedJar jar263 = updater.resolve("26.3", false);
        assertFalse(jar263.fromCache());
        assertTrue(Files.isRegularFile(jar263.jarPath()));

        ResolvedJar jar263Cached = updater.resolve("26.3", false);
        assertTrue(jar263Cached.fromCache());
        assertEquals(jar263.jarPath(), jar263Cached.jarPath());
    }

    @Test
    void upgradesAcrossOldAndNewRealReleasesAlongsideRealMods(@TempDir Path tempDir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Boolean.getBoolean("gsm.loader.liveMatrix"));
        String javaBin = System.getProperty("gsm.loader.java25Bin", defaultJavaBin());
        Path mc262Jar = Path.of(System.getProperty("gsm.loader.mc262Jar"));
        Path mc263Jar = Path.of(System.getProperty("gsm.loader.mc263Jar"));
        Path fapi262 = Path.of(System.getProperty("gsm.loader.fabricApi262Jar"));
        Path fapi263 = Path.of(System.getProperty("gsm.loader.fabricApi263Jar"));
        Path flkJar = Path.of(System.getProperty("gsm.loader.flkJar"));
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(mc262Jar) && Files.isRegularFile(mc263Jar));
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(fapi262) && Files.isRegularFile(fapi263) && Files.isRegularFile(flkJar));

        ReleaseHttpClient github = new ReleaseHttpClient(ReleaseConfig.production("0.1.0"));
        Path downloadedDir = tempDir.resolve("github-downloads");
        Files.createDirectories(downloadedDir);

        Path gsm262v9 = downloadVerifiedRealRelease(github, downloadedDir, "v0.1.9", "gsm-26.2-0.1.9.jar");
        Path gsm262v10 = downloadVerifiedRealRelease(github, downloadedDir, "v0.1.10", "gsm-26.2-0.1.10.jar");
        Path gsm262v11 = downloadVerifiedRealRelease(github, downloadedDir, "v0.1.11", "gsm-26.2-0.1.11.jar");
        Path gsm263v10 = downloadVerifiedRealRelease(github, downloadedDir, "v0.1.10", "gsm-26.3-0.1.10.jar");
        Path gsm263v11 = downloadVerifiedRealRelease(github, downloadedDir, "v0.1.11", "gsm-26.3-0.1.11.jar");

        Path buildDir = tempDir.resolve("build");
        Path dummyGameJar = TestModJarBuilder.buildDummyGameJar(buildDir);
        byte[] alphaMod = TestModJarBuilder.buildCompanionAlphaMod(buildDir, dummyGameJar);
        byte[] zebraMod = TestModJarBuilder.buildCompanionZebraMod(buildDir, dummyGameJar);

        Path game262 = tempDir.resolve("game-26.2");
        Path mods262 = game262.resolve("mods");
        Files.createDirectories(mods262);
        Files.copy(builtLoaderJar(), mods262.resolve("gsm-loader-0.1.0.jar"));
        Files.copy(fapi262, mods262.resolve(fapi262.getFileName()));
        Files.copy(flkJar, mods262.resolve(flkJar.getFileName()));
        Files.write(mods262.resolve("alpha-mod-1.0.0.jar"), alphaMod);
        Files.write(mods262.resolve("zebra-mod-1.0.0.jar"), zebraMod);

        List<String> mc262Args = List.of("-Dgsm.test.extraGameJar=" + mc262Jar);
        publishRelease("v0.1.9", "gsm-26.2-0.1.9.jar", Files.readAllBytes(gsm262v9));
        KnotRunResult r262v9 = runKnot(javaBin, game262, dummyGameJar, "26.2", "", "real-gsm", mc262Args);
        assertRealModpackBoot(r262v9, "0.1.9");

        publishRelease("v0.1.10", "gsm-26.2-0.1.10.jar", Files.readAllBytes(gsm262v10));
        KnotRunResult r262v10 = runKnot(javaBin, game262, dummyGameJar, "26.2", "", "real-gsm", mc262Args);
        assertRealModpackBoot(r262v10, "0.1.10");
        assertFalse(Files.exists(game262.resolve("gsm/loader/gsm-26.2-0.1.9.jar")));

        publishRelease("v0.1.11", "gsm-26.2-0.1.11.jar", Files.readAllBytes(gsm262v11));
        KnotRunResult r262v11 = runKnot(javaBin, game262, dummyGameJar, "26.2", "", "real-gsm", mc262Args);
        assertRealModpackBoot(r262v11, "0.1.11");
        assertFalse(Files.exists(game262.resolve("gsm/loader/gsm-26.2-0.1.10.jar")));

        KnotRunResult r262Offline = runKnot(
            javaBin,
            game262,
            dummyGameJar,
            "26.2",
            "",
            "real-gsm",
            List.of("-Dgsm.test.extraGameJar=" + mc262Jar, "-Dgsm.loader.offline=true")
        );
        assertRealModpackBoot(r262Offline, "0.1.11");

        Path game263 = tempDir.resolve("game-26.3");
        Path mods263 = game263.resolve("mods");
        Files.createDirectories(mods263);
        Files.copy(builtLoaderJar(), mods263.resolve("gsm-loader-0.1.0.jar"));
        Files.copy(fapi263, mods263.resolve(fapi263.getFileName()));
        Files.copy(flkJar, mods263.resolve(flkJar.getFileName()));
        Files.write(mods263.resolve("alpha-mod-1.0.0.jar"), alphaMod);
        Files.write(mods263.resolve("zebra-mod-1.0.0.jar"), zebraMod);

        List<String> mc263Args = List.of("-Dgsm.test.extraGameJar=" + mc263Jar);
        publishRelease("v0.1.10", "gsm-26.3-0.1.10.jar", Files.readAllBytes(gsm263v10));
        KnotRunResult r263v10 = runKnot(javaBin, game263, dummyGameJar, "26.3", "", "real-gsm", mc263Args);
        assertRealModpackBoot(r263v10, "0.1.10");

        publishRelease("v0.1.11", "gsm-26.3-0.1.11.jar", Files.readAllBytes(gsm263v11));
        KnotRunResult r263v11 = runKnot(javaBin, game263, dummyGameJar, "26.3", "", "real-gsm", mc263Args);
        assertRealModpackBoot(r263v11, "0.1.11");
        assertFalse(Files.exists(game263.resolve("gsm/loader/gsm-26.3-0.1.10.jar")));
    }

    private static Path downloadVerifiedRealRelease(ReleaseHttpClient github, Path dir, String tag, String fileName) throws IOException {
        Map<String, String> sums = ChecksumParser.parse(github.fetchChecksums(tag));
        String expectedSha = sums.get(fileName);
        assertTrue(JarVerifier.isValidSha256(expectedSha), "Missing checksum for " + tag + "/" + fileName);
        Path target = dir.resolve(tag + "-" + fileName);
        String actualSha = github.downloadToPart(github.releaseAssetUri(tag, fileName), target, ReleaseHttpClient.MAX_JAR_BYTES);
        JarVerifier.verifySha256(actualSha, expectedSha);
        JarVerifier.verifyModJar(target, AssetSelector.extractModVersion(tag));
        return target;
    }

    private static void assertRealModpackBoot(KnotRunResult run, String expectedGsmVersion) {
        assertEquals(0, run.exitCode(), run.output());
        assertEquals("true", run.report().getProperty("gsmLoaded"), run.report().toString());
        assertEquals(expectedGsmVersion, run.report().getProperty("gsmVersion"), run.report().toString());
        assertEquals("true", run.report().getProperty("preLaunchRegistered"), run.report().toString());
        assertEquals("true", run.report().getProperty("clientRegistered"), run.report().toString());
        assertEquals("true", run.report().getProperty("skijaSharedLoaded"), run.report().toString());
        assertEquals("true", run.report().getProperty("skijaTypesLoaded"), run.report().toString());
        assertEquals("io.github.humbleui.types.Rect", run.report().getProperty("skijaRectClass"), run.report().toString());
        assertEquals("true", run.report().getProperty("assetFound"), run.report().toString());
        assertEquals("true", run.report().getProperty("gsmMixinDeclared"), run.report().toString());
        assertEquals("false", run.report().getProperty("duplicateModIds"), run.report().toString());
        assertEquals("true", run.report().getProperty("alphaPreLaunch"), run.report().toString());
        assertEquals("true", run.report().getProperty("zebraPreLaunch"), run.report().toString());
        String chain = run.report().getProperty("mixinChain");
        assertTrue(chain.contains("+alpha") && chain.contains("+zebra"), "Companion mixins should apply: " + chain);
        int totalMods = Integer.parseInt(run.report().getProperty("totalMods", "0"));
        assertTrue(totalMods >= 40, "Expected full Fabric API + FLK + GSM + companion mod set, got " + totalMods);
    }

    private void publishRelease(String tag, String fileName, byte[] jarBytes) {
        latestTag.set(tag);
        downloads.put("/releases/download/" + tag + "/" + fileName, jarBytes);
        checksums.set(sha256(jarBytes) + "  " + fileName + "\n");
    }

    private static String defaultJavaBin() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private KnotRunResult runKnot(Path gameDir, Path dummyGameJar, String mcVersion, String extraMods, String mode) throws Exception {
        return runKnot(defaultJavaBin(), gameDir, dummyGameJar, mcVersion, extraMods, mode, List.of());
    }

    private KnotRunResult runKnot(String javaBin, Path gameDir, Path dummyGameJar, String mcVersion, String extraMods, String mode, List<String> extraJvmArgs) throws Exception {
        Path resultFile = gameDir.resolve("test-result-" + System.nanoTime() + ".properties");

        List<String> command = new ArrayList<>();
        command.add(javaBin);
        command.add("-Dfabric.skipMcProvider=true");
        command.add("-Dfabric.development=false");
        command.add("-Dgsm.loader.testBaseUrl=" + baseUri);
        command.add("-Dgsm.test.gameDir=" + gameDir.toAbsolutePath());
        command.add("-Dgsm.test.gameJar=" + dummyGameJar.toAbsolutePath());
        command.add("-Dgsm.test.mcVersion=" + mcVersion);
        command.add("-Dgsm.test.extraMods=" + extraMods);
        command.add("-Dgsm.test.mode=" + mode);
        command.add("-Dgsm.test.resultFile=" + resultFile.toAbsolutePath());
        command.addAll(extraJvmArgs);
        command.add("-cp");
        command.add(childClasspath());
        command.add("net.fabricmc.loader.impl.launch.knot.KnotClient");

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(gameDir.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Knot child process timed out:\n" + output);
        Properties report = new Properties();
        if (Files.isRegularFile(resultFile)) {
            try (InputStream in = Files.newInputStream(resultFile)) {
                report.load(in);
            }
        }
        return new KnotRunResult(process.exitValue(), output, report);
    }

    private static String childClasspath() {
        String raw = System.getProperty("java.class.path");
        String sep = java.io.File.pathSeparator;
        List<String> filtered = new ArrayList<>();
        for (String entry : raw.split(java.util.regex.Pattern.quote(sep))) {
            Path p = Path.of(entry).toAbsolutePath().normalize();
            String normalized = p.toString().replace('\\', '/');
            if (normalized.endsWith("/build/classes/java/main")
                || normalized.endsWith("/build/resources/main")) {
                continue;
            }
            filtered.add(entry);
        }
        return String.join(sep, filtered);
    }

    private static Path builtLoaderJar() {
        String path = System.getProperty("gsm.loader.builtJar");
        assertTrue(path != null && !path.isBlank(), "gsm.loader.builtJar system property not set");
        Path jar = Path.of(path);
        assertTrue(Files.isRegularFile(jar), "Built loader jar missing: " + jar);
        return jar;
    }

    private static String sha256(byte[] data) {
        var digest = JarVerifier.newSha256();
        digest.update(data);
        return HexFormat.of().formatHex(digest.digest());
    }

    private record KnotRunResult(int exitCode, String output, Properties report) {}
}
