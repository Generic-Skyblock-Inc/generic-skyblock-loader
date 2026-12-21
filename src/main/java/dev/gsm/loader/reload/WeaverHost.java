package dev.gsm.loader.reload;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;

final class WeaverHost implements AutoCloseable {
    private static final String ENTRY = "dev.gsm.loader.reload.weaver.WeaverEntry";
    private static final String SERVICES = "META-INF/services/";
    private static final String OWN_SERVICES = "hotreload-weaver/services/";

    private static final ThreadLocal<String> WEAVING = new ThreadLocal<>();

    private final String label;
    private final WeaverClassLoader loader;
    private final Function<Object[], Object> weaver;
    private final Set<String> targets;

    @SuppressWarnings("unchecked")
    WeaverHost(ModSource source, String holderPrefix, Set<String> modClasses, boolean lenient) throws Exception {
        this.label = source.modId + (lenient ? " leniently" : "");
        ClassLoader knot = FabricLauncherBase.getLauncher().getTargetClassLoader();
        List<URL> urls = new ArrayList<>();
        urls.add(codeSource(ClassLoader.getSystemClassLoader(), "org/spongepowered/asm/launch/MixinBootstrap.class", knot));
        urls.add(codeSource(knot, "com/llamalad7/mixinextras/MixinExtrasBootstrap.class", ClassLoader.getSystemClassLoader()));
        urls.add(WeaverHost.class.getProtectionDomain().getCodeSource().getLocation());
        this.loader = new WeaverClassLoader(urls.toArray(new URL[0]), ClassLoader.getSystemClassLoader(), urls.get(urls.size() - 1));
        Map<String, Object> env = new HashMap<>();
        env.put("modId", source.modId);
        env.put("lenient", lenient);
        env.put("configs", source.mixinConfigs);
        env.put("holderPrefix", holderPrefix);
        env.put("modClasses", modClasses);
        env.put("mixinInterfaces", source.mixinInterfaces);
        env.put("knot", knot);
        env.put("resource", (Function<String, byte[]>) source::read);
        env.put("classBytes", (Function<String, byte[]>) WeaverHost::knotBytes);
        env.put("log", (BiConsumer<String, Object>) WeaverHost::log);
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            Class<?> entry = Class.forName(ENTRY, true, loader);
            this.weaver = (Function<Object[], Object>) entry.getConstructor(Map.class).newInstance(env);
        } finally {
            thread.setContextClassLoader(previous);
        }
        this.targets = (Set<String>) weaver.apply(new Object[]{"targets"});
    }

    Set<String> targets() {
        return targets;
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> weave(String internalName, byte[] bytes) {
        String outer = WEAVING.get();
        WEAVING.set("[" + label + " into " + internalName.replace('/', '.') + "] ");
        try {
            return (Map<String, Object>) weaver.apply(new Object[]{"weave", internalName, bytes});
        } finally {
            if (outer == null) WEAVING.remove();
            else WEAVING.set(outer);
        }
    }

    private static byte[] knotBytes(String internalName) {
        String name = internalName.replace('/', '.');
        try {
            byte[] raw = FabricLauncherBase.getLauncher().getClassByteArray(name, false);
            return raw != null ? raw : preMixinBytes(name);
        } catch (IllegalStateException early) {
            try (InputStream in = FabricLauncherBase.getLauncher().getTargetClassLoader().getResourceAsStream(internalName + ".class")) {
                return in == null ? null : in.readAllBytes();
            } catch (IOException e) {
                return null;
            }
        } catch (IOException e) {
            return preMixinBytes(name);
        }
    }

    private static byte[] preMixinBytes(String name) {
        try {
            return FabricLauncherBase.getLauncher().getClassByteArray(name, true);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void log(String level, Object payload) {
        String context = WEAVING.get() == null ? "" : WEAVING.get();
        if (payload instanceof Object[] parts) {
            if ("error".equals(level)) ReloadLog.error(context + parts[0], (Throwable) parts[1]);
            else ReloadLog.warn(context + parts[0], (Throwable) parts[1]);
            return;
        }
        String message = (context + payload).replace("%", "%%");
        switch (level) {
            case "error" -> ReloadLog.error(message);
            case "warn" -> ReloadLog.warn(message);
            default -> ReloadLog.debug(message);
        }
    }

    static URL codeSource(ClassLoader first, String resource, ClassLoader second) throws IOException {
        URL url = first.getResource(resource);
        if (url == null) url = second.getResource(resource);
        if (url == null) throw new IOException("could not locate " + resource);
        String text = url.toString();
        try {
            if (text.startsWith("jar:")) {
                String file = text.substring(4, text.indexOf("!/"));
                return URI.create(file).toURL();
            }
            Path path = Path.of(url.toURI());
            for (int i = 0; i < resource.split("/").length; i++) path = path.getParent();
            return path.toUri().toURL();
        } catch (Exception e) {
            throw new IOException("could not resolve code source of " + resource + " from " + url, e);
        }
    }

    @Override
    public void close() {
        try {
            loader.close();
        } catch (IOException ignored) {
        }
    }

    private static final class WeaverClassLoader extends URLClassLoader {
        static {
            registerAsParallelCapable();
        }

        private final URL frameworkRoot;

        WeaverClassLoader(URL[] urls, ClassLoader parent, URL frameworkRoot) {
            super("hotreload-weaver", urls, parent);
            this.frameworkRoot = frameworkRoot;
        }

        private static boolean isolated(String name) {
            return name.startsWith("org.spongepowered.") || name.startsWith("com.llamalad7.mixinextras.") || name.startsWith("dev.gsm.loader.reload.weaver.");
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!isolated(name)) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) loaded = findClass(name);
                if (resolve) resolveClass(loaded);
                return loaded;
            }
        }

        @Override
        public URL getResource(String name) {
            if (name.startsWith(SERVICES)) return findResource(OWN_SERVICES + name.substring(SERVICES.length()));
            URL own = findResource(name);
            return own != null ? own : super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (name.startsWith(SERVICES)) {
                List<URL> own = new ArrayList<>();
                for (URL url : Collections.list(findResources(OWN_SERVICES + name.substring(SERVICES.length())))) {
                    if (url.toString().contains(frameworkRoot.getPath())) own.add(url);
                }
                return Collections.enumeration(own);
            }
            return super.getResources(name);
        }
    }
}
