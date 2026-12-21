package dev.gsm.loader.reload.weaver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gsm.loader.reload.rt.Linker;
import framecase.Screen;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

final class WrapMethodReplayTest {
    private final List<String> warnings = new ArrayList<>();

    @Test
    void wrapOperationInsideNewlyWrappedMethodSurvives() throws Exception {
        Object other = weaver("other", "framecase.other", "OtherWrapMixin");
        ClassNode node = new ClassNode();
        new ClassReader(UnreadableClassFramesTest.resource("framecase/WrapTarget.class")).accept(node, ClassReader.EXPAND_FRAMES);
        Object transformer = field(other, "transformer");
        Object environment = field(other, "environment");
        var transform = Arrays.stream(transformer.getClass().getMethods())
            .filter(m -> m.getName().equals("transformClass") && m.getParameterCount() == 3 && m.getParameterTypes()[2] == ClassNode.class).findFirst().orElseThrow();
        transform.setAccessible(true);
        transform.invoke(transformer, environment, "framecase.WrapTarget", node);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        node.accept(writer);

        @SuppressWarnings("unchecked")
        Function<Object[], Object> gsm = (Function<Object[], Object>) weaver("demo", "framecase.mixin", "WrapTargetMixin");
        Map<?, ?> result = (Map<?, ?>) gsm.apply(new Object[]{"weave", "framecase/WrapTarget", writer.toByteArray()});
        assertTrue(warnings.isEmpty(), warnings.toString());
        Map<String, byte[]> classes = Map.of("framecase.WrapTarget", (byte[]) result.get("bytes"),
            ((String) result.get("holderName")).replace('/', '.'), (byte[]) result.get("holder"));
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) return loaded;
                byte[] bytes = name.startsWith("dev.gsm.loader.reload.rt.") ? UnreadableClassFramesTest.resource(name.replace('.', '/') + ".class") : classes.get(name);
                return bytes == null ? super.loadClass(name, resolve) : defineClass(name, bytes, 0, bytes.length);
            }
        };
        Class<?> holder = loader.loadClass(((String) result.get("holderName")).replace('/', '.'));
        loader.loadClass(Linker.class.getName()).getMethod("install", String.class, Function.class).invoke(null, "demo", (Function<String, Class<?>>) target -> holder);
        Class<?> type = loader.loadClass("framecase.WrapTarget");
        Screen.CALLS.clear();
        type.getMethod("render", int.class).invoke(type.getConstructor().newInstance(), 3);
        assertEquals(List.of("gsm", "other", "draw 3"), Screen.CALLS);
    }

    private Object weaver(String modId, String mixinPackage, String mixin) throws Exception {
        String config = "{\"required\":true,\"package\":\"" + mixinPackage + "\",\"compatibilityLevel\":\"JAVA_21\",\"mixins\":[\"" + mixin + "\"],\"injectors\":{\"defaultRequire\":1}}";
        String folder = mixinPackage.replace('.', '/') + "/";
        Map<String, Object> env = new HashMap<>();
        env.put("modId", modId);
        env.put("lenient", false);
        env.put("configs", List.of(modId + ".mixins.json"));
        env.put("holderPrefix", modId + "/holder/");
        env.put("modClasses", Set.of(folder + mixin));
        env.put("mixinInterfaces", Set.of());
        env.put("knot", getClass().getClassLoader());
        env.put("resource", (Function<String, byte[]>) name -> name.equals(modId + ".mixins.json")
            ? config.getBytes(StandardCharsets.UTF_8) : name.startsWith(folder) ? UnreadableClassFramesTest.resource(name) : null);
        env.put("classBytes", (Function<String, byte[]>) name -> UnreadableClassFramesTest.resource(name + ".class"));
        env.put("log", (BiConsumer<String, Object>) (level, message) -> {
            if (level.equals("warn") || level.equals("error")) warnings.add(String.valueOf(message instanceof Object[] parts ? parts[0] : message));
        });
        return Class.forName(WeaverEntry.class.getName(), true, new UnreadableClassFramesTest.IsolatedLoader()).getConstructor(Map.class).newInstance(env);
    }

    private static Object field(Object owner, String name) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }
}
