package dev.gsm.loader;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.SemanticVersion;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;

final class AssetSelector {
    private static final Pattern TAG_PATTERN = Pattern.compile("^v?([0-9]+\\.[0-9]+\\.[0-9]+(?:[+-][0-9A-Za-z.-]+)?)$");
    private static final Pattern ASSET_PATTERN = Pattern.compile(
        "^gsm-([0-9]+(?:\\.[0-9]+)*)(?:-([0-9]+\\.[0-9]+\\.[0-9]+(?:[+-][0-9A-Za-z.-]+)?))?\\.jar$"
    );
    private static final Pattern MC_VERSION_PATTERN = Pattern.compile("^[0-9]+(?:\\.[0-9]+)*$");

    private AssetSelector() {}

    static String extractModVersion(String tag) {
        if (tag == null) {
            throw new IllegalArgumentException("Release tag is null");
        }
        Matcher matcher = TAG_PATTERN.matcher(tag.trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Invalid release tag: " + tag);
        }
        String version = matcher.group(1);
        parseSemanticVersion(version);
        return version;
    }

    static Version parseSemanticVersion(String version) {
        try {
            return SemanticVersion.parse(version);
        } catch (VersionParsingException e) {
            throw new IllegalArgumentException("Invalid semantic version: " + version, e);
        }
    }

    static int compareVersions(String a, String b) {
        return parseSemanticVersion(a).compareTo(parseSemanticVersion(b));
    }

    static boolean isSameVersion(String a, String b) {
        try {
            return compareVersions(a, b) == 0;
        } catch (IllegalArgumentException e) {
            return a != null && a.equals(b);
        }
    }

    static boolean isValidAssetName(String name) {
        return name != null && ChecksumParser.isSafeFileName(name) && ASSET_PATTERN.matcher(name).matches();
    }

    static Optional<String> selectFileName(Collection<String> assetNames, String mcVersion, String tag) {
        String modVersion = extractModVersion(tag);
        for (String targetMc : candidateMcVersions(mcVersion)) {
            Optional<String> match = matchForMc(assetNames, targetMc, modVersion);
            if (match.isPresent()) {
                return match;
            }
        }
        return Optional.empty();
    }

    static List<String> availableMinecraftVersions(Collection<String> assetNames) {
        Set<String> versions = new TreeSet<>();
        for (String name : assetNames) {
            if (!ChecksumParser.isSafeFileName(name)) {
                continue;
            }
            Matcher matcher = ASSET_PATTERN.matcher(name);
            if (matcher.matches()) {
                versions.add(matcher.group(1));
            }
        }
        return List.copyOf(versions);
    }

    static String localCacheFileName(String mcVersion, String modVersion) {
        String safeMc = sanitizeSegment(mcVersion);
        String safeMod = sanitizeSegment(modVersion);
        return "gsm-" + safeMc + "-" + safeMod + ".jar";
    }

    static String sanitizeSegment(String value) {
        return value.replaceAll("[^0-9A-Za-z._+-]", "_");
    }

    private static Optional<String> matchForMc(Collection<String> assetNames, String targetMc, String modVersion) {
        String exactVersioned = "gsm-" + targetMc + "-" + modVersion + ".jar";
        if (assetNames.contains(exactVersioned)) {
            return Optional.of(exactVersioned);
        }
        String prefix = "gsm-" + targetMc + "-";
        for (String name : assetNames) {
            if (isValidAssetName(name) && name.startsWith(prefix)) {
                return Optional.of(name);
            }
        }
        String unversioned = "gsm-" + targetMc + ".jar";
        if (assetNames.contains(unversioned)) {
            return Optional.of(unversioned);
        }
        return Optional.empty();
    }

    private static Set<String> candidateMcVersions(String mcVersion) {
        Set<String> candidates = new LinkedHashSet<>();
        String normalized = mcVersion.trim();
        if (normalized.isEmpty()) {
            return candidates;
        }
        candidates.add(normalized);
        int dash = normalized.indexOf('-');
        if (dash > 0) {
            String base = normalized.substring(0, dash);
            if (MC_VERSION_PATTERN.matcher(base).matches()) {
                candidates.add(base);
            }
        }
        String numeric = dash > 0 ? normalized.substring(0, dash) : normalized;
        if (MC_VERSION_PATTERN.matcher(numeric).matches()) {
            String[] parts = numeric.split("\\.");
            if (parts.length >= 3) {
                candidates.add(parts[0] + "." + parts[1]);
            }
        }
        return candidates;
    }
}
