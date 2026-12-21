package dev.gsm.loader;

import dev.gsm.loader.reload.HotReload;
import dev.gsm.loader.reload.HotReload.ChatPart;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
    private static final Map<String, List<ChatPart>> PENDING = new ConcurrentHashMap<>();
    private static final Map<String, Status> LAST = new ConcurrentHashMap<>();
    private static ScheduledExecutorService executor;

    public record Status(String outcome, String version, String detail, Path jar) {
        static Status of(String outcome, String version, String detail) {
            return new Status(outcome, version, detail, null);
        }
    }

    private LiveUpdates() {}

    static synchronized void start(FabricLoaderImpl loader) {
        if (executor != null) return;
        if (!enabled(loader)) {
            LoaderLog.info("update checks are off (dev environment, offline, skipped, or -D%s=false)", UPDATES_PROPERTY);
            return;
        }
        boolean gsm = managesGsm(loader);
        ScheduledExecutorService created = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "gsm-loader-updates");
            thread.setDaemon(true);
            return thread;
        });
        executor = created;
        if (gsm) loader.getObjectShare().put(OBJECT_SHARE_KEY, List.of(MOD_ID));
        Runnable check = () -> {
            checkSafely("gsm-loader", LiveUpdates::checkLoader);
            if (gsm) checkSafely("gsm", LiveUpdates::checkNow);
        };
        HotReload.updateCheck(() -> created.execute(check), LiveUpdates::summary);
        long interval = Math.max(10, Long.getLong(INTERVAL_PROPERTY, DEFAULT_INTERVAL_SECONDS));
        created.scheduleWithFixedDelay(check, FIRST_CHECK_SECONDS, interval, TimeUnit.SECONDS);
        created.scheduleWithFixedDelay(LiveUpdates::deliver, FIRST_CHECK_SECONDS, 2, TimeUnit.SECONDS);
        LoaderLog.info("checking for %s updates every %d s", gsm ? "gsm and gsm-loader" : "gsm-loader", interval);
    }

    private static boolean enabled(FabricLoaderImpl loader) {
        if (Boolean.getBoolean(ReleaseConfig.OFFLINE_PROPERTY) || Boolean.getBoolean(ReleaseConfig.SKIP_PROPERTY)) return false;
        String property = System.getProperty(UPDATES_PROPERTY);
        if (property != null && !property.isBlank()) return Boolean.parseBoolean(property.strip());
        return !loader.isDevelopmentEnvironment();
    }

    private static boolean managesGsm(FabricLoaderImpl loader) {
        return HotReload.isReloadable(MOD_ID) && (Boolean.getBoolean(UPDATES_PROPERTY) || !bootJars(cache(loader)).isEmpty());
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

    private static void checkSafely(String name, Runnable check) {
        try {
            check.run();
        } catch (Throwable failure) {
            LoaderLog.warn(name + " update check failed", failure);
        }
    }

    public static synchronized Status checkNow() {
        return report("gsm", check());
    }

    private static synchronized void checkLoader() {
        FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
        String current = GsmBootstrap.loaderVersion(loader);
        Status status;
        try {
            ReleaseConfig config = ReleaseConfig.loaderFromSystemProperties(current);
            ReleaseHttpClient http = new ReleaseHttpClient(config);
            String latest = new ReleaseUpdater(http, cache(loader)).latestVersion();
            if (!newer(latest, current)) {
                status = Status.of("current", current, null);
            } else {
                status = Status.of("available", latest, "you have " + current);
                if (HANDLED.putIfAbsent("gsm-loader " + latest, status) == null) PENDING.put("gsm-loader", loaderNotice(latest, current, config));
            }
        } catch (IOException | IllegalArgumentException e) {
            status = Status.of("failed", null, e.getMessage());
        }
        report("gsm-loader", status);
    }

    static List<ChatPart> loaderNotice(String latest, String current, ReleaseConfig config) {
        String tag = "v" + latest;
        return List.of(
            ChatPart.text("gsm loader " + latest + " is out (you have " + current + "), swap the jar in your mods folder and restart "),
            ChatPart.link("[download]", config.releaseDownloadBaseUri().resolve(tag + "/gsm-loader.jar")),
            ChatPart.text(" "),
            ChatPart.link("[changelog]", config.latestReleaseUri().resolve("tag/" + tag)));
    }

    private static Status report(String name, Status status) {
        LAST.put(name, status);
        LoaderLog.info("%s", describe(name, status));
        deliver();
        return status;
    }

    private static String describe(String name, Status status) {
        return name + " update check: " + status.outcome() + (status.version() == null ? "" : " " + status.version())
            + (status.detail() == null ? "" : " (" + status.detail() + ")");
    }

    private static List<String> summary() {
        List<String> lines = new ArrayList<>();
        LAST.forEach((name, status) -> lines.add(describe(name, status)));
        return lines;
    }

    private static Status check() {
        String current = HotReload.version(MOD_ID);
        if (current == null) return Status.of("idle", null, "gsm is not hot reloadable");
        FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
        String minecraft = loader.getModContainer("minecraft").map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse(null);
        if (minecraft == null) return Status.of("idle", null, "unknown minecraft version");
        ReleaseConfig config;
        try {
            config = ReleaseConfig.fromSystemProperties(GsmBootstrap.loaderVersion(loader));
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
            PENDING.put(MOD_ID, List.of(
                ChatPart.text("gsm " + version + " is out (you have " + current + ") "),
                ChatPart.command("[reload now]", "/hotreload apply " + MOD_ID, "swap to gsm " + version + " without restarting"),
                ChatPart.text(" "),
                ChatPart.link("[changelog]", changelog)));
        } else {
            status = new Status("restart", version, preflight.reason(), jar.jarPath());
            PENDING.put(MOD_ID, List.of(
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
        if (PENDING.isEmpty() || !HotReload.inWorld()) return;
        for (String name : PENDING.keySet()) {
            List<ChatPart> parts = PENDING.remove(name);
            if (parts == null) continue;
            HotReload.onClient(() -> {
                HotReload.chat(BRAND, parts);
                LoaderLog.info("announced in chat: %s", parts.get(0).text().strip());
            });
        }
    }
}
