package dev.gsm.loader.reload;

import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

final class Generation {
    final int id;
    final ModSource source;
    final ModClassLoader loader;
    final WeaverHost weaver;
    final Set<String> targets;
    final Map<String, String> holders = new ConcurrentHashMap<>();
    final Map<String, String> degraded = new ConcurrentHashMap<>();
    private final Set<String> reloadable;
    private volatile WeaverHost lenient;

    private Generation(int id, ModSource source, ModClassLoader loader, WeaverHost weaver, Set<String> reloadable) {
        this.reloadable = reloadable;
        this.id = id;
        this.source = source;
        this.loader = loader;
        this.weaver = weaver;
        this.targets = Set.copyOf(weaver.targets());
    }

    static Generation create(String modId, int id, ModSource source, ClassLoader parent) throws Exception {
        ModClassLoader loader = new ModClassLoader("hotreload-" + modId + "-" + id, source, parent);
        Set<String> reloadable = new HashSet<>(source.classes);
        reloadable.removeAll(source.mixinInterfaces);
        WeaverHost weaver;
        try {
            weaver = new WeaverHost(source, holderPrefix(modId), Set.copyOf(reloadable), false);
        } catch (Exception | LinkageError e) {
            loader.close();
            throw e;
        }
        return new Generation(id, source, loader, weaver, Set.copyOf(reloadable));
    }

    static String holderPrefix(String modId) {
        return "hotreload/holder/" + modId.replaceAll("[^A-Za-z0-9_]", "_") + "/";
    }

    Class<?> holder(String target) {
        String name = holders.get(target);
        if (name == null) return null;
        try {
            return loader.loadClass(name.replace('/', '.'));
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("holder " + name + " for " + target + " is missing", e);
        }
    }

    synchronized WeaverHost lenient() throws Exception {
        if (lenient == null) lenient = new WeaverHost(source, holderPrefix(source.modId), reloadable, true);
        return lenient;
    }

    Map<String, Object> weave(String internalName, byte[] bytes) {
        try {
            return weaver.weave(internalName, bytes);
        } catch (RuntimeException | Error strict) {
            Map<String, Object> result;
            try {
                result = lenient().weave(internalName, bytes);
            } catch (Exception | Error retry) {
                strict.addSuppressed(retry);
                throw strict;
            }
            String reason = ReloadableMod.rootMessage(strict) + " | other mixins on this class: " + ClassPipeline.otherMixins(bytes);
            degraded.put(internalName, reason);
            ReloadLog.warn("hot reload: %s mixins on %s applied leniently, an injector found no target (another mod likely changed the same code): %s",
                source.modId, internalName.replace('/', '.'), reason);
            return result;
        }
    }

    void closeWeaver() {
        weaver.close();
        if (lenient != null) lenient.close();
    }

    void closeLoader() {
        try {
            loader.close();
        } catch (IOException ignored) {
        }
        source.close();
    }
}
