package dev.gsm.loader.reload.weaver;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.platform.container.ContainerHandleVirtual;
import org.spongepowered.asm.launch.platform.container.IContainerHandle;
import org.spongepowered.asm.logging.ILogger;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.IMixinTransformerFactory;
import org.spongepowered.asm.service.IClassBytecodeProvider;
import org.spongepowered.asm.service.IClassProvider;
import org.spongepowered.asm.service.IAdviceProvider;
import org.spongepowered.asm.service.IClassTracker;
import org.spongepowered.asm.service.IFeatureValidator;
import org.spongepowered.asm.service.IMixinAuditTrail;
import org.spongepowered.asm.service.IMixinInternal;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.ITransformer;
import org.spongepowered.asm.service.ITransformerProvider;
import org.spongepowered.asm.util.ReEntranceLock;

public final class WeaverService implements IMixinService, IClassProvider, IClassBytecodeProvider, ITransformerProvider, IClassTracker {
    static volatile Map<String, Object> env;
    static volatile IMixinTransformer transformer;
    static final Map<String, byte[]> overrides = new ConcurrentHashMap<>();
    private static final Map<String, ILogger> loggers = new ConcurrentHashMap<>();

    private final ReEntranceLock lock = new ReEntranceLock(1);

    public WeaverService() {
    }

    @SuppressWarnings("unchecked")
    static byte[] modResource(String name) {
        return ((Function<String, byte[]>) env.get("resource")).apply(name);
    }

    @SuppressWarnings("unchecked")
    static byte[] classBytes(String internalName) {
        byte[] override = overrides.get(internalName);
        if (override != null) return override;
        byte[] own = modResource(internalName + ".class");
        if (own != null) return own;
        return ((Function<String, byte[]>) env.get("classBytes")).apply(internalName);
    }

    static ClassLoader knot() {
        return (ClassLoader) env.get("knot");
    }

    @SuppressWarnings("unchecked")
    static BiConsumer<String, Object> sink() {
        return (BiConsumer<String, Object>) env.get("log");
    }

    @Override
    public ClassNode getClassNode(String name) throws ClassNotFoundException, IOException {
        return getClassNode(name, true, 0);
    }

    @Override
    public ClassNode getClassNode(String name, boolean runTransformers) throws ClassNotFoundException, IOException {
        return getClassNode(name, runTransformers, 0);
    }

    @Override
    public ClassNode getClassNode(String name, boolean runTransformers, int readerFlags) throws ClassNotFoundException, IOException {
        byte[] bytes = classBytes(name.replace('.', '/'));
        if (bytes == null) throw new ClassNotFoundException(name);
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, readerFlags);
        return node;
    }

    @Override
    public URL[] getClassPath() {
        return new URL[0];
    }

    @Override
    public Class<?> findClass(String name) throws ClassNotFoundException {
        return findClass(name, true);
    }

    private static volatile ClassLoader pluginLoader;

    private static ClassLoader pluginLoader() {
        ClassLoader loader = pluginLoader;
        if (loader == null) {
            synchronized (WeaverService.class) {
                if (pluginLoader == null) {
                    pluginLoader = new ClassLoader("hotreload-weaver-mod", WeaverService.class.getClassLoader()) {
                        @Override
                        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                            synchronized (getClassLoadingLock(name)) {
                                Class<?> loaded = findLoadedClass(name);
                                if (loaded == null) {
                                    byte[] bytes = modResource(name.replace('.', '/') + ".class");
                                    loaded = bytes != null ? defineClass(name, bytes, 0, bytes.length) : super.loadClass(name, false);
                                }
                                if (resolve) resolveClass(loaded);
                                return loaded;
                            }
                        }
                    };
                }
                loader = pluginLoader;
            }
        }
        return loader;
    }

    @Override
    public Class<?> findClass(String name, boolean initialize) throws ClassNotFoundException {
        if (modResource(name.replace('.', '/') + ".class") != null) return Class.forName(name, initialize, pluginLoader());
        if (name.startsWith("org.spongepowered.") || name.startsWith("com.llamalad7.mixinextras.")) {
            return Class.forName(name, initialize, WeaverService.class.getClassLoader());
        }
        return Class.forName(name, initialize, knot());
    }

    @Override
    public Class<?> findAgentClass(String name, boolean initialize) throws ClassNotFoundException {
        return Class.forName(name, initialize, WeaverService.class.getClassLoader());
    }

    @Override
    public String getName() {
        return "HotReload/Fabric";
    }

    @Override
    public boolean isValid() {
        return true;
    }

    @Override
    public void prepare() {
    }

    @Override
    public MixinEnvironment.Phase getInitialPhase() {
        return MixinEnvironment.Phase.PREINIT;
    }

    @Override
    public void offer(IMixinInternal internal) {
        if (internal instanceof IMixinTransformerFactory factory) {
            transformer = factory.createTransformer();
        }
    }

    @Override
    public void init() {
    }

    @Override
    public void beginPhase() {
    }

    @Override
    public void checkEnv(Object bootSource) {
    }

    @Override
    public ReEntranceLock getReEntranceLock() {
        return lock;
    }

    @Override
    public IClassProvider getClassProvider() {
        return this;
    }

    @Override
    public IClassBytecodeProvider getBytecodeProvider() {
        return this;
    }

    @Override
    public ITransformerProvider getTransformerProvider() {
        return this;
    }

    @Override
    public IClassTracker getClassTracker() {
        return this;
    }

    @Override
    public IMixinAuditTrail getAuditTrail() {
        return null;
    }

    @Override
    public IFeatureValidator getFeatureValidator() {
        return IFeatureValidator.ALLOW_ALL;
    }

    @Override
    public IAdviceProvider getAdviceProvider() {
        return (required, requiredString) -> "update the hot reload framework";
    }

    @Override
    public Collection<String> getPlatformAgents() {
        return Collections.emptyList();
    }

    @Override
    public IContainerHandle getPrimaryContainer() {
        return new ContainerHandleVirtual("hotreload");
    }

    @Override
    public Collection<IContainerHandle> getMixinContainers() {
        return Collections.emptyList();
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        byte[] own = modResource(name);
        if (own != null && Boolean.TRUE.equals(env.get("lenient")) && ((List<?>) env.get("configs")).contains(name)) {
            String text = new String(own, StandardCharsets.UTF_8);
            text = text.replaceAll("\"defaultRequire\"\\s*:\\s*\\d+", "\"defaultRequire\": 0");
            own = text.getBytes(StandardCharsets.UTF_8);
        }
        if (own != null) return new ByteArrayInputStream(own);
        return knot().getResourceAsStream(name);
    }

    @Override
    public void registerInvalidClass(String className) {
    }

    @Override
    public boolean isClassLoaded(String className) {
        return false;
    }

    @Override
    public String getClassRestrictions(String className) {
        return "";
    }

    @Override
    public Collection<ITransformer> getTransformers() {
        return Collections.emptyList();
    }

    @Override
    public Collection<ITransformer> getDelegatedTransformers() {
        return Collections.emptyList();
    }

    @Override
    public void addTransformerExclusion(String name) {
    }

    @Override
    public String getSideName() {
        return "CLIENT";
    }

    @Override
    public MixinEnvironment.CompatibilityLevel getMinCompatibilityLevel() {
        return MixinEnvironment.CompatibilityLevel.JAVA_8;
    }

    @Override
    public MixinEnvironment.CompatibilityLevel getMaxCompatibilityLevel() {
        return MixinEnvironment.CompatibilityLevel.JAVA_25;
    }

    @Override
    public ILogger getLogger(String name) {
        return loggers.computeIfAbsent(name, id -> new WeaverLogger(id, sink()));
    }
}
