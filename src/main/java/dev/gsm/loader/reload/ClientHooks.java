package dev.gsm.loader.reload;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

public final class ClientHooks {
    static final String KEY_REGISTRY = "net/fabricmc/fabric/impl/client/keymapping/KeyMappingRegistryImpl";
    private static final String KEY_MAPPING = "net/minecraft/client/KeyMapping";
    private static final String REGISTER = "registerKeyMapping";
    private static final String REGISTER_DESC = "(L" + KEY_MAPPING + ";)L" + KEY_MAPPING + ";";
    private static final String ORIGINAL = "registerKeyMapping$hotreload";
    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    static final String HUD_REGISTRY = "net/fabricmc/fabric/impl/client/rendering/hud/HudElementRegistryImpl";
    private static final List<String> HUD_METHODS = List.of("addFirst", "addLast", "attachElementBefore", "attachElementAfter", "removeElement", "replaceElement");
    private static final ThreadLocal<IdentityHashMap<List<Object>, Object[]>> HUD_BEFORE = new ThreadLocal<>();
    private static final Map<ClassLoader, List<Object[]>> HUD_CHANGES = new WeakHashMap<>();

    static volatile boolean lateRegistration;
    private static final Map<ClassLoader, List<Object>> KEYS = new WeakHashMap<>();
    private static final Map<String, Object> SAVED_BINDINGS = new ConcurrentHashMap<>();
    private static volatile MethodHandle original;

    private ClientHooks() {}

    static byte[] patchKeyRegistry(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        MethodNode target = null;
        for (MethodNode method : node.methods) {
            if (method.name.equals(REGISTER) && method.desc.equals(REGISTER_DESC) && (method.access & Opcodes.ACC_STATIC) != 0) target = method;
        }
        if (target == null) return null;
        MethodNode wrapper = new MethodNode(target.access, REGISTER, REGISTER_DESC, target.signature, target.exceptions.toArray(new String[0]));
        target.name = ORIGINAL;
        target.access = (target.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC;
        wrapper.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        wrapper.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "dev/gsm/loader/reload/ClientHooks", REGISTER, "(Ljava/lang/Object;)Ljava/lang/Object;", false));
        wrapper.instructions.add(new TypeInsnNode(Opcodes.CHECKCAST, KEY_MAPPING));
        wrapper.instructions.add(new InsnNode(Opcodes.ARETURN));
        node.methods.add(wrapper);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    static byte[] patchHudRegistry(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        List<MethodNode> wrappers = new ArrayList<>();
        for (MethodNode method : node.methods) {
            if (!HUD_METHODS.contains(method.name) || (method.access & Opcodes.ACC_STATIC) == 0 || !method.desc.endsWith(")V")) continue;
            MethodNode wrapper = new MethodNode(method.access, method.name, method.desc, method.signature, method.exceptions.toArray(new String[0]));
            String originalName = method.name + "$hotreload";
            wrapper.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "dev/gsm/loader/reload/ClientHooks", "beforeHud", "()V", false));
            int slot = 0;
            for (org.objectweb.asm.Type argument : org.objectweb.asm.Type.getArgumentTypes(method.desc)) {
                wrapper.instructions.add(new VarInsnNode(argument.getOpcode(Opcodes.ILOAD), slot));
                slot += argument.getSize();
            }
            wrapper.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, node.name, originalName, method.desc, false));
            wrapper.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "dev/gsm/loader/reload/ClientHooks", "afterHud", "()V", false));
            wrapper.instructions.add(new InsnNode(Opcodes.RETURN));
            method.name = originalName;
            method.access = (method.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC;
            wrappers.add(wrapper);
        }
        if (wrappers.isEmpty()) return null;
        node.methods.addAll(wrappers);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static List<List<Object>> hudLists() throws ReflectiveOperationException {
        Class<?> registry = Class.forName(HUD_REGISTRY.replace('/', '.'), false, ClientHooks.class.getClassLoader());
        List<List<Object>> lists = new ArrayList<>();
        for (Object root : ((Map<Object, Object>) Reflect.get(registry, null, "ROOT_ELEMENTS")).values()) lists.add((List<Object>) Reflect.call(root, "layers"));
        for (String name : new String[]{"FIRST", "LAST"}) {
            try {
                lists.add((List<Object>) Reflect.call(Reflect.get(registry, null, name), "layers"));
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return lists;
    }

    private static ClassLoader callerGeneration() {
        return WALKER.walk(frames -> frames
            .map(frame -> frame.getDeclaringClass().getClassLoader())
            .filter(loader -> loader instanceof ModClassLoader)
            .findFirst()
            .orElse(null));
    }

    public static void beforeHud() {
        if (callerGeneration() == null) return;
        try {
            IdentityHashMap<List<Object>, Object[]> snapshot = new IdentityHashMap<>();
            for (List<Object> list : hudLists()) snapshot.put(list, list.toArray());
            HUD_BEFORE.set(snapshot);
        } catch (ReflectiveOperationException e) {
            HUD_BEFORE.remove();
        }
    }

    public static void afterHud() {
        IdentityHashMap<List<Object>, Object[]> snapshot = HUD_BEFORE.get();
        HUD_BEFORE.remove();
        ClassLoader owner = callerGeneration();
        if (snapshot == null || owner == null) return;
        List<Object[]> changes = new ArrayList<>();
        for (Map.Entry<List<Object>, Object[]> entry : snapshot.entrySet()) {
            List<Object> list = entry.getKey();
            Object[] before = entry.getValue();
            Set<Object> previous = Collections.newSetFromMap(new IdentityHashMap<>());
            previous.addAll(Arrays.asList(before));
            for (int i = 0; i < list.size(); i++) {
                Object layer = list.get(i);
                if (previous.contains(layer)) continue;
                Object replaced = list.size() == before.length && i < before.length && !list.contains(before[i]) ? before[i] : null;
                changes.add(new Object[]{list, layer, replaced});
            }
        }
        synchronized (HUD_CHANGES) {
            HUD_CHANGES.computeIfAbsent(owner, loader -> new ArrayList<>()).addAll(changes);
        }
    }

    @SuppressWarnings("unchecked")
    static int undoHud(ClassLoader owner) {
        List<Object[]> changes;
        synchronized (HUD_CHANGES) {
            changes = HUD_CHANGES.remove(owner);
        }
        if (changes == null) return 0;
        int undone = 0;
        for (int i = changes.size() - 1; i >= 0; i--) {
            List<Object> list = (List<Object>) changes.get(i)[0];
            Object layer = changes.get(i)[1];
            Object replaced = changes.get(i)[2];
            int index = -1;
            for (int j = 0; j < list.size(); j++) if (list.get(j) == layer) index = j;
            if (index < 0) {
                ReloadLog.warn("hot reload: a hud layer of %s was replaced again by another mod and cannot be undone", owner.getName());
                continue;
            }
            if (replaced != null) list.set(index, replaced);
            else list.remove(index);
            undone++;
        }
        return undone;
    }

    public static Object registerKeyMapping(Object key) throws Throwable {
        ClassLoader owner = callerGeneration();
        Object result = lateRegistration && owner != null ? lateRegister(key) : original().invoke(key);
        if (owner != null) {
            synchronized (KEYS) {
                KEYS.computeIfAbsent(owner, loader -> new ArrayList<>()).add(key);
            }
        }
        return result;
    }

    private static MethodHandle original() throws ReflectiveOperationException {
        MethodHandle handle = original;
        if (handle == null) {
            Class<?> registry = registry();
            Class<?> keyMapping = Class.forName(KEY_MAPPING.replace('/', '.'), false, registry.getClassLoader());
            handle = MethodHandles.privateLookupIn(registry, MethodHandles.lookup())
                .findStatic(registry, ORIGINAL, MethodType.methodType(keyMapping, keyMapping))
                .asType(MethodType.methodType(Object.class, Object.class));
            original = handle;
        }
        return handle;
    }

    private static Class<?> registry() throws ClassNotFoundException {
        return Class.forName(KEY_REGISTRY.replace('/', '.'), false, ClientHooks.class.getClassLoader());
    }

    @SuppressWarnings("unchecked")
    private static Object lateRegister(Object key) throws ReflectiveOperationException {
        Class<?> registry = registry();
        List<Object> modded = (List<Object>) Reflect.get(registry, null, "MODDED_KEY_BINDINGS");
        String name = (String) Reflect.call(key, "getName");
        modded.removeIf(existing -> existing != key && name.equals(callQuietly(existing)));
        if (!modded.contains(key)) modded.add(key);
        Object options = Reflect.get(ClientBridge.minecraft(), "options");
        if (options != null) {
            Object mappings = Reflect.get(options, "keyMappings");
            Method process = Reflect.method(registry, "process", mappings.getClass());
            Reflect.set(options, "keyMappings", process.invoke(null, mappings));
        }
        Object saved = SAVED_BINDINGS.get(name);
        if (saved != null) Reflect.call(key, "setKey", saved);
        Reflect.method(key.getClass(), "resetMapping").invoke(null);
        return key;
    }

    private static String callQuietly(Object key) {
        try {
            return (String) Reflect.call(key, "getName");
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static int removeKeys(ClassLoader owner) throws ReflectiveOperationException {
        List<Object> keys;
        synchronized (KEYS) {
            keys = KEYS.remove(owner);
        }
        if (keys == null || keys.isEmpty()) return 0;
        Class<?> registry = registry();
        Class<?> keyMapping = Class.forName(KEY_MAPPING.replace('/', '.'), false, registry.getClassLoader());
        List<Object> modded = (List<Object>) Reflect.get(registry, null, "MODDED_KEY_BINDINGS");
        Map<String, Object> all = (Map<String, Object>) Reflect.get(keyMapping, null, "ALL");
        List<Object> categories = new ArrayList<>();
        for (Object key : keys) {
            String name = (String) Reflect.call(key, "getName");
            SAVED_BINDINGS.put(name, Reflect.get(key, "key"));
            modded.removeIf(existing -> existing == key);
            if (all.get(name) == key) all.remove(name);
            Object category = Reflect.call(key, "getCategory");
            if (category != null && !categories.contains(category)) categories.add(category);
        }
        Object options = Reflect.get(ClientBridge.minecraft(), "options");
        if (options != null) {
            Object[] mappings = (Object[]) Reflect.get(options, "keyMappings");
            List<Object> kept = new ArrayList<>();
            for (Object mapping : mappings) {
                boolean removed = false;
                for (Object key : keys) removed |= key == mapping;
                if (!removed) kept.add(mapping);
            }
            Object array = Array.newInstance(mappings.getClass().getComponentType(), kept.size());
            for (int i = 0; i < kept.size(); i++) Array.set(array, i, kept.get(i));
            Reflect.set(options, "keyMappings", array);
        }
        List<Object> sortOrder = (List<Object>) Reflect.get(Class.forName(KEY_MAPPING.replace('/', '.') + "$Category", false, keyMapping.getClassLoader()), null, "SORT_ORDER");
        Collection<Object> remaining = all.values();
        for (Object category : categories) {
            boolean used = false;
            for (Object mapping : remaining) {
                if (category.equals(Reflect.call(mapping, "getCategory"))) used = true;
            }
            if (!used) sortOrder.remove(category);
        }
        Reflect.method(keyMapping, "resetMapping").invoke(null);
        return keys.size();
    }

    static final class Reflect {
        private Reflect() {}

        static Field field(Class<?> type, String name) throws NoSuchFieldException {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) {
                }
            }
            throw new NoSuchFieldException(type.getName() + "." + name);
        }

        static Object get(Object target, String name) throws ReflectiveOperationException {
            return field(target.getClass(), name).get(target);
        }

        static Object get(Class<?> type, Object target, String name) throws ReflectiveOperationException {
            return field(type, name).get(target);
        }

        static void set(Object target, String name, Object value) throws ReflectiveOperationException {
            field(target.getClass(), name).set(target, value);
        }

        static Method method(Class<?> type, String name, Class<?>... parameters) throws NoSuchMethodException {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try {
                    Method method = current.getDeclaredMethod(name, parameters);
                    method.setAccessible(true);
                    return method;
                } catch (NoSuchMethodException ignored) {
                }
            }
            for (Method method : type.getMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == parameters.length) return method;
            }
            throw new NoSuchMethodException(type.getName() + "." + name);
        }

        static Object call(Object target, String name, Object... args) throws ReflectiveOperationException {
            for (Class<?> current = target.getClass(); current != null; current = current.getSuperclass()) {
                for (Method method : current.getDeclaredMethods()) {
                    if (method.getName().equals(name) && method.getParameterCount() == args.length && !java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                        method.setAccessible(true);
                        return method.invoke(target, args);
                    }
                }
            }
            for (Method method : target.getClass().getMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == args.length) return method.invoke(target, args);
            }
            throw new NoSuchMethodException(target.getClass().getName() + "." + name);
        }
    }
}
