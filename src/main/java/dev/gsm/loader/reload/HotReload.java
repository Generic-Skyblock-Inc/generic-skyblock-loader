package dev.gsm.loader.reload;

import dev.gsm.loader.reload.ClientHooks.Reflect;
import dev.gsm.loader.reload.rt.Linker;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.fabricmc.loader.api.FabricLoader;

public final class HotReload {
    public record Result(boolean success, String message, String version, long millis, int generation) {
    }

    public record Preflight(boolean swappable, boolean restartRequired, String reason) {
    }

    public record Offer(String modId, String version, Path jar, String sha256, String brand) {
    }

    public record Debug(int generation, ClassLoader classLoader, Map<String, String> holders, int callSites,
                        List<String> degraded, List<String> failed, long bootMillis, String redefiner, boolean canRedefine, ThreadSweep lastSweep) {
    }

    public record ThreadSweep(String loaderName, int found, int exited, int interrupted, List<String> survivors) {
        String summary() {
            if (found == 0) return "no threads left behind";
            return "threads: " + found + " found, " + exited + " exited, " + interrupted + " interrupted, " + survivors.size() + " still running";
        }
    }

    public record ChatPart(String text, int color, String command, URI url, String hover) {
        public static ChatPart text(String text) {
            return new ChatPart(text, -1, null, null, null);
        }

        public static ChatPart command(String label, String command, String hover) {
            return new ChatPart(label, -1, command, null, hover);
        }

        public static ChatPart link(String label, URI url) {
            return new ChatPart(label, -1, null, url, url.toString());
        }
    }

    private static final Map<String, Offer> OFFERS = new ConcurrentHashMap<>();
    private static volatile Runnable updateCheck;
    private static volatile Supplier<List<String>> updateSummary = List::of;

    private HotReload() {}

    private static ReloadableMod mod(String modId) {
        return HotReloadFramework.MODS.get(modId);
    }

    private static Generation current(String modId) {
        ReloadableMod mod = mod(modId);
        return mod == null ? null : mod.current();
    }

    private static Result missing(String modId) {
        return new Result(false, modId + " is not hot reloadable", null, 0, 0);
    }

    public static boolean isReloadable(String modId) {
        return HotReloadFramework.MODS.containsKey(modId);
    }

    static List<String> reloadableMods() {
        synchronized (HotReloadFramework.MODS) {
            return List.copyOf(HotReloadFramework.MODS.keySet());
        }
    }

    static Result reload(String modId) {
        ReloadableMod mod = mod(modId);
        return mod == null ? missing(modId) : mod.reload();
    }

    public static Result reload(String modId, List<Path> paths) {
        ReloadableMod mod = mod(modId);
        return mod == null ? missing(modId) : mod.reload(paths, paths.toString());
    }

    public static Preflight preflight(String modId, List<Path> paths) {
        ReloadableMod mod = mod(modId);
        return mod == null ? new Preflight(false, false, modId + " is not hot reloadable") : mod.preflight(paths, paths.toString());
    }

    public static void offer(Offer offer) {
        OFFERS.put(offer.modId(), offer);
    }

    public static Offer offer(String modId) {
        return OFFERS.get(modId);
    }

    static Result applyOffer(String modId) {
        Offer offer = OFFERS.get(modId);
        ReloadableMod mod = mod(modId);
        if (offer == null || mod == null) return new Result(false, "no update for " + modId + " is waiting", version(modId), 0, 0);
        Result result = mod.reload(List.of(offer.jar()), "release " + offer.version(), offer.sha256());
        if (!result.success()) return result;
        OFFERS.remove(modId, offer);
        mod.updatedPaths = List.of(offer.jar());
        return new Result(true, "updated " + modId + " to " + offer.version() + " (" + result.message() + ")", result.version(), result.millis(), result.generation());
    }

    public static void request(String modId) {
        requestOnClient(null, () -> reload(modId));
    }

    static void requestOffer(String modId) {
        Offer offer = OFFERS.get(modId);
        requestOnClient(offer == null ? null : offer.brand(), () -> applyOffer(modId));
    }

    private static void requestOnClient(String brand, Supplier<Result> action) {
        try {
            Object client = ClientBridge.minecraft();
            Runnable task = () -> ClientBridge.chat(brand, List.of(ChatPart.text(action.get().message())));
            Reflect.method(client.getClass(), "schedule", Runnable.class).invoke(client, task);
        } catch (ReflectiveOperationException e) {
            ReloadLog.warn("hot reload: could not schedule a reload", e);
        }
    }

    public static void updateCheck(Runnable check, Supplier<List<String>> summary) {
        updateCheck = check;
        updateSummary = summary;
    }

    static boolean runUpdateCheck() {
        Runnable check = updateCheck;
        if (check == null) return false;
        check.run();
        return true;
    }

    public static void chat(String brand, List<ChatPart> parts) {
        ClientBridge.chat(brand, parts);
    }

    public static boolean inWorld() {
        return HotReloadFramework.clientStarted && ClientBridge.inWorld();
    }

    public static void onClient(Runnable task) {
        try {
            ClientBridge.execute(task);
        } catch (ReflectiveOperationException | LinkageError e) {
            ReloadLog.warn("hot reload: could not reach the client thread", e);
        }
    }

    public static List<String> liveThreads(ClassLoader loader) {
        List<String> names = new ArrayList<>();
        for (Thread thread : Threads.attributed(loader)) names.add(thread.getName() + " (" + thread.getState() + ")");
        return names;
    }

    public static List<Path> defaultSource(String modId) {
        ReloadableMod mod = mod(modId);
        return mod == null ? List.of() : mod.reloadPaths();
    }

    public static String version(String modId) {
        Generation generation = current(modId);
        return generation == null ? null : generation.source.version;
    }

    static List<String> status() {
        List<String> lines = new ArrayList<>();
        FabricLoader loader = FabricLoader.getInstance();
        List<String> versions = new ArrayList<>();
        for (String id : List.of("gsm-loader", "minecraft", "fabricloader", "java")) {
            loader.getModContainer(id).ifPresent(mod -> versions.add(id + " " + mod.getMetadata().getVersion().getFriendlyString()));
        }
        lines.add(String.join(", ", versions));
        ClassPipeline pipeline = HotReloadFramework.pipeline;
        if (pipeline == null) {
            lines.add("hot reload is off" + (Boolean.getBoolean("hotreload.disable") ? " (-Dhotreload.disable=true)" : ""));
        } else {
            for (String modId : reloadableMods()) {
                Generation generation = current(modId);
                long woven = generation.targets.stream().filter(target -> pipeline.base.containsKey(target.replace('.', '/'))).count();
                lines.add(modId + " " + generation.source.version + " generation " + generation.id + ": " + woven + " of "
                    + generation.targets.size() + " target classes loaded, " + generation.degraded.size() + " lenient");
                generation.degraded.forEach((name, reason) -> lines.add("lenient " + name.replace('/', '.') + ": " + reason));
            }
            pipeline.failed.forEach((name, reason) -> lines.add("failed " + name.replace('/', '.') + ": " + reason));
        }
        lines.addAll(updateSummary.get());
        return lines;
    }

    public static Debug debug(String modId) {
        ReloadableMod mod = mod(modId);
        Generation generation = current(modId);
        ClassPipeline pipeline = HotReloadFramework.pipeline;
        if (mod == null || generation == null || pipeline == null) return null;
        return new Debug(generation.id, generation.loader, Map.copyOf(generation.holders), Linker.siteCount(modId),
            List.copyOf(generation.degraded.keySet()), List.copyOf(pipeline.failed.keySet()), HotReloadFramework.bootMillis, pipeline.redefiner.name(),
            pipeline.redefiner.canRedefine(), mod.lastSweep);
    }

    public static int listenersOwnedBy(ClassLoader loader) {
        try {
            return Teardown.countListeners(loader);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
