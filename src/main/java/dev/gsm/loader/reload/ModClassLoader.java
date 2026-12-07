package dev.gsm.loader.reload;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

final class ModClassLoader extends URLClassLoader {
    static {
        registerAsParallelCapable();
    }

    private final Set<String> stable;
    private final Set<String> blocked;
    private final Set<String> own;
    private final Map<String, byte[]> generated = new ConcurrentHashMap<>();

    ModClassLoader(String name, ModSource source, ClassLoader parent) {
        super(name, source.urls(), parent);
        this.stable = dotted(source.mixinInterfaces);
        Set<String> mixins = dotted(source.mixinClasses);
        mixins.removeAll(stable);
        this.blocked = mixins;
        this.own = dotted(source.classes);
    }

    private static Set<String> dotted(Set<String> internal) {
        Set<String> out = ConcurrentHashMap.newKeySet();
        for (String name : internal) out.add(name.replace('/', '.'));
        return out;
    }

    void addGenerated(String internalName, byte[] bytes) {
        generated.put(internalName.replace('/', '.'), bytes);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (blocked.contains(name)) throw new ClassNotFoundException(name + " is a mixin class and cannot be loaded directly");
        if (stable.contains(name) || !(own.contains(name) || generated.containsKey(name))) return super.loadClass(name, resolve);
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                byte[] bytes = generated.get(name);
                loaded = bytes != null ? defineClass(name, bytes, 0, bytes.length) : findClass(name);
            }
            if (resolve) resolveClass(loaded);
            return loaded;
        }
    }

    @Override
    public URL getResource(String name) {
        URL own = findResource(name);
        return own != null ? own : super.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        List<URL> urls = new ArrayList<>(Collections.list(findResources(name)));
        ClassLoader parent = getParent();
        if (parent != null) {
            for (URL url : Collections.list(parent.getResources(name))) {
                if (!urls.contains(url)) urls.add(url);
            }
        }
        return Collections.enumeration(urls);
    }
}
