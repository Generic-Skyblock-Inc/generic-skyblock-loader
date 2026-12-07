package dev.gsm.loader.reload;

import java.util.zip.ZipFile;
import dev.gsm.loader.reload.ClientHooks.Reflect;
import java.io.File;
import java.io.IOException;
import dev.gsm.loader.reload.jvm.Redefiner;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.metadata.EntrypointMetadata;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;

public final class HotReloadFramework {
    public static final String METADATA_KEY = "hotreload";
    public static final String ADAPTER_KEY = "hotreload";
    static final Map<String, ReloadableMod> MODS = Collections.synchronizedMap(new LinkedHashMap<>());
    static volatile ClassPipeline pipeline;
    static volatile boolean clientStarted;
    static volatile long bootMillis;
    private static boolean booted;

    private HotReloadFramework() {}

    public static synchronized void boot(FabricLoaderImpl loader) {
        if (booted) return;
        booted = true;
        if (Boolean.getBoolean("hotreload.disable")) {
            ReloadLog.info("hot reload: disabled by -Dhotreload.disable=true");
            return;
        }
        if (loader.getEnvironmentType() != EnvType.CLIENT) return;
        List<ModContainerImpl> candidates = new ArrayList<>();
        for (ModContainerImpl container : loader.getModsInternal()) {
            CustomValue value = container.getMetadata().getCustomValue(METADATA_KEY);
            if (value != null && value.getType() == CustomValue.CvType.BOOLEAN && value.getAsBoolean()) candidates.add(container);
        }
        if (candidates.isEmpty()) return;
        long started = System.nanoTime();
        Path work = loader.getGameDir().resolve(".hotreload");
        ClassLoader knot = FabricLauncherBase.getLauncher().getTargetClassLoader();
        if (!hookable(knot)) {
            ReloadLog.warn("hot reload: knot's mixin transformer cannot be hooked in this loader version, mods load normally");
            return;
        }
        Redefiner redefiner = "none".equals(System.getProperty("hotreload.redefiner")) ? Redefiner.NONE
            : Redefiner.lazy(reason -> ReloadLog.warn("hot reload: no class redefinition (%s), mixin handler bodies and mod code still reload, changing mixin shapes needs a restart", reason));
        Path snapshots = work.resolve("snapshots");
        clean(snapshots);
        ClassPipeline created = new ClassPipeline(redefiner, knot);
        for (ModContainerImpl container : candidates) {
            String modId = container.getMetadata().getId();
            List<Path> code = completePaths(container.getCodeSourcePaths(), knot);
            List<Path> paths = bootPaths(modId, code);
            ReloadableMod mod = new ReloadableMod(modId, code, Boolean.parseBoolean(System.getProperty("hotreload.snapshot", "true")) ? snapshots.resolve(modId) : null, created, knot);
            try {
                mod.boot(paths, paths.toString());
                detach(container);
            } catch (Throwable failure) {
                ReloadLog.error("hot reload: could not set up " + modId + ", it loads normally", failure);
                continue;
            }
            created.mods.add(mod);
            MODS.put(modId, mod);
            ReloadLog.info("hot reload: %s %s is reloadable (generation %d, %d mixin targets, %d mixin interfaces)",
                modId, mod.current().source.version, mod.current().id, mod.current().targets.size(), mod.current().source.mixinInterfaces.size());
        }
        if (MODS.isEmpty()) return;
        pipeline = created;
        registerAdapter(loader);
        if (loader.isDevelopmentEnvironment()) loader.getObjectShare().put("hotreload:request", (Consumer<String>) HotReload::request);
        bootMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        ReloadLog.info("hot reload: framework ready in %d ms", bootMillis);
    }

    static List<Path> completePaths(List<Path> paths, ClassLoader knot) {
        List<Path> out = new ArrayList<>(paths);
        try (ModSource probe = ModSource.open(paths.isEmpty() ? "?" : probeId(paths), paths, null, "probe")) {
            List<String> classes = new ArrayList<>();
            for (List<String[]> values : probe.entrypoints.values()) {
                for (String[] value : values) {
                    String name = value[1];
                    int split = name.indexOf("::");
                    classes.add((split >= 0 ? name.substring(0, split) : name).replace('.', '/'));
                }
            }
            classes.addAll(probe.mixinClasses);
            for (String type : classes) {
                String resource = type + ".class";
                boolean present = false;
                for (Path path : out) {
                    if (Files.isDirectory(path) ? Files.isRegularFile(path.resolve(resource)) : hasEntry(path, resource)) present = true;
                }
                if (present) continue;
                java.net.URL url = knot.getResource(resource);
                if (url == null || !"file".equals(url.getProtocol())) continue;
                Path root = Path.of(url.toURI());
                for (int i = 0; i < resource.split("/").length; i++) root = root.getParent();
                if (!out.contains(root)) out.add(root);
            }
        } catch (Exception e) {
            ReloadLog.debug("hot reload: could not probe class output dirs: %s", e);
        }
        return out;
    }

    private static String probeId(List<Path> paths) throws IOException {
        for (Path path : paths) {
            Path json = path.resolve("fabric.mod.json");
            if (Files.isRegularFile(json)) return String.valueOf(Json.object(Json.parse(Files.readString(json))).get("id"));
        }
        try (ZipFile zip = new ZipFile(paths.get(0).toFile())) {
            var entry = zip.getEntry("fabric.mod.json");
            return String.valueOf(Json.object(Json.parse(new String(zip.getInputStream(entry).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))).get("id"));
        }
    }

    private static boolean hasEntry(Path jar, String resource) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getEntry(resource) != null;
        } catch (IOException e) {
            return false;
        }
    }

    private static List<Path> bootPaths(String modId, List<Path> code) {
        String property = System.getProperty("hotreload." + modId + ".boot");
        if (property == null || property.isBlank()) return code;
        List<Path> paths = new ArrayList<>();
        for (String part : property.split(File.pathSeparator)) {
            if (!part.isBlank()) paths.add(Path.of(part.strip()));
        }
        return paths;
    }

    private static boolean hookable(ClassLoader knot) {
        try {
            Object delegate = Reflect.field(knot.getClass(), "delegate").get(knot);
            try {
                Reflect.field(delegate.getClass(), "mixinTransformer");
            } catch (NoSuchFieldException e) {
                Reflect.field(Class.forName("net.fabricmc.loader.impl.launch.knot.MixinServiceKnot", false, knot), "transformer");
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    static void installKnotHook() {
        ClassPipeline target = pipeline;
        if (target == null || target.knotTransformer != null) return;
        try {
            ClassLoader knot = target.knot;
            Field delegateField = Reflect.field(knot.getClass(), "delegate");
            Object delegate = delegateField.get(knot);
            Field transformerField = Reflect.field(delegate.getClass(), "mixinTransformer");
            Object owner = delegate;
            IMixinTransformer original = (IMixinTransformer) transformerField.get(delegate);
            if (original == null) {
                transformerField = Reflect.field(Class.forName("net.fabricmc.loader.impl.launch.knot.MixinServiceKnot", false, knot), "transformer");
                owner = null;
                original = (IMixinTransformer) transformerField.get(null);
            }
            if (original == null) throw new IllegalStateException("knot has no mixin transformer yet");
            IMixinTransformer wrapped = original;
            target.knotTransformer = original;
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(IMixinTransformer.class.getClassLoader(), new Class<?>[]{IMixinTransformer.class}, (self, method, args) -> {
                if (method.getName().equals("transformClassBytes") && args != null && args.length == 3) {
                    byte[] transformed = wrapped.transformClassBytes((String) args[0], (String) args[1], (byte[]) args[2]);
                    return target.onKnotClass((String) args[1], transformed);
                }
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        default -> "hotreload(" + wrapped + ")";
                    };
                }
                try {
                    return method.invoke(wrapped, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause();
                }
            });
            transformerField.set(owner, proxy);
            ReloadLog.info("hot reload: knot class pipeline hooked");
            for (ReloadableMod mod : target.mods) {
                for (String name : mod.current().targets) {
                    if (target.loadedInKnot(name) != null) ReloadLog.warn("hot reload: %s was loaded before the hook, %s mixins apply to it after the first reload", name, mod.modId);
                }
            }
        } catch (Throwable failure) {
            ReloadLog.error("hot reload: could not hook knot class loading, hot reload mixins will not apply", failure);
        }
    }

    private static void detach(ModContainerImpl container) throws ReflectiveOperationException {
        LoaderModMetadata metadata = container.getMetadata();
        Field mixins = Reflect.field(metadata.getClass(), "mixins");
        Field entrypoints = Reflect.field(metadata.getClass(), "entrypoints");
        @SuppressWarnings("unchecked")
        Map<String, List<EntrypointMetadata>> original = (Map<String, List<EntrypointMetadata>>) entrypoints.get(metadata);
        Map<String, List<EntrypointMetadata>> rewritten = new LinkedHashMap<>();
        for (Map.Entry<String, List<EntrypointMetadata>> entry : original.entrySet()) {
            List<EntrypointMetadata> list = new ArrayList<>();
            for (EntrypointMetadata point : entry.getValue()) list.add(new Entry(point.getValue()));
            rewritten.put(entry.getKey(), Collections.unmodifiableList(list));
        }
        mixins.set(metadata, Collections.emptyList());
        entrypoints.set(metadata, Collections.unmodifiableMap(rewritten));
    }

    private record Entry(String value) implements EntrypointMetadata {
        @Override
        public String getAdapter() {
            return ADAPTER_KEY;
        }

        @Override
        public String getValue() {
            return value;
        }
    }

    @SuppressWarnings("unchecked")
    private static void registerAdapter(FabricLoaderImpl loader) {
        try {
            Field field = Reflect.field(FabricLoaderImpl.class, "adapterMap");
            ((Map<String, LanguageAdapter>) field.get(loader)).put(ADAPTER_KEY, new HotReloadAdapter());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("could not register hot reload language adapter", e);
        }
    }

    private static void clean(Path dir) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException e) {
            ReloadLog.debug("hot reload: could not clean %s: %s", dir, e);
        }
    }
}
