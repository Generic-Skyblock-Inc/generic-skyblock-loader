package dev.gsm.loader.reload;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import dev.gsm.loader.reload.ClientHooks.Reflect;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.loader.impl.FabricLoaderImpl;

final class Teardown {
    private static final String LIFECYCLE = "net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents";
    private static final String CONNECTION = "net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents";

    private Teardown() {}

    interface Step {
        Object run() throws Throwable;
    }

    static void attempt(String label, Step step) {
        try {
            Object result = step.run();
            if (result != null) ReloadLog.debug("hot reload: %s -> %s", label, result);
        } catch (Throwable failure) {
            ReloadLog.warn("hot reload: could not " + label, failure);
        }
    }

    static boolean owned(Object value, ClassLoader loader) {
        if (value == null || loader == null) return false;
        Class<?> type = value.getClass();
        while (type != null) {
            if (type.getClassLoader() == loader) return true;
            type = type.getSuperclass();
        }
        return false;
    }

    static Object event(String owner, String field) throws ReflectiveOperationException {
        return ClientBridge.type(owner).getField(field).get(null);
    }

    private static Set<?> events() throws ReflectiveOperationException {
        return (Set<?>) Reflect.get(ClientBridge.type("net.fabricmc.fabric.impl.base.event.EventFactoryImpl"), null, "ARRAY_BACKED_EVENTS");
    }

    static List<Object> listeners(Object event, ClassLoader loader) throws ReflectiveOperationException {
        List<Object> owned = new ArrayList<>();
        synchronized (Reflect.get(event, "lock")) {
            for (Object listener : (Object[]) Reflect.get(event, "handlers")) {
                if (owned(listener, loader)) owned.add(listener);
            }
        }
        return owned;
    }

    static int countListeners(ClassLoader loader) throws ReflectiveOperationException {
        int count = 0;
        for (Object event : new ArrayList<>(events())) {
            if (event == null) continue;
            for (Object listener : (Object[]) Reflect.get(event, "handlers")) {
                if (owned(listener, loader)) count++;
            }
        }
        return count;
    }

    static int removeListeners(ClassLoader loader) throws ReflectiveOperationException {
        Set<?> events = events();
        int removed = 0;
        Method rebuild = null;
        for (Object event : new ArrayList<>(events)) {
            if (event == null) continue;
            if (owned(Reflect.get(event, "invokerFactory"), loader)) {
                events.remove(event);
                continue;
            }
            if (rebuild == null) rebuild = Reflect.method(event.getClass(), "rebuildInvoker", int.class);
            synchronized (Reflect.get(event, "lock")) {
                int total = 0;
                int dropped = 0;
                for (Object phase : ((Map<?, ?>) Reflect.get(event, "phases")).values()) {
                    Object[] current = (Object[]) Reflect.get(phase, "listeners");
                    Object[] kept = Arrays.stream(current).filter(listener -> !owned(listener, loader))
                        .toArray(size -> (Object[]) Array.newInstance(current.getClass().getComponentType(), size));
                    if (kept.length != current.length) {
                        Reflect.set(phase, "listeners", kept);
                        dropped += current.length - kept.length;
                    }
                    total += kept.length;
                }
                if (dropped > 0) {
                    rebuild.invoke(event, total);
                    removed += dropped;
                }
            }
        }
        return removed;
    }

    static void fire(String owner, String field, ClassLoader loader, Object... args) throws ReflectiveOperationException {
        Object event = event(owner, field);
        Class<?> type = Reflect.get(event, "handlers").getClass().getComponentType();
        for (Object listener : listeners(event, loader)) {
            Method method = singleAbstract(type, args.length);
            attempt("run " + field + " listener " + listener.getClass().getName(), () -> method.invoke(listener, args));
        }
    }

    private static Method singleAbstract(Class<?> type, int arity) throws NoSuchMethodException {
        List<Class<?>> candidates = type.isInterface() ? List.of(type) : allInterfaces(type);
        for (Class<?> iface : candidates) {
            for (Method method : iface.getMethods()) {
                if (Modifier.isAbstract(method.getModifiers()) && method.getParameterCount() == arity) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        throw new NoSuchMethodException("listener method on " + type.getName());
    }

    private static List<Class<?>> allInterfaces(Class<?> type) {
        List<Class<?>> out = new ArrayList<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) out.addAll(Arrays.asList(current.getInterfaces()));
        return out;
    }

    static void fireClientStopping(ClassLoader loader) throws ReflectiveOperationException {
        fire(LIFECYCLE, "CLIENT_STOPPING", loader, ClientBridge.minecraft());
    }

    static void fireClientStarted(ClassLoader loader) throws ReflectiveOperationException {
        fire(LIFECYCLE, "CLIENT_STARTED", loader, ClientBridge.minecraft());
    }

    static void fireJoin(ClassLoader loader) throws ReflectiveOperationException {
        Object connection = ClientBridge.connection();
        if (connection == null) return;
        Object sender = ClientBridge.type("net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking").getMethod("getSender").invoke(null);
        fire(CONNECTION, "JOIN", loader, connection, sender, ClientBridge.minecraft());
    }

    static int closeScreen(ClassLoader loader) throws ReflectiveOperationException {
        Object screen = ClientBridge.screen();
        if (owned(screen, loader)) {
            ClientBridge.setScreen(null);
            return 1;
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    static int removeReloadListeners(ClassLoader loader) throws ReflectiveOperationException {
        Map<Object, Object> impls = (Map<Object, Object>) Reflect.get(ClientBridge.type("net.fabricmc.fabric.impl.resource.ResourceLoaderImpl"), null, "IMPL_MAP");
        int removed = 0;
        for (Object impl : impls.values()) {
            Map<Object, Object> added = (Map<Object, Object>) Reflect.get(impl, "addedReloaders");
            List<Object> ids = new ArrayList<>();
            for (Map.Entry<Object, Object> entry : added.entrySet()) {
                Object listener = entry.getValue();
                if (owned(listener, loader) || ownedFactory(listener, loader)) ids.add(entry.getKey());
            }
            for (Object id : ids) added.remove(id);
            Collection<Object> orders = (Collection<Object>) Reflect.get(impl, "reloadersOrdering");
            for (Iterator<Object> it = orders.iterator(); it.hasNext(); ) {
                Object order = it.next();
                if (ids.contains(Reflect.call(order, "first")) || ids.contains(Reflect.call(order, "second"))) it.remove();
            }
            removed += ids.size();
        }
        return removed;
    }

    private static boolean ownedFactory(Object listener, ClassLoader loader) {
        try {
            return owned(Reflect.get(listener, "val$listenerFactory"), loader);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    static int releaseTextures(ClassLoader loader) throws ReflectiveOperationException {
        Object manager = Reflect.call(ClientBridge.minecraft(), "getTextureManager");
        Map<Object, Object> textures = (Map<Object, Object>) Reflect.get(manager, "byPath");
        List<Object> ids = new ArrayList<>();
        for (Map.Entry<Object, Object> entry : textures.entrySet()) {
            if (owned(entry.getValue(), loader)) ids.add(entry.getKey());
        }
        Method release = Reflect.method(manager.getClass(), "release", ClientBridge.type("net.minecraft.resources.Identifier"));
        for (Object id : ids) release.invoke(manager, id);
        return ids.size();
    }

    @SuppressWarnings("unchecked")
    static int removeSoundListeners(ClassLoader loader) throws ReflectiveOperationException {
        Object soundManager = Reflect.call(ClientBridge.minecraft(), "getSoundManager");
        Object engine = Reflect.get(soundManager, "soundEngine");
        List<Object> listeners = (List<Object>) Reflect.get(engine, "listeners");
        List<Object> owned = new ArrayList<>();
        for (Object listener : listeners) if (owned(listener, loader)) owned.add(listener);
        Method remove = Reflect.method(soundManager.getClass(), "removeListener", ClientBridge.type("net.minecraft.client.sounds.SoundEventListener"));
        for (Object listener : owned) remove.invoke(soundManager, listener);
        return owned.size();
    }

    @SuppressWarnings("unchecked")
    static int clearEntrypointCaches(String modId) throws ReflectiveOperationException {
        Object storage = Reflect.get(FabricLoaderImpl.INSTANCE, "entrypointStorage");
        Map<String, List<Object>> entries = (Map<String, List<Object>>) Reflect.get(storage, "entryMap");
        int cleared = 0;
        for (List<Object> list : entries.values()) {
            for (Object entry : list) {
                Object mod;
                try {
                    mod = Reflect.get(entry, "mod");
                } catch (NoSuchFieldException e) {
                    continue;
                }
                if (mod == null || !modId.equals(((net.fabricmc.loader.api.ModContainer) mod).getMetadata().getId())) continue;
                try {
                    Map<Object, Object> instances = (Map<Object, Object>) Reflect.get(entry, "instanceMap");
                    cleared += instances.size();
                    instances.clear();
                } catch (NoSuchFieldException e) {
                    Reflect.set(entry, "object", null);
                    cleared++;
                }
            }
        }
        return cleared;
    }

    static void rebuildCommands() throws ReflectiveOperationException {
        Object connection = ClientBridge.connection();
        if (connection == null) return;
        Class<?> internals = ClientBridge.type("net.fabricmc.fabric.impl.command.client.ClientCommandInternals");
        Class<?> dispatcherType = ClientBridge.type("com.mojang.brigadier.CommandDispatcher");
        Object dispatcher = dispatcherType.getConstructor().newInstance();
        Reflect.method(internals, "setActiveDispatcher", dispatcherType).invoke(null, dispatcher);
        Object event = event("net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback", "EVENT");
        Object invoker = Reflect.call(event, "invoker");
        Class<?> contextType = ClientBridge.type("net.minecraft.commands.CommandBuildContext");
        Object registries = Reflect.call(connection, "registryAccess");
        Object features = Reflect.call(connection, "enabledFeatures");
        Method simple = null;
        for (Method method : contextType.getMethods()) {
            if (method.getName().equals("simple") && method.getParameterCount() == 2) simple = method;
        }
        Object context = simple.invoke(null, registries, features);
        Method register = singleAbstract(ClientBridge.type("net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback"), 2);
        register.invoke(invoker, dispatcher, context);
        Reflect.method(internals, "finalizeInit").invoke(null);
        try {
            ClientBridge.type("net.fabricmc.fabric.api.client.command.v2.ClientCommands").getMethod("refreshCommandCompletions").invoke(null);
        } catch (ReflectiveOperationException e) {
            ReloadLog.debug("hot reload: could not refresh command completions: %s", e);
        }
    }

    static void resizeScreen() throws ReflectiveOperationException {
        Object screen = ClientBridge.screen();
        if (screen == null) return;
        Object window = Reflect.call(ClientBridge.minecraft(), "getWindow");
        int width = (int) Reflect.call(window, "getGuiScaledWidth");
        int height = (int) Reflect.call(window, "getGuiScaledHeight");
        Reflect.call(screen, "resize", width, height);
    }

    static Object updateVersion(String modId, String version) throws Exception {
        var container = FabricLoaderImpl.INSTANCE.getModContainer(modId).orElse(null);
        if (container == null) return null;
        var metadata = ((net.fabricmc.loader.impl.ModContainerImpl) container).getMetadata();
        if (metadata.getVersion().getFriendlyString().equals(version)) return null;
        metadata.setVersion(net.fabricmc.loader.api.Version.parse(version));
        return version;
    }

    @SuppressWarnings("unchecked")
    static int guardQueuedTasks(ClassLoader loader) throws ReflectiveOperationException {
        Queue<Runnable> queue = (Queue<Runnable>) Reflect.get(ClientBridge.minecraft(), "pendingRunnables");
        List<Runnable> owned = new ArrayList<>();
        queue.removeIf(task -> owned(task, loader) && owned.add(task));
        String name = loader.getName();
        for (Runnable task : owned) {
            queue.add(() -> {
                try {
                    task.run();
                } catch (Throwable failure) {
                    ReloadLog.warn("hot reload: a late task of retired " + name + " failed", failure);
                }
            });
        }
        return owned.size();
    }

    private static final Map<String, FileSystem> ASSET_SYSTEMS = new ConcurrentHashMap<>();

    static void refreshAssets(String modId, List<Path> paths) throws Exception {
        var container = (net.fabricmc.loader.impl.ModContainerImpl) FabricLoaderImpl.INSTANCE.getModContainer(modId)
            .orElseThrow(() -> new IllegalStateException(modId + " has no mod container"));
        List<Path> roots = new ArrayList<>();
        FileSystem opened = null;
        for (Path path : paths) {
            if (Files.isDirectory(path)) {
                roots.add(path);
            } else {
                opened = FileSystems.newFileSystem(path);
                roots.add(opened.getRootDirectories().iterator().next());
            }
        }
        Reflect.set(container, "roots", List.copyOf(roots));
        FileSystem previous = opened == null ? ASSET_SYSTEMS.remove(modId) : ASSET_SYSTEMS.put(modId, opened);
        Object client = ClientBridge.minecraft();
        var reload = (CompletableFuture<?>) Reflect.method(client.getClass(), "reloadResourcePacks").invoke(client);
        if (previous != null) reload.whenComplete((ignored, failure) -> {
            try {
                previous.close();
            } catch (IOException e) {
                ReloadLog.debug("hot reload: could not close old assets of %s: %s", modId, e);
            }
        });
    }

}
