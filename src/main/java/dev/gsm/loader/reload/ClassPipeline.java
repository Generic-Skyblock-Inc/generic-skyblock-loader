package dev.gsm.loader.reload;

import java.util.HashMap;
import dev.gsm.loader.reload.jvm.Redefiner;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;
import org.spongepowered.asm.util.Annotations;

final class ClassPipeline {
    final Redefiner redefiner;
    final ClassLoader knot;
    volatile org.spongepowered.asm.mixin.transformer.IMixinTransformer knotTransformer;
    final List<ReloadableMod> mods = new CopyOnWriteArrayList<>();
    final Map<String, byte[]> base = new ConcurrentHashMap<>();
    final Map<String, byte[]> current = new ConcurrentHashMap<>();
    final Map<String, String> shapes = new ConcurrentHashMap<>();
    final Map<String, String> failed = new ConcurrentHashMap<>();
    final Map<String, Generation> pending = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Set<String> injected = ConcurrentHashMap.newKeySet();
    private Method defineClass;

    record Holder(Generation generation, String target, String name, byte[] bytes) {
    }

    record Woven(byte[] bytes, List<Holder> holders, List<String> notes) {
    }

    ClassPipeline(Redefiner redefiner, ClassLoader knot) {
        this.redefiner = redefiner;
        this.knot = knot;
    }

    byte[] onKnotClass(String dottedName, byte[] buffer) {
        if (dottedName == null || buffer == null) return buffer;
        byte[] result = transform(dottedName.replace('.', '/'), buffer);
        return result == null ? buffer : result;
    }

    private byte[] transform(String className, byte[] buffer) {
        if (className.equals(ClientHooks.HUD_REGISTRY)) {
            try {
                return ClientHooks.patchHudRegistry(buffer);
            } catch (Throwable failure) {
                ReloadLog.warn("hot reload: could not patch hud element registry", failure);
                return null;
            }
        }
        if (className.equals(ClientHooks.KEY_REGISTRY)) {
            try {
                return ClientHooks.patchKeyRegistry(buffer);
            } catch (Throwable failure) {
                ReloadLog.warn("hot reload: could not patch key mapping registry", failure);
                return null;
            }
        }
        if (!interested(className)) return null;
        lock.lock();
        try {
            Woven woven = weave(className, buffer, Map.of());
            base.put(className, buffer);
            current.put(className, woven.bytes());
            shapes.put(className, shape(woven.bytes()));
            install(woven);
            if (ReloadLog.debug()) dump(className, "", buffer, woven.bytes());
            return woven.bytes() == buffer ? null : woven.bytes();
        } catch (Throwable failure) {
            String others = otherMixins(buffer);
            failed.put(className, ReloadableMod.rootMessage(failure) + " | other mixins on this class: " + others);
            base.put(className, buffer);
            current.put(className, buffer);
            shapes.put(className, shape(buffer));
            ReloadLog.error("hot reload: could not weave " + className.replace('/', '.') + ", it loads without hot reload mixins | other mixins on this class: " + others, failure);
            return null;
        } finally {
            lock.unlock();
        }
    }

    static String otherMixins(byte[] bytes) {
        try {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE);
            Map<String, Set<String>> byMod = new TreeMap<>();
            for (MethodNode method : node.methods) {
                String mixin = Annotations.getValue(Annotations.getVisible(method, MixinMerged.class), "mixin");
                if (mixin != null) byMod.computeIfAbsent(mixinOwner(mixin), id -> new TreeSet<>()).add(mixin.substring(mixin.lastIndexOf('.') + 1));
            }
            return byMod.isEmpty() ? "none" : byMod.toString();
        } catch (RuntimeException | LinkageError e) {
            return "unknown (" + e + ")";
        }
    }

    private static String mixinOwner(String mixin) {
        String file = mixin.replace('.', '/') + ".class";
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            if (mod.findPath(file).isPresent()) return mod.getMetadata().getId();
        }
        return mixin.substring(0, mixin.lastIndexOf('.'));
    }

    static void dump(String name, String suffix, byte[] before, byte[] after) {
        try {
            Path dir = FabricLoader.getInstance().getGameDir().resolve(".hotreload").resolve("changes");
            Files.createDirectories(dir);
            String base = name.replace('/', '.') + suffix;
            Files.write(dir.resolve(base + "-before.class"), before);
            Files.write(dir.resolve(base + "-after.class"), after);
            ReloadLog.info("hot reload: dumped %s to %s", base, dir);
        } catch (IOException e) {
            ReloadLog.debug("hot reload: could not dump %s: %s", name, e);
        }
    }

    boolean interested(String internalName) {
        String dotted = internalName.replace('/', '.');
        for (ReloadableMod mod : mods) {
            Generation generation = pending.getOrDefault(mod.modId, mod.current());
            if (generation == null) continue;
            if (generation.targets.contains(dotted) || generation.source.mixinInterfaces.contains(internalName)) return true;
        }
        return false;
    }

    Woven weave(String internalName, byte[] input, Map<String, Generation> overrides) {
        byte[] bytes = input;
        List<Holder> holders = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (ReloadableMod mod : mods) {
            Generation generation = overrides.getOrDefault(mod.modId, pending.getOrDefault(mod.modId, mod.current()));
            if (generation == null) continue;
            Map<String, Object> result = generation.weave(internalName, bytes);
            if (result == null) continue;
            bytes = (byte[]) result.get("bytes");
            if (result.get("holder") instanceof byte[] holder) {
                holders.add(new Holder(generation, internalName, (String) result.get("holderName"), holder));
            }
            if (result.get("generated") instanceof Map<?, ?> generated) {
                for (Map.Entry<?, ?> entry : generated.entrySet()) injectIntoKnot((String) entry.getKey(), (byte[]) entry.getValue());
            }
            if ("target".equals(result.get("kind"))) {
                notes.add(mod.modId + ": outlined " + result.get("outlined") + " kept " + result.get("kept") + " side fields " + result.get("sideFields"));
            }
        }
        return new Woven(bytes, holders, notes);
    }

    void install(Woven woven) {
        for (Holder holder : woven.holders()) {
            holder.generation().loader.addGenerated(holder.name(), holder.bytes());
            holder.generation().holders.put(holder.target(), holder.name());
        }
        if (ReloadLog.debug()) for (String note : woven.notes()) ReloadLog.debug("%s", note);
    }

    Map<String, byte[]> captureOriginals(List<String> names) throws Exception {
        Map<String, byte[]> out = new HashMap<>();
        org.spongepowered.asm.mixin.transformer.IMixinTransformer original = knotTransformer;
        for (String name : names) {
            String dotted = name.replace('/', '.');
            byte[] raw = net.fabricmc.loader.impl.launch.FabricLauncherBase.getLauncher().getClassByteArray(dotted, true);
            if (raw == null) continue;
            out.put(name, original == null ? raw : original.transformClassBytes(dotted, dotted, raw));
        }
        return out;
    }

    Class<?> loadedInKnot(String internalName) {
        try {
            Method find = knot.getClass().getMethod("findLoadedClassFwd", String.class);
            find.setAccessible(true);
            return (Class<?>) find.invoke(knot, internalName.replace('/', '.'));
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    void lock() {
        lock.lock();
    }

    void unlock() {
        lock.unlock();
    }

    synchronized void injectIntoKnot(String internalName, byte[] bytes) {
        String dotted = internalName.replace('/', '.');
        if (injected.contains(dotted)) return;
        try {
            Class.forName(dotted, false, knot);
            injected.add(dotted);
            return;
        } catch (ClassNotFoundException ignored) {
        }
        try {
            if (defineClass == null) {
                defineClass = knot.getClass().getMethod("defineClassFwd", String.class, byte[].class, int.class, int.class, java.security.CodeSource.class);
                defineClass.setAccessible(true);
            }
            defineClass.invoke(knot, dotted, bytes, 0, bytes.length, null);
            injected.add(dotted);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("could not define " + dotted + " in knot", e);
        }
    }

    static String shape(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        Set<String> methods = new TreeSet<>();
        for (MethodNode method : node.methods) methods.add("M " + (method.access & ~Opcodes.ACC_DEPRECATED) + " " + method.name + " " + method.desc);
        StringBuilder out = new StringBuilder("C " + (node.access & ~Opcodes.ACC_SUPER) + " " + node.superName + "\n");
        out.append("I ").append(node.interfaces).append('\n');
        for (FieldNode field : node.fields) out.append("F ").append(field.access).append(' ').append(field.name).append(' ').append(field.desc).append('\n');
        for (String line : methods) out.append(line).append('\n');
        return out.toString();
    }

    static String shapeDiff(String before, String after) {
        Set<String> removed = new TreeSet<>(List.of(before.split("\n")));
        Set<String> added = new TreeSet<>(List.of(after.split("\n")));
        Set<String> common = new TreeSet<>(removed);
        common.retainAll(added);
        removed.removeAll(common);
        added.removeAll(common);
        StringBuilder out = new StringBuilder();
        for (String line : removed) out.append("-").append(line).append("; ");
        for (String line : added) out.append("+").append(line).append("; ");
        return out.toString();
    }
}
