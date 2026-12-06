package dev.gsm.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class AssetSelectorTest {
    @Test
    void prefersVersionedAssetForExactMinecraftVersion() {
        List<String> assets = List.of(
            "gsm-26.2.jar",
            "gsm-26.2-0.1.11.jar",
            "gsm-26.3.jar",
            "gsm-26.3-0.1.11.jar"
        );
        assertEquals(Optional.of("gsm-26.2-0.1.11.jar"), AssetSelector.selectFileName(assets, "26.2", "v0.1.11"));
        assertEquals(Optional.of("gsm-26.3-0.1.11.jar"), AssetSelector.selectFileName(assets, "26.3", "v0.1.11"));
    }

    @Test
    void fallsBackToUnversionedAssetWhenOnlyFixedNameExists() {
        List<String> assets = List.of("gsm-26.2.jar", "gsm-26.3.jar");
        assertEquals(Optional.of("gsm-26.2.jar"), AssetSelector.selectFileName(assets, "26.2", "v0.1.11"));
    }

    @Test
    void fallsBackToMajorMinorForPatchVersions() {
        List<String> assets = List.of("gsm-26.2-0.1.11.jar", "gsm-26.3-0.1.11.jar");
        assertEquals(Optional.of("gsm-26.2-0.1.11.jar"), AssetSelector.selectFileName(assets, "26.2.1", "v0.1.11"));
        assertEquals(Optional.of("gsm-26.2-0.1.11.jar"), AssetSelector.selectFileName(assets, "26.2-rc1", "v0.1.11"));
    }

    @Test
    void returnsEmptyAndListsAvailableVersionsWhenUnsupported() {
        List<String> assets = List.of("gsm-26.2-0.1.11.jar", "gsm-26.3-0.1.11.jar", "SHA256SUMS.txt");
        assertEquals(Optional.empty(), AssetSelector.selectFileName(assets, "26.4", "v0.1.11"));
        assertEquals(List.of("26.2", "26.3"), AssetSelector.availableMinecraftVersions(assets));
    }

    @Test
    void validatesReleaseTagsAndAssetNames() {
        assertEquals("0.1.11", AssetSelector.extractModVersion("v0.1.11"));
        assertEquals("0.1.11", AssetSelector.extractModVersion("0.1.11"));
        assertThrows(IllegalArgumentException.class, () -> AssetSelector.extractModVersion("../bad"));
        assertTrue(AssetSelector.isValidAssetName("gsm-26.2-0.1.11.jar"));
        assertTrue(AssetSelector.isValidAssetName("gsm-26.2.jar"));
        assertFalse(AssetSelector.isValidAssetName("other-26.2-0.1.11.jar"));
        assertFalse(AssetSelector.isValidAssetName("../gsm-26.2.jar"));
    }

    @Test
    void comparesSemanticVersionsNumerically() {
        assertTrue(AssetSelector.compareVersions("0.1.10", "0.1.9") > 0);
        assertTrue(AssetSelector.compareVersions("0.2.0", "0.1.99") > 0);
        assertTrue(AssetSelector.compareVersions("0.2.0", "0.2.0-beta.1") > 0);
        assertTrue(AssetSelector.isSameVersion("0.1.11", "0.1.11"));
        assertFalse(AssetSelector.isSameVersion("0.1.10", "0.1.11"));
        assertThrows(IllegalArgumentException.class, () -> AssetSelector.extractModVersion("v1.2"));
    }
}
