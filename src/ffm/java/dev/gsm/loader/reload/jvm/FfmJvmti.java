package dev.gsm.loader.reload.jvm;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class FfmJvmti implements Redefiner {
    private static final int JNI_VERSION = 0x00150000;
    private static final int JVMTI_VERSION = 0x30150000;
    private static final int JNI_NEW_GLOBAL_REF = 21;
    private static final int JNI_DELETE_GLOBAL_REF = 22;
    private static final int JNI_DELETE_LOCAL_REF = 23;
    private static final int JNI_REGISTER_NATIVES = 215;
    private static final int TI_DEALLOCATE = 46;
    private static final int TI_GET_CLASS_SIGNATURE = 47;
    private static final int TI_GET_LOADED_CLASSES = 77;
    private static final int TI_REDEFINE_CLASSES = 86;
    private static final int TI_ADD_CAPABILITIES = 141;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final Arena ARENA = Arena.global();

    private final MemorySegment vm;
    private final MemorySegment ti;
    private final MethodHandle getEnv;
    private final MethodHandle newGlobalRef;
    private final MethodHandle deleteGlobalRef;
    private final MethodHandle redefineClasses;

    public static final class Natives {
        private Natives() {}

        static native long ref(Object value);
    }

    private FfmJvmti(MemorySegment vm, MemorySegment ti, MethodHandle getEnv) throws Throwable {
        this.vm = vm;
        this.ti = ti;
        this.getEnv = getEnv;
        MemorySegment env = jni();
        newGlobalRef = call(env, JNI_NEW_GLOBAL_REF, FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
        deleteGlobalRef = call(env, JNI_DELETE_GLOBAL_REF, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        redefineClasses = call(ti, TI_REDEFINE_CLASSES, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
    }

    public static FfmJvmti create() throws Throwable {
        Path libjvm = libjvm();
        SymbolLookup jvm = SymbolLookup.libraryLookup(libjvm, ARENA);
        MethodHandle created = LINKER.downcallHandle(jvm.find("JNI_GetCreatedJavaVMs").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buffer = arena.allocate(ADDRESS);
            MemorySegment count = arena.allocate(JAVA_INT);
            check((int) created.invokeExact(buffer, 1, count), "JNI_GetCreatedJavaVMs");
            if (count.get(JAVA_INT, 0) < 1) throw new IllegalStateException("no java vm found");
            MemorySegment vm = buffer.get(ADDRESS, 0);
            MethodHandle getEnv = LINKER.downcallHandle(function(vm, 6), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
            MemorySegment out = arena.allocate(ADDRESS);
            check((int) getEnv.invokeExact(vm, out, JVMTI_VERSION), "GetEnv(JVMTI)");
            MemorySegment ti = out.get(ADDRESS, 0);
            MemorySegment capabilities = arena.allocate(16);
            capabilities.set(JAVA_INT, 0, 1 << 9);
            check((int) call(ti, TI_ADD_CAPABILITIES, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)).invokeExact(ti, capabilities), "AddCapabilities");
            FfmJvmti jvmti = new FfmJvmti(vm, ti, getEnv);
            jvmti.registerNatives();
            return jvmti;
        }
    }

    private static Path libjvm() {
        Path home = Path.of(System.getProperty("java.home"));
        String name = System.mapLibraryName("jvm");
        for (Path candidate : List.of(home.resolve("lib").resolve("server").resolve(name), home.resolve("bin").resolve("server").resolve(name),
            home.resolve("lib").resolve(name), home.resolve("bin").resolve(name))) {
            if (Files.isRegularFile(candidate)) return candidate;
        }
        throw new IllegalStateException("could not find " + name + " under " + home);
    }

    private static MemorySegment function(MemorySegment table, int index) {
        MemorySegment functions = table.reinterpret(ADDRESS.byteSize()).get(ADDRESS, 0).reinterpret(ADDRESS.byteSize() * 300);
        return functions.getAtIndex(ADDRESS, index);
    }

    private static MethodHandle call(MemorySegment table, int index, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(function(table, index), descriptor);
    }

    private static void check(int error, String what) {
        if (error != 0) throw new IllegalStateException(what + " failed with jvmti/jni error " + error);
    }

    private MemorySegment jni() throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ADDRESS);
            check((int) getEnv.invokeExact(vm, out, JNI_VERSION), "GetEnv(JNI)");
            return out.get(ADDRESS, 0);
        }
    }

    private long globalRef(MemorySegment env, MemorySegment type, MemorySegment value) {
        try {
            return ((MemorySegment) newGlobalRef.invokeExact(env, value)).address();
        } catch (Throwable failure) {
            return 0;
        }
    }

    private static long ref(Object value) {
        long ref = Natives.ref(value);
        if (ref == 0) throw new IllegalStateException("NewGlobalRef failed");
        return ref;
    }

    private void registerNatives() throws Throwable {
        Class.forName(Natives.class.getName(), true, Natives.class.getClassLoader());
        MemorySegment env = jni();
        MemorySegment stub = LINKER.upcallStub(MethodHandles.lookup().findVirtual(FfmJvmti.class, "globalRef",
                MethodType.methodType(long.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)).bindTo(this),
            FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS, ADDRESS), ARENA);
        String signature = "L" + Natives.class.getName().replace('.', '/') + ";";
        MethodHandle deleteLocal = call(env, JNI_DELETE_LOCAL_REF, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        MethodHandle deallocate = call(ti, TI_DEALLOCATE, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        MethodHandle register = call(env, JNI_REGISTER_NATIVES, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));
        MethodHandle getSignature = call(ti, TI_GET_CLASS_SIGNATURE, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        int registered = 0;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment count = arena.allocate(JAVA_INT);
            MemorySegment array = arena.allocate(ADDRESS);
            check((int) call(ti, TI_GET_LOADED_CLASSES, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS)).invokeExact(ti, count, array), "GetLoadedClasses");
            int total = count.get(JAVA_INT, 0);
            MemorySegment classes = array.get(ADDRESS, 0).reinterpret(ADDRESS.byteSize() * total);
            MemorySegment sig = arena.allocate(ADDRESS);
            MemorySegment method = arena.allocate(ADDRESS.byteSize() * 3);
            method.set(ADDRESS, 0, ARENA.allocateFrom("ref"));
            method.set(ADDRESS, ADDRESS.byteSize(), ARENA.allocateFrom("(Ljava/lang/Object;)J"));
            method.set(ADDRESS, ADDRESS.byteSize() * 2, stub);
            for (int i = 0; i < total; i++) {
                MemorySegment type = classes.getAtIndex(ADDRESS, i);
                if ((int) getSignature.invokeExact(ti, type, sig, MemorySegment.NULL) == 0) {
                    MemorySegment text = sig.get(ADDRESS, 0);
                    if (signature.equals(text.reinterpret(Long.MAX_VALUE).getString(0)) && (int) register.invokeExact(env, type, method, 1) == 0) registered++;
                    int ignored = (int) deallocate.invokeExact(ti, text);
                }
                deleteLocal.invokeExact(env, type);
            }
            int ignored = (int) deallocate.invokeExact(ti, array.get(ADDRESS, 0));
        }
        if (registered == 0) throw new IllegalStateException("could not register jvmti bridge natives");
        deleteGlobal(ref(FfmJvmti.class));
    }

    private void deleteGlobal(long ref) throws Throwable {
        deleteGlobalRef.invokeExact(jni(), MemorySegment.ofAddress(ref));
    }

    @Override
    public String name() {
        return "jvmti (ffm)";
    }

    @Override
    public boolean canRedefine() {
        return true;
    }

    @Override
    public synchronized void redefine(Map<Class<?>, byte[]> definitions) throws Exception {
        if (definitions.isEmpty()) return;
        List<Long> refs = new ArrayList<>();
        try (Arena arena = Arena.ofConfined()) {
            long size = 24;
            MemorySegment table = arena.allocate(size * definitions.size(), 8);
            int index = 0;
            for (Map.Entry<Class<?>, byte[]> entry : definitions.entrySet()) {
                long ref = ref(entry.getKey());
                refs.add(ref);
                byte[] bytes = entry.getValue();
                MemorySegment slot = table.asSlice(size * index++, size);
                slot.set(JAVA_LONG, 0, ref);
                slot.set(JAVA_INT, 8, bytes.length);
                slot.set(ADDRESS, 16, arena.allocateFrom(JAVA_BYTE, bytes));
            }
            int error = (int) redefineClasses.invokeExact(ti, definitions.size(), table);
            if (error != 0) throw new IllegalStateException("RedefineClasses failed with jvmti error " + error + describe(error));
        } catch (Exception e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        } finally {
            for (long ref : refs) {
                try {
                    deleteGlobal(ref);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String describe(int error) {
        return switch (error) {
            case 60 -> " (invalid class format)";
            case 61 -> " (circular class definition)";
            case 62 -> " (fails verification)";
            case 63 -> " (method added, schema change)";
            case 64 -> " (schema change)";
            case 66 -> " (hierarchy change)";
            case 67 -> " (method deleted)";
            case 68 -> " (unsupported version)";
            case 69 -> " (class name changed)";
            case 70 -> " (class modifiers changed)";
            case 71 -> " (method modifiers changed)";
            case 72 -> " (class attribute changed)";
            default -> "";
        };
    }
}
