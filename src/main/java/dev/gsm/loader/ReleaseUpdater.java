package dev.gsm.loader;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import javax.net.ssl.SSLException;

final class ReleaseUpdater {
    static final class UnsupportedMinecraftException extends IOException {
        UnsupportedMinecraftException(String message) {
            super(message);
        }
    }

    private final ReleaseHttpClient http;
    private final ReleaseCache cache;

    ReleaseUpdater(ReleaseHttpClient http, ReleaseCache cache) {
        this.http = http;
        this.cache = cache;
    }

    ResolvedJar resolve(String mcVersion, boolean offline) {
        if (offline) {
            return cache.findBestCachedFallback(mcVersion).orElseThrow(() ->
                new LoaderException("gsm-loader offline mode is set and no cached gsm jar exists for minecraft " + mcVersion)
            );
        }

        Optional<ReleaseCache.CacheState> initialState = cache.readState(mcVersion);
        CompletableFuture<Optional<ResolvedJar>> preVerifiedCache = initialState.isPresent()
            ? CompletableFuture.supplyAsync(() -> cache.verifyStateJar(initialState.get()))
            : CompletableFuture.completedFuture(Optional.empty());

        IOException primaryFailure;
        try {
            return resolveViaReleaseRedirect(mcVersion, initialState, preVerifiedCache);
        } catch (UnsupportedMinecraftException unsupported) {
            return fallbackOrThrowUnsupported(mcVersion, preVerifiedCache, unsupported);
        } catch (IOException failure) {
            primaryFailure = failure;
            if (isUnreachableNetworkError(failure)) {
                Optional<ResolvedJar> cached = resolveFallbackCache(mcVersion, preVerifiedCache);
                if (cached.isPresent()) {
                    LoaderLog.warn(
                        "github unreachable (%s), loading cached gsm %s",
                        failure.getMessage(),
                        cached.get().version()
                    );
                    return cached.get();
                }
            }
            LoaderLog.warn("primary release check failed, trying github api fallback: %s", failure.getMessage());
        }

        try {
            return resolveViaGitHubApi(mcVersion, initialState, preVerifiedCache);
        } catch (UnsupportedMinecraftException unsupported) {
            return fallbackOrThrowUnsupported(mcVersion, preVerifiedCache, unsupported);
        } catch (IOException fallbackFailure) {
            fallbackFailure.addSuppressed(primaryFailure);
            Optional<ResolvedJar> cached = resolveFallbackCache(mcVersion, preVerifiedCache);
            if (cached.isPresent()) {
                LoaderLog.warn(
                    "could not check for gsm updates (%s), loading cached gsm %s",
                    fallbackFailure.getMessage(),
                    cached.get().version()
                );
                return cached.get();
            }
            throw new LoaderException(
                "could not download gsm for minecraft " + mcVersion + " and no cached jar is available: " + fallbackFailure.getMessage(),
                fallbackFailure
            );
        }
    }

    private ResolvedJar resolveViaReleaseRedirect(
        String mcVersion,
        Optional<ReleaseCache.CacheState> initialState,
        CompletableFuture<Optional<ResolvedJar>> preVerifiedCache
    ) throws IOException {
        String latestTag = http.resolveLatestTag();
        String modVersion = AssetSelector.extractModVersion(latestTag);

        Optional<ResolvedJar> upToDate = matchUpToDateCache(mcVersion, latestTag, modVersion, initialState, preVerifiedCache);
        if (upToDate.isPresent()) {
            return upToDate.get();
        }

        return ensureDownloaded(mcVersion, assetFromChecksums(latestTag, mcVersion), initialState);
    }

    private ReleaseAsset assetFromChecksums(String latestTag, String mcVersion) throws IOException {
        String modVersion = AssetSelector.extractModVersion(latestTag);
        String sumsText = http.fetchChecksums(latestTag);
        Map<String, String> checksums = ChecksumParser.parse(sumsText);
        if (checksums.isEmpty()) {
            throw new IOException("SHA256SUMS.txt contained no checksums");
        }
        String assetName = selectAssetOrThrow(checksums.keySet(), mcVersion, latestTag);
        String expectedSha = checksums.get(assetName);
        URI downloadUri = http.releaseAssetUri(latestTag, assetName);
        return new ReleaseAsset(latestTag, modVersion, assetName, downloadUri, expectedSha);
    }

    String latestVersion() throws IOException {
        try {
            return AssetSelector.extractModVersion(http.resolveLatestTag());
        } catch (IOException | IllegalArgumentException primary) {
            try {
                return AssetSelector.extractModVersion(stable(http.fetchGitHubApiLatest()).tag());
            } catch (IOException | IllegalArgumentException fallback) {
                IOException failure = new IOException(fallback.getMessage(), fallback);
                failure.addSuppressed(primary);
                throw failure;
            }
        }
    }

    ReleaseAsset latestAsset(String mcVersion) throws IOException {
        IOException primary;
        try {
            return assetFromChecksums(http.resolveLatestTag(), mcVersion);
        } catch (UnsupportedMinecraftException unsupported) {
            throw unsupported;
        } catch (IOException failure) {
            primary = failure;
        } catch (IllegalArgumentException invalid) {
            primary = new IOException(invalid.getMessage(), invalid);
        }
        try {
            return assetFromApi(stable(http.fetchGitHubApiLatest()), mcVersion);
        } catch (IOException fallback) {
            fallback.addSuppressed(primary);
            throw fallback;
        } catch (IllegalArgumentException invalid) {
            IOException failure = new IOException(invalid.getMessage(), invalid);
            failure.addSuppressed(primary);
            throw failure;
        }
    }

    ResolvedJar download(String mcVersion, ReleaseAsset asset) throws IOException {
        String localFileName = AssetSelector.localCacheFileName(mcVersion, asset.modVersion());
        Optional<ResolvedJar> existing = cache.verifyExpectedFile(localFileName, asset.sha256(), asset.tag(), asset.modVersion());
        if (existing.isPresent()) return existing.get();
        LoaderLog.info("downloading gsm %s for minecraft %s (%s)", asset.modVersion(), mcVersion, asset.fileName());
        Path partFile = cache.newPartFile(localFileName);
        try {
            String actualSha = http.downloadToPart(asset.downloadUri(), partFile, ReleaseHttpClient.MAX_JAR_BYTES);
            JarVerifier.verifySha256(actualSha, asset.sha256());
            JarVerifier.ModIdentity identity = JarVerifier.verifyModJar(partFile, asset.modVersion());
            return new ResolvedJar(cache.store(partFile, localFileName), identity.version(), asset.tag(), actualSha, false);
        } finally {
            Files.deleteIfExists(partFile);
        }
    }

    void promote(String mcVersion, ResolvedJar jar, Set<String> keep) throws IOException {
        String fileName = jar.jarPath().getFileName().toString();
        cache.writeState(new ReleaseCache.CacheState(jar.tag(), jar.version(), fileName, jar.sha256(), mcVersion));
        Set<String> kept = new HashSet<>(keep);
        kept.add(fileName);
        cache.cleanupOldFiles(mcVersion, kept);
        LoaderLog.info("gsm %s is staged for the next launch", jar.version());
    }

    private ResolvedJar resolveViaGitHubApi(
        String mcVersion,
        Optional<ReleaseCache.CacheState> initialState,
        CompletableFuture<Optional<ResolvedJar>> preVerifiedCache
    ) throws IOException {
        ReleaseHttpClient.ApiRelease release = stable(http.fetchGitHubApiLatest());
        String latestTag = release.tag();
        String modVersion = AssetSelector.extractModVersion(latestTag);

        Optional<ResolvedJar> upToDate = matchUpToDateCache(mcVersion, latestTag, modVersion, initialState, preVerifiedCache);
        if (upToDate.isPresent()) {
            return upToDate.get();
        }
        return ensureDownloaded(mcVersion, assetFromApi(release, mcVersion), initialState);
    }

    private static ReleaseHttpClient.ApiRelease stable(ReleaseHttpClient.ApiRelease release) throws IOException {
        if (release.draft() || release.prerelease()) {
            throw new IOException("latest github release " + release.tag() + " is not a stable release");
        }
        return release;
    }

    private ReleaseAsset assetFromApi(ReleaseHttpClient.ApiRelease release, String mcVersion) throws IOException {
        String latestTag = release.tag();
        String modVersion = AssetSelector.extractModVersion(latestTag);

        Map<String, ReleaseHttpClient.ApiAsset> assetsByName = new LinkedHashMap<>();
        ReleaseHttpClient.ApiAsset checksumsAsset = null;
        for (ReleaseHttpClient.ApiAsset asset : release.assets()) {
            if ("SHA256SUMS.txt".equals(asset.name())) {
                checksumsAsset = asset;
            } else if (AssetSelector.isValidAssetName(asset.name())) {
                assetsByName.put(asset.name(), asset);
            }
        }

        String assetName = selectAssetOrThrow(assetsByName.keySet(), mcVersion, latestTag);
        ReleaseHttpClient.ApiAsset selected = assetsByName.get(assetName);
        String expectedSha = selected.sha256();
        if (expectedSha == null && checksumsAsset != null) {
            String sumsText = http.fetchText(
                checksumsAsset.downloadUri(),
                http.downloadHosts(),
                ReleaseHttpClient.MAX_CHECKSUMS_BYTES,
                "text/plain"
            );
            expectedSha = ChecksumParser.parse(sumsText).get(assetName);
        }
        if (!JarVerifier.isValidSha256(expectedSha)) {
            throw new IOException("no valid sha-256 digest available for " + assetName);
        }
        return new ReleaseAsset(latestTag, modVersion, assetName, selected.downloadUri(), expectedSha);
    }

    private Optional<ResolvedJar> matchUpToDateCache(
        String mcVersion,
        String latestTag,
        String modVersion,
        Optional<ReleaseCache.CacheState> initialState,
        CompletableFuture<Optional<ResolvedJar>> preVerifiedCache
    ) {
        if (initialState.isEmpty()) {
            return Optional.empty();
        }
        ReleaseCache.CacheState state = initialState.get();
        if (!latestTag.equals(state.tag()) && !AssetSelector.isSameVersion(modVersion, state.version())) {
            return Optional.empty();
        }
        Optional<ResolvedJar> cached = preVerifiedCache.join();
        if (cached.isPresent()) {
            LoaderLog.info("gsm %s for minecraft %s is up to date", cached.get().version(), mcVersion);
            return cached;
        }
        return Optional.empty();
    }

    private ResolvedJar ensureDownloaded(String mcVersion, ReleaseAsset asset, Optional<ReleaseCache.CacheState> previousState) throws IOException {
        String localFileName = AssetSelector.localCacheFileName(mcVersion, asset.modVersion());
        Optional<ResolvedJar> existing = cache.verifyExpectedFile(localFileName, asset.sha256(), asset.tag(), asset.modVersion());
        if (existing.isPresent()) {
            cache.writeState(new ReleaseCache.CacheState(asset.tag(), existing.get().version(), localFileName, asset.sha256(), mcVersion));
            cache.cleanupOldFiles(mcVersion, Set.of(localFileName));
            LoaderLog.info("gsm %s for minecraft %s is already cached", existing.get().version(), mcVersion);
            return existing.get();
        }

        if (previousState.isPresent() && !AssetSelector.isSameVersion(asset.modVersion(), previousState.get().version())) {
            int cmp = AssetSelector.compareVersions(asset.modVersion(), previousState.get().version());
            if (cmp < 0) {
                LoaderLog.warn(
                    "latest gsm release %s is older than cached %s, switching to %s",
                    asset.modVersion(),
                    previousState.get().version(),
                    asset.modVersion()
                );
            } else {
                LoaderLog.info(
                    "updating gsm %s -> %s for minecraft %s (%s)",
                    previousState.get().version(),
                    asset.modVersion(),
                    mcVersion,
                    asset.fileName()
                );
            }
        } else {
            LoaderLog.info("downloading gsm %s for minecraft %s (%s)", asset.modVersion(), mcVersion, asset.fileName());
        }

        long startNanos = System.nanoTime();
        Path partFile = cache.newPartFile(localFileName);
        try {
            String actualSha = http.downloadToPart(asset.downloadUri(), partFile, ReleaseHttpClient.MAX_JAR_BYTES);
            JarVerifier.verifySha256(actualSha, asset.sha256());
            JarVerifier.ModIdentity identity = JarVerifier.verifyModJar(partFile, asset.modVersion());
            ReleaseCache.CacheState state = new ReleaseCache.CacheState(asset.tag(), identity.version(), localFileName, actualSha, mcVersion);
            Path committed = cache.commitJar(partFile, localFileName, state);
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            LoaderLog.info("updated gsm to %s in %d ms", identity.version(), elapsedMs);
            return new ResolvedJar(committed, identity.version(), asset.tag(), actualSha, false);
        } finally {
            Files.deleteIfExists(partFile);
        }
    }

    private ResolvedJar fallbackOrThrowUnsupported(
        String mcVersion,
        CompletableFuture<Optional<ResolvedJar>> preVerifiedCache,
        UnsupportedMinecraftException unsupported
    ) {
        Optional<ResolvedJar> cached = resolveFallbackCache(mcVersion, preVerifiedCache);
        if (cached.isPresent()) {
            LoaderLog.warn("%s; loading cached gsm %s", unsupported.getMessage(), cached.get().version());
            return cached.get();
        }
        throw new LoaderException(unsupported.getMessage());
    }

    private Optional<ResolvedJar> resolveFallbackCache(
        String mcVersion,
        CompletableFuture<Optional<ResolvedJar>> preVerifiedCache
    ) {
        Optional<ResolvedJar> pre = preVerifiedCache.join();
        if (pre.isPresent()) {
            return pre;
        }
        return cache.findBestCachedFallback(mcVersion);
    }

    private static boolean isUnreachableNetworkError(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof UnknownHostException
                || current instanceof ConnectException
                || current instanceof SocketTimeoutException
                || current instanceof NoRouteToHostException
                || current instanceof SSLException) {
                return true;
            }
        }
        return false;
    }

    private static String selectAssetOrThrow(Collection<String> assetNames, String mcVersion, String tag) throws UnsupportedMinecraftException {
        Optional<String> selected = AssetSelector.selectFileName(assetNames, mcVersion, tag);
        if (selected.isPresent()) {
            return selected.get();
        }
        List<String> available = AssetSelector.availableMinecraftVersions(assetNames);
        String suffix = available.isEmpty() ? "" : " (available: " + String.join(", ", available) + ")";
        throw new UnsupportedMinecraftException("no gsm release for minecraft " + mcVersion + " in " + tag + suffix);
    }
}
