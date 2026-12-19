package dev.gsm.loader;

import dev.gsm.loader.reload.HotReload;
import dev.gsm.loader.reload.HotReload.ChatPart;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;

public final class LiveUpdates {
    private static final String UPDATES_PROPERTY = "hotreload.updates";
    private static final String INTERVAL_PROPERTY = "hotreload.updates.intervalSeconds";
    private static final String OBJECT_SHARE_KEY = "hotreload:updates";
    private static final String MOD_ID = JarVerifier.TARGET_MOD_ID;
    private static final String BRAND = "gsm";
    private static final int GRAY = 0xAAAAAA;
    private static final long FIRST_CHECK_SECONDS = 5;
    private static final long DEFAULT_INTERVAL_SECONDS = 30 * 60;
    private static final Map<String, Status> HANDLED = new ConcurrentHashMap<>();
    private static final AtomicReference<List<ChatPart>> PENDING = new AtomicReference<>();
    private static ScheduledExecutorService executor;

    public record Status(String outcome, String version, String detail, Path jar) {
        static Status of(String outcome, String version, String detail) {
            return new Status(outcome, version, detail, null);
        }
    }

    private LiveUpdates() {}

    static synchronized void start(FabricLoaderImpl loader) {
        if (executor != null || !HotReload.isReloadable(MOD_ID)) return;
        if (!enabled(loader)) {
            LoaderLog.info("live gsm updates are off (gsm is not loaded from the loader cache, or -D%s=false)", UPDATES_PROPERTY);
            return;
        }
        ScheduledExecutorService created = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "gsm-loader-updates");
            thread.setDaemon(true);
            return thread;
        });
        executor = created;
        loader.getObjectShare().put(OBJECT_SHARE_KEY, List.of(MOD_ID));
        HotReload.updateCheck(() -> created.execute(LiveUpdates::checkSafely));
        long interval = Math.max(10, Long.getLong(INTERVAL_PROPERTY, DEFAULT_INTERVAL_SECONDS));
        created.scheduleWithFixedDelay(LiveUpdates::checkSafely, FIRST_CHECK_SECONDS, interval, TimeUnit.SECONDS);
        created.scheduleWithFixedDelay(LiveUpdates::deliver, FIRST_CHECK_SECONDS, 2, TimeUnit.SECONDS);
        LoaderLog.info("live gsm updates on, checking every %d s", interval);
    }

    private static boolean enabled(FabricLoaderImpl loader) {
        if (Boolean.getBoolean(ReleaseConfig.OFFLINE_PROPERTY) || Boolean.getBoolean(ReleaseConfig.SKIP_PROPERTY)) return false;
        String property = System.getProperty(UPDATES_PROPERTY);
        if (property != null && !property.isBlank()) return Boolean.parseBoolean(property.strip());
        return !loader.isDevelopmentEnvironment() && !bootJars(cache(loader)).isEmpty();
    }

    private static ReleaseCache cache(FabricLoaderImpl loader) {
        return new ReleaseCache(loader.getGameDir().resolve("gsm").resolve("loader"));
    }

    private static Set<String> bootJars(ReleaseCache cache) {
        Set<String> names = new HashSet<>();
        FabricLoaderImpl.INSTANCE.getModContainer(MOD_ID).ifPresent(container -> {
            for (Path path : ((ModContainerImpl) container).getCodeSourcePaths()) {
                Path normalized = path.toAbsolutePath().normalize();
                if (cache.cacheDir().equals(normalized.getParent())) names.add(normalized.getFileName().toString());
            }
        });
        return names;
    }

    private static void checkSafely() {
        try {
            checkNow();
        } catch (Throwable failure) {
            LoaderLog.warn("gsm update check failed", failure);
        }
    }

    public static synchronized Status checkNow() {
        Status status = check();
        LoaderLog.info("gsm update check: %s %s%s", status.outcome(), status.version() == null ? "" : status.version(),
            status.detail() == null ? "" : " (" + status.detail() + ")");
        deliver();
        return status;
    }

    private static Status check() {
        String current = HotReload.version(MOD_ID);
        if (current == null) return Status.of("idle", null, "gsm is not hot reloadable");
        FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
        String minecraft = loader.getModContainer("minecraft").map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse(null);
        if (minecraft == null) return Status.of("idle", null, "unknown minecraft version");
        String loaderVersion = loader.getModContainer(GsmBootstrap.LOADER_MOD_ID).map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
        ReleaseConfig config;
        try {
            config = ReleaseConfig.fromSystemProperties(loaderVersion);
        } catch (IllegalArgumentException e) {
            return Status.of("failed", null, e.getMessage());
        }
        ReleaseCache cache = cache(loader);
        ReleaseUpdater updater = new ReleaseUpdater(new ReleaseHttpClient(config), cache);
        ReleaseAsset asset;
        try {
            String latest = updater.latestVersion();
            if (!newer(latest, current)) return Status.of("current", current, null);
            Status handled = HANDLED.get(latest);
            if (handled != null) return handled;
            asset = updater.latestAsset(minecraft);
        } catch (IOException e) {
            return Status.of(e instanceof ReleaseUpdater.UnsupportedMinecraftException ? "unsupported" : "failed", null, e.getMessage());
        }
        String version = asset.modVersion();
        ResolvedJar jar;
        try {
            jar = updater.download(minecraft, asset);
        } catch (IOException | RuntimeException e) {
            return Status.of("failed", version, "download failed: " + e.getMessage());
        }
        HotReload.Preflight preflight = HotReload.preflight(MOD_ID, List.of(jar.jarPath()));
        if (!preflight.swappable() && !preflight.restartRequired()) {
            Status rejected = new Status("rejected", version, preflight.reason(), jar.jarPath());
            HANDLED.put(version, rejected);
            return rejected;
        }
        try {
            updater.promote(minecraft, jar, keep(cache));
        } catch (IOException e) {
            return new Status("failed", version, "could not stage for the next launch: " + e.getMessage(), jar.jarPath());
        }
        URI changelog = config.latestReleaseUri().resolve("tag/" + asset.tag());
        Status status;
        if (preflight.swappable()) {
            HotReload.offer(new HotReload.Offer(MOD_ID, version, jar.jarPath(), jar.sha256(), BRAND));
            status = new Status("swappable", version, null, jar.jarPath());
            PENDING.set(List.of(
                ChatPart.text("gsm " + version + " is out (you have " + current + ") "),
                ChatPart.command("[reload now]", "/hotreload apply " + MOD_ID, "swap to gsm " + version + " without restarting"),
                ChatPart.text(" "),
                ChatPart.link("[changelog]", changelog)));
        } else {
            status = new Status("restart", version, preflight.reason(), jar.jarPath());
            PENDING.set(List.of(
                ChatPart.text("gsm " + version + " is out, restart to update "),
                new ChatPart("(" + shorten(preflight.reason()) + ")", GRAY, null, null, preflight.reason()),
                ChatPart.text(" "),
                ChatPart.link("[changelog]", changelog)));
        }
        HANDLED.put(version, status);
        return status;
    }

    private static Set<String> keep(ReleaseCache cache) {
        Set<String> keep = bootJars(cache);
        HotReload.Offer offer = HotReload.offer(MOD_ID);
        if (offer != null) keep.add(offer.jar().getFileName().toString());
        for (Path path : HotReload.defaultSource(MOD_ID)) keep.add(path.getFileName().toString());
        return keep;
    }

    static boolean newer(String candidate, String current) {
        try {
            return AssetSelector.compareVersions(candidate, current) > 0;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String shorten(String reason) {
        String line = reason.strip().lines().findFirst().orElse("");
        if (line.length() > 90) line = line.substring(0, 87) + "...";
        return line.isEmpty() ? line : line.substring(0, 1).toLowerCase(Locale.ROOT) + line.substring(1);
    }

    private static void deliver() {
        if (PENDING.get() == null || !HotReload.inWorld()) return;
        List<ChatPart> parts = PENDING.getAndSet(null);
        if (parts == null) return;
        HotReload.onClient(() -> {
            HotReload.chat(BRAND, parts);
            LoaderLog.info("announced in chat: %s", parts.get(0).text().strip());
        });
    }
}
