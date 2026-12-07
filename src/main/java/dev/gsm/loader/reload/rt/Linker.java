package dev.gsm.loader.reload.rt;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;
import org.objectweb.asm.Opcodes;

public final class Linker {
    private static final String MARKER = "\u0000hotreload\u0000";
    private static final String STATICS = "$statics";
    private static final LogCategory LOG = LogCategory.createCustom("hotreload");
    private static final Map<String, Function<String, Class<?>>> HOLDERS = new ConcurrentHashMap<>();
    private static final Map<String, Sites> SITES = new ConcurrentHashMap<>();
    private static final Map<String, Set<String>> INITIALIZED = new ConcurrentHashMap<>();

    private Linker() {}

    private record Site(WeakReference<MutableCallSite> site, String target, String name, Object[] lambdaArgs, ClassLoader loader) {
    }

    private static final class Sites {
        private final Queue<Site> live = new ConcurrentLinkedQueue<>();
        private volatile int epoch;
    }

    public static void install(String modId, Function<String, Class<?>> holders) {
        HOLDERS.put(modId, holders);
    }

    public static int relink(String modId) {
        Sites sites = sites(modId);
        sites.epoch++;
        sites.live.removeIf(site -> site.site().get() == null);
        List<MutableCallSite> touched = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        for (Site site : sites.live) {
            MutableCallSite callSite = site.site().get();
            if (callSite == null) continue;
            try {
                callSite.setTarget(resolve(modId, site, callSite.type()).asType(callSite.type()));
                touched.add(callSite);
            } catch (NoSuchMethodException stale) {
                Log.debug(LOG, "hot reload: %s keeps retired call site %s.%s: %s", modId, site.target(), site.name(), stale.getMessage());
            } catch (Throwable failure) {
                failures.add(site.target() + "." + site.name() + " (" + failure + ")");
            }
        }
        if (!touched.isEmpty()) MutableCallSite.syncAll(touched.toArray(new MutableCallSite[0]));
        if (!failures.isEmpty()) {
            Log.warn(LOG, "hot reload: %s could not relink %d call sites, keeping their previous targets: %s", modId, failures.size(), failures);
            throw new IllegalStateException("could not relink " + failures.size() + " call sites: " + String.join(", ", failures));
        }
        rerunStatics(modId);
        return touched.size();
    }

    public static int siteCount(String modId) {
        Sites sites = SITES.get(modId);
        return sites == null ? 0 : sites.live.size();
    }

    public static void statics(String modId, String target) throws Throwable {
        INITIALIZED.computeIfAbsent(modId, id -> ConcurrentHashMap.newKeySet()).add(target);
        runStatics(modId, target);
    }

    private static void rerunStatics(String modId) {
        for (String target : INITIALIZED.getOrDefault(modId, Set.of())) {
            try {
                runStatics(modId, target);
            } catch (Throwable failure) {
                throw new IllegalStateException("could not initialize static fields " + modId + " adds to " + target, failure);
            }
        }
    }

    private static void runStatics(String modId, String target) throws Throwable {
        Function<String, Class<?>> holders = HOLDERS.get(modId);
        Class<?> holder = holders == null ? null : holders.apply(target);
        if (holder == null) return;
        MethodHandle initializer;
        try {
            initializer = MethodHandles.publicLookup().findStatic(holder, STATICS, MethodType.methodType(void.class));
        } catch (NoSuchMethodException none) {
            return;
        }
        initializer.invokeExact();
    }

    private static Sites sites(String modId) {
        return SITES.computeIfAbsent(modId, id -> new Sites());
    }

    private static MethodHandle resolve(String modId, Site site, MethodType type) throws Throwable {
        return site.lambdaArgs() == null
            ? outlinedHandle(modId, site.target(), site.name(), type)
            : lambdaHandle(site.loader(), site.name(), type, site.lambdaArgs());
    }

    private static CallSite track(String modId, MutableCallSite callSite, Site site, MethodType type) {
        Sites sites = sites(modId);
        sites.live.add(site);
        int epoch;
        do {
            epoch = sites.epoch;
            MethodHandle handle;
            try {
                handle = resolve(modId, site, type);
            } catch (Throwable failure) {
                handle = missing(type, "could not link " + modId + " " + site.target() + "." + site.name() + ": " + failure);
            }
            callSite.setTarget(handle.asType(type));
        } while (epoch != sites.epoch);
        return callSite;
    }

    private static Class<?> holder(String modId, String target) throws NoSuchMethodException {
        Function<String, Class<?>> holders = HOLDERS.get(modId);
        if (holders == null) throw new IllegalStateException("hot reload mod " + modId + " is not installed");
        Class<?> holder = holders.apply(target);
        if (holder == null) throw new NoSuchMethodException(modId + " has no outlined members for " + target);
        return holder;
    }

    private static MethodHandles.Lookup holderLookup(Class<?> holder) throws Throwable {
        return (MethodHandles.Lookup) MethodHandles.publicLookup()
            .findStatic(holder, "$lookup", MethodType.methodType(MethodHandles.Lookup.class))
            .invoke();
    }

    private static MethodHandle outlinedHandle(String modId, String target, String name, MethodType type) throws Throwable {
        return MethodHandles.publicLookup().findStatic(holder(modId, target), name, type);
    }

    private static MethodHandle missing(MethodType type, String message) {
        try {
            MethodHandle constructor = MethodHandles.lookup().findConstructor(IllegalStateException.class, MethodType.methodType(void.class, String.class));
            MethodHandle exception = MethodHandles.insertArguments(constructor, 0, message);
            MethodHandle thrower = MethodHandles.throwException(type.returnType(), IllegalStateException.class);
            return MethodHandles.dropArguments(MethodHandles.collectArguments(thrower, 0, exception), 0, type.parameterList());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    public static CallSite outlined(MethodHandles.Lookup caller, String name, MethodType type, String modId, String target) {
        MutableCallSite callSite = new MutableCallSite(type);
        return track(modId, callSite, new Site(new WeakReference<>(callSite), target, name, null, null), type);
    }

    public static CallSite field(MethodHandles.Lookup caller, String name, MethodType type, String modId, String target, String desc, int opcode) {
        FieldSlots.Slot slot = FieldSlots.slot(modId, target, name, desc);
        MethodHandle handle = switch (opcode) {
            case Opcodes.GETFIELD -> slot.getter();
            case Opcodes.PUTFIELD -> slot.setter();
            case Opcodes.GETSTATIC -> slot.staticGetter();
            default -> slot.staticSetter();
        };
        return new ConstantCallSite(MethodHandles.explicitCastArguments(handle, type));
    }

    public static CallSite access(MethodHandles.Lookup caller, String name, MethodType type, String target, String owner, String desc, int opcode, int itf) throws Throwable {
        ClassLoader loader = caller.lookupClass().getClassLoader();
        Class<?> targetClass = Class.forName(target.replace('/', '.'), false, loader);
        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(targetClass, MethodHandles.lookup());
        Class<?> ownerClass = Class.forName(owner.replace('/', '.'), false, loader);
        MethodHandle handle = switch (opcode) {
            case Opcodes.GETFIELD -> lookup.findGetter(ownerClass, name, fieldType(desc, loader));
            case Opcodes.GETSTATIC -> lookup.findStaticGetter(ownerClass, name, fieldType(desc, loader));
            case Opcodes.PUTFIELD, Opcodes.PUTSTATIC -> setter(lookup, ownerClass, name, desc, loader, opcode == Opcodes.PUTSTATIC);
            case Opcodes.INVOKESTATIC -> lookup.findStatic(ownerClass, name, MethodType.fromMethodDescriptorString(desc, loader));
            case Opcodes.INVOKESPECIAL -> special(lookup, ownerClass, targetClass, name, MethodType.fromMethodDescriptorString(desc, loader));
            default -> lookup.findVirtual(ownerClass, name, MethodType.fromMethodDescriptorString(desc, loader));
        };
        return new ConstantCallSite(handle.asType(type));
    }

    private static MethodHandle special(MethodHandles.Lookup lookup, Class<?> owner, Class<?> target, String name, MethodType type) throws Throwable {
        if (owner == target) {
            try {
                return lookup.findSpecial(owner, name, type, target);
            } catch (IllegalAccessException | NoSuchMethodException e) {
                return lookup.findVirtual(owner, name, type);
            }
        }
        return lookup.findSpecial(owner, name, type, target);
    }

    private static MethodHandle setter(MethodHandles.Lookup lookup, Class<?> owner, String name, String desc, ClassLoader loader, boolean isStatic) throws Throwable {
        Class<?> type = fieldType(desc, loader);
        try {
            return isStatic ? lookup.findStaticSetter(owner, name, type) : lookup.findSetter(owner, name, type);
        } catch (IllegalAccessException finalField) {
            Field field = findField(owner, name);
            field.setAccessible(true);
            return lookup.unreflectSetter(field);
        }
    }

    private static Field findField(Class<?> owner, String name) throws NoSuchFieldException {
        for (Class<?> type = owner; type != null; type = type.getSuperclass()) {
            try {
                return type.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(owner.getName() + "." + name);
    }

    private static Class<?> fieldType(String desc, ClassLoader loader) {
        return MethodType.fromMethodDescriptorString("()" + desc, loader).returnType();
    }

    public static CallSite lambda(MethodHandles.Lookup caller, String name, MethodType type, Object... args) throws Throwable {
        ClassLoader loader = caller.lookupClass().getClassLoader();
        if (!hasHolderMarker(args)) return new ConstantCallSite(lambdaHandle(loader, name, type, args).asType(type));
        MutableCallSite callSite = new MutableCallSite(type);
        return track((String) args[0], callSite, new Site(new WeakReference<>(callSite), (String) args[1], name, args, loader), type);
    }

    private static boolean hasHolderMarker(Object[] args) {
        for (Object arg : args) {
            if (arg instanceof String text && text.startsWith(MARKER + "H")) return true;
        }
        return false;
    }

    private static MethodHandle lambdaHandle(ClassLoader loader, String name, MethodType type, Object[] args) throws Throwable {
        String modId = (String) args[0];
        String target = (String) args[1];
        MethodHandle bootstrap = (MethodHandle) args[2];
        Object[] call = new Object[args.length];
        MethodHandles.Lookup lookup = null;
        for (int i = 3; i < args.length; i++) {
            Object arg = args[i];
            if (arg instanceof String text && text.startsWith(MARKER)) {
                String[] parts = text.substring(MARKER.length()).split("\u0000");
                if (parts[0].equals("H")) {
                    Class<?> holder = holder(modId, target);
                    lookup = holderLookup(holder);
                    arg = lookup.findStatic(holder, parts[1], MethodType.fromMethodDescriptorString(parts[2], holder.getClassLoader()));
                } else {
                    Class<?> targetClass = Class.forName(target.replace('/', '.'), false, loader);
                    lookup = MethodHandles.privateLookupIn(targetClass, MethodHandles.lookup());
                    arg = handle(lookup, targetClass, Integer.parseInt(parts[1]), parts[2], parts[3], parts[4]);
                }
            }
            call[i] = arg;
        }
        if (lookup == null) throw new IllegalStateException("lambda site " + name + " has no hot reload handle");
        call[0] = lookup;
        call[1] = name;
        call[2] = type;
        CallSite created = (CallSite) bootstrap.invokeWithArguments(call);
        return created.getTarget();
    }

    private static MethodHandle handle(MethodHandles.Lookup lookup, Class<?> target, int tag, String owner, String name, String desc) throws Throwable {
        ClassLoader loader = target.getClassLoader();
        Class<?> ownerClass = Class.forName(owner.replace('/', '.'), false, loader);
        return switch (tag) {
            case Opcodes.H_GETFIELD -> lookup.findGetter(ownerClass, name, fieldType(desc, loader));
            case Opcodes.H_GETSTATIC -> lookup.findStaticGetter(ownerClass, name, fieldType(desc, loader));
            case Opcodes.H_PUTFIELD -> lookup.findSetter(ownerClass, name, fieldType(desc, loader));
            case Opcodes.H_PUTSTATIC -> lookup.findStaticSetter(ownerClass, name, fieldType(desc, loader));
            case Opcodes.H_INVOKESTATIC -> lookup.findStatic(ownerClass, name, MethodType.fromMethodDescriptorString(desc, loader));
            case Opcodes.H_INVOKESPECIAL -> lookup.findSpecial(ownerClass, name, MethodType.fromMethodDescriptorString(desc, loader), target);
            case Opcodes.H_NEWINVOKESPECIAL -> lookup.findConstructor(ownerClass, MethodType.fromMethodDescriptorString(desc, loader));
            default -> lookup.findVirtual(ownerClass, name, MethodType.fromMethodDescriptorString(desc, loader));
        };
    }
}
