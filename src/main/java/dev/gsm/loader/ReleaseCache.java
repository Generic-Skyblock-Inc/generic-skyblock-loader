package dev.gsm.loader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import net.fabricmc.loader.api.SemanticVersion;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;

final class ReleaseCache {
    private static final Duration STALE_PART_AGE = Duration.ofMinutes(10);

    record CacheState(String tag, String version, String fileName, String sha256, String mcVersion) {}

    private final Path cacheDir;

    ReleaseCache(Path cacheDir) {
        this.cacheDir = cacheDir.toAbsolutePath().normalize();
    }

    Path cacheDir() {
        return cacheDir;
    }

    Path processedModsDir() {
        return cacheDir.resolve("processedMods");
    }

    Optional<CacheState> readState(String mcVersion) {
        Path stateFile = stateFile(mcVersion);
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        Properties props = new Properties();
        try (InputStream input = Files.newInputStream(stateFile)) {
            props.load(input);
        } catch (IOException | IllegalArgumentException e) {
            LoaderLog.warn("could not read loader cache state, ignoring it", e);
            return Optional.empty();
        }
        String tag = props.getProperty("tag");
        String version = props.getProperty("version");
        String fileName = props.getProperty("file");
        String sha256 = props.getProperty("sha256");
        String storedMc = props.getProperty("mcVersion");
        if (tag == null || version == null || fileName == null || sha256 == null || storedMc == null) {
            return Optional.empty();
        }
        if (!ChecksumParser.isSafeFileName(fileName) || !JarVerifier.isValidSha256(sha256)) {
            return Optional.empty();
        }
        return Optional.of(new CacheState(tag, version, fileName, sha256, storedMc));
    }

    Optional<ResolvedJar> verifyStateJar(CacheState state) {
        Path jar = resolveSafeChild(state.fileName());
        if (jar == null || !Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            String actualSha = JarVerifier.sha256(jar);
            JarVerifier.verifySha256(actualSha, state.sha256());
            JarVerifier.ModIdentity identity = JarVerifier.verifyModJar(jar, state.version());
            return Optional.of(new ResolvedJar(jar, identity.version(), state.tag(), actualSha, true));
        } catch (IOException e) {
            LoaderLog.warn("cached gsm jar %s failed verification: %s", state.fileName(), e.getMessage());
            return Optional.empty();
        }
    }

    Optional<ResolvedJar> verifyExpectedFile(String localFileName, String expectedSha256, String tag, String expectedVersion) {
        Path jar = resolveSafeChild(localFileName);
        if (jar == null || !Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            String actualSha = JarVerifier.sha256(jar);
            JarVerifier.verifySha256(actualSha, expectedSha256);
            JarVerifier.ModIdentity identity = JarVerifier.verifyModJar(jar, expectedVersion);
            return Optional.of(new ResolvedJar(jar, identity.version(), tag, actualSha, true));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    Optional<ResolvedJar> findBestCachedFallback(String mcVersion) {
        Optional<CacheState> state = readState(mcVersion);
        if (state.isPresent()) {
            Optional<ResolvedJar> verified = verifyStateJar(state.get());
            if (verified.isPresent()) {
                return verified;
            }
        }
        if (!Files.isDirectory(cacheDir, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        String prefix = "gsm-" + AssetSelector.sanitizeSegment(mcVersion) + "-";
        ResolvedJar best = null;
        Version bestVersion = null;
        try (Stream<Path> files = Files.list(cacheDir)) {
            for (Path candidate : (Iterable<Path>) files::iterator) {
                String name = candidate.getFileName().toString();
                if (!name.startsWith(prefix) || !name.endsWith(".jar")) {
                    continue;
                }
                if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                try {
                    JarVerifier.ModIdentity identity = JarVerifier.verifyModJar(candidate, null);
                    Version parsed = SemanticVersion.parse(identity.version());
                    if (bestVersion == null || parsed.compareTo(bestVersion) > 0) {
                        String sha = JarVerifier.sha256(candidate);
                        bestVersion = parsed;
                        best = new ResolvedJar(candidate, identity.version(), "v" + identity.version(), sha, true);
                    }
                } catch (IOException | VersionParsingException ignored) {
                }
            }
        } catch (IOException e) {
            LoaderLog.warn("could not scan loader cache directory", e);
        }
        return Optional.ofNullable(best);
    }

    Path newPartFile(String targetFileName) throws IOException {
        Files.createDirectories(cacheDir);
        String unique = targetFileName + "." + ProcessHandle.current().pid() + "-" + UUID.randomUUID().toString().substring(0, 8) + ".part";
        Path part = resolveSafeChild(unique);
        if (part == null) {
            throw new IOException("Invalid part file name: " + targetFileName);
        }
        return part;
    }

    Path commitJar(Path partFile, String localFileName, CacheState state) throws IOException {
        Path target = store(partFile, localFileName);
        writeState(state);
        cleanupOldFiles(state.mcVersion(), Set.of(localFileName));
        return target;
    }

    Path store(Path partFile, String localFileName) throws IOException {
        Files.createDirectories(cacheDir);
        Path target = resolveSafeChild(localFileName);
        if (target == null) {
            throw new IOException("Invalid target file name: " + localFileName);
        }
        moveReplacing(partFile, target);
        return target;
    }

    void writeState(CacheState state) throws IOException {
        Files.createDirectories(cacheDir);
        Path stateFile = stateFile(state.mcVersion());
        Path tmp = resolveSafeChild(stateFile.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
        if (tmp == null) {
            throw new IOException("Invalid state temp path");
        }
        Properties props = new Properties();
        props.setProperty("tag", state.tag());
        props.setProperty("version", state.version());
        props.setProperty("file", state.fileName());
        props.setProperty("sha256", state.sha256());
        props.setProperty("mcVersion", state.mcVersion());
        try {
            try (OutputStream output = Files.newOutputStream(tmp)) {
                props.store(output, null);
            }
            moveReplacing(tmp, stateFile);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    void cleanupOldFiles(String mcVersion, Set<String> keepFileNames) {
        if (!Files.isDirectory(cacheDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        String jarPrefix = "gsm-" + AssetSelector.sanitizeSegment(mcVersion) + "-";
        Instant cutoff = Instant.now().minus(STALE_PART_AGE);
        try (Stream<Path> files = Files.list(cacheDir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String name = file.getFileName().toString();
                boolean oldJar = name.startsWith(jarPrefix) && name.endsWith(".jar") && !keepFileNames.contains(name);
                boolean staleTemp = (name.endsWith(".part") || name.endsWith(".tmp"))
                    && isOlderThan(file, cutoff);
                if (oldJar || staleTemp) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private Path stateFile(String mcVersion) {
        return cacheDir.resolve("state-" + AssetSelector.sanitizeSegment(mcVersion) + ".properties");
    }

    private Path resolveSafeChild(String fileName) {
        if (!ChecksumParser.isSafeFileName(fileName)) {
            return null;
        }
        Path resolved = cacheDir.resolve(fileName).normalize();
        return resolved.getParent() != null && resolved.getParent().equals(cacheDir) ? resolved : null;
    }

    private static boolean isOlderThan(Path file, Instant cutoff) {
        try {
            return Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff);
        } catch (IOException e) {
            return false;
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
