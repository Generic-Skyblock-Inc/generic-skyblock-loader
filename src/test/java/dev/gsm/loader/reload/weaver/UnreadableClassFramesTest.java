package dev.gsm.loader.reload.weaver;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

final class UnreadableClassFramesTest {
    private static final String CONFIG = "{\"required\":true,\"package\":\"framecase.mixin\",\"compatibilityLevel\":\"JAVA_21\",\"mixins\":[\"TargetMixin\"],\"injectors\":{\"defaultRequire\":1}}";

    @Test
    void untouchedMethodKeepsFramesWhenItsClassesAreUnreadable() throws Exception {
        Map<String, Object> env = new HashMap<>();
        env.put("modId", "demo");
        env.put("lenient", false);
        env.put("configs", List.of("framecase.mixins.json"));
        env.put("holderPrefix", "demo/holder/");
        env.put("modClasses", Set.of("framecase/mixin/TargetMixin"));
        env.put("mixinInterfaces", Set.of());
        env.put("knot", getClass().getClassLoader());
        env.put("resource", (Function<String, byte[]>) name -> name.equals("framecase.mixins.json")
            ? CONFIG.getBytes(StandardCharsets.UTF_8) : name.startsWith("framecase/mixin/") ? resource(name) : null);
        env.put("classBytes", (Function<String, byte[]>) name -> name.contains("Hidden") ? null : resource(name + ".class"));
        env.put("log", (BiConsumer<String, Object>) (level, message) -> System.out.println(level + " " + message));

        @SuppressWarnings("unchecked")
        Function<Object[], Object> entry = (Function<Object[], Object>) Class.forName(WeaverEntry.class.getName(), true, new IsolatedLoader()).getConstructor(Map.class).newInstance(env);
        Map<?, ?> result = (Map<?, ?>) entry.apply(new Object[]{"weave", "framecase/Target", mergedTarget()});
        assertFalse(((List<?>) result.get("outlined")).isEmpty());
        byte[] woven = (byte[]) result.get("bytes");
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                return name.equals("framecase.Target") && findLoadedClass(name) == null
                    ? defineClass(name, woven, 0, woven.length) : super.loadClass(name, resolve);
            }
        };
        assertDoesNotThrow(() -> Class.forName("framecase.Target", true, loader).getConstructor().newInstance());
    }

    static final class IsolatedLoader extends ClassLoader {
        private static final String SERVICES = "META-INF/services/";

        IsolatedLoader() {
            super(UnreadableClassFramesTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("org.spongepowered.") && !name.startsWith("com.llamalad7.") && !name.startsWith("dev.gsm.loader.reload.weaver.")) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) return loaded;
                byte[] bytes = resource(name.replace('.', '/') + ".class");
                if (bytes == null) throw new ClassNotFoundException(name);
                return defineClass(name, bytes, 0, bytes.length);
            }
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return super.getResources(name.startsWith(SERVICES) ? "hotreload-weaver/services/" + name.substring(SERVICES.length()) : name);
        }
    }

    private static byte[] mergedTarget() {
        ClassNode node = new ClassNode();
        new ClassReader(resource("framecase/Target.class")).accept(node, 0);
        for (MethodNode method : node.methods) {
            if (!method.name.equals("replace")) continue;
            AnnotationNode merged = new AnnotationNode("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;");
            merged.values = new ArrayList<>(List.of("mixin", "other.Mixin", "priority", 1000, "sessionId", "knot"));
            method.visibleAnnotations = new ArrayList<>(List.of(merged));
        }
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    static byte[] resource(String name) {
        try (InputStream in = UnreadableClassFramesTest.class.getClassLoader().getResourceAsStream(name)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
