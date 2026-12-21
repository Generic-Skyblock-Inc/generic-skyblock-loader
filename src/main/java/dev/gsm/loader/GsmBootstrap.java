package dev.gsm.loader;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.util.SystemProperties;

final class GsmBootstrap {
    static final String LOADER_MOD_ID = "gsm-loader";
    private static final AtomicBoolean EXECUTED = new AtomicBoolean();

    private GsmBootstrap() {}

    static void run() {
        if (!EXECUTED.compareAndSet(false, true)) {
            return;
        }

        FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
        if (loader.getEnvironmentType() != EnvType.CLIENT) {
            LoaderLog.info("skipping gsm preboot on non-client environment");
            return;
        }
        if (Boolean.getBoolean(ReleaseConfig.SKIP_PROPERTY)) {
            LoaderLog.info("skipping gsm preboot because -D%s=true", ReleaseConfig.SKIP_PROPERTY);
            return;
        }
        if (isModDisabled(JarVerifier.TARGET_MOD_ID)) {
            LoaderLog.info("skipping gsm preboot because gsm is in %s", SystemProperties.DISABLE_MOD_IDS);
            return;
        }
        if (loader.isModLoaded(JarVerifier.TARGET_MOD_ID)) {
            LoaderLog.warn("gsm is already installed in mods/, skipping auto-loaded jar");
            return;
        }

        String loaderVersion = loaderVersion(loader);
        String mcVersion = resolveMinecraftVersion(loader);
        ReleaseConfig config = ReleaseConfig.fromSystemProperties(loaderVersion);
        Path cacheDir = loader.getGameDir().resolve("gsm").resolve("loader");
        ReleaseCache cache = new ReleaseCache(cacheDir);
        ReleaseUpdater updater = new ReleaseUpdater(new ReleaseHttpClient(config), cache);
        boolean offline = Boolean.getBoolean(ReleaseConfig.OFFLINE_PROPERTY);

        ResolvedJar resolved = updater.resolve(mcVersion, offline);
        List<ModContainerImpl> injected = FabricModInjector.inject(loader, resolved.jarPath(), cache.processedModsDir());
        int nestedCount = Math.max(0, injected.size() - 1);
        LoaderLog.info(
            "gsm-loader %s loaded gsm %s (+%d nested) for minecraft %s from %s",
            loaderVersion,
            resolved.version(),
            nestedCount,
            mcVersion,
            resolved.jarPath().getFileName()
        );
    }

    static String loaderVersion(FabricLoaderImpl loader) {
        return loader.getModContainer(LOADER_MOD_ID)
            .map(container -> container.getMetadata().getVersion().getFriendlyString())
            .orElse("unknown");
    }

    private static String resolveMinecraftVersion(FabricLoaderImpl loader) {
        Optional<ModContainer> minecraft = loader.getModContainer("minecraft");
        if (minecraft.isPresent()) {
            return minecraft.get().getMetadata().getVersion().getFriendlyString();
        }
        String normalized = loader.getGameProvider().getNormalizedGameVersion();
        if (normalized != null && !normalized.isBlank()) {
            return normalized;
        }
        throw new LoaderException("could not determine minecraft version");
    }

    private static boolean isModDisabled(String modId) {
        String disabled = System.getProperty(SystemProperties.DISABLE_MOD_IDS);
        if (disabled == null || disabled.isBlank()) {
            return false;
        }
        for (String token : disabled.split(",")) {
            if (modId.equals(token.trim())) {
                return true;
            }
        }
        return false;
    }
}
