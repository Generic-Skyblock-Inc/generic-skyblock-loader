package dev.gsm.loader.reload;

import java.io.IOException;
import java.nio.file.Files;
import java.io.File;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import dev.gsm.loader.reload.rt.FieldSlots;
import dev.gsm.loader.reload.rt.Linker;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;

final class ReloadableMod {
    final String modId;
    final List<Path> bootPaths;
    private final Path snapshotRoot;
    private final ClassPipeline pipeline;
    private final ClassLoader knot;
    private volatile Generation current;
    private int counter;
    private boolean reloading;
    volatile HotReload.ThreadSweep lastSweep;
    volatile List<Path> updatedPaths;

    ReloadableMod(String modId, List<Path> bootPaths, Path snapshotRoot, ClassPipeline pipeline, ClassLoader knot) {
        this.modId = modId;
        this.bootPaths = List.copyOf(bootPaths);
        this.snapshotRoot = snapshotRoot;
        this.pipeline = pipeline;
        this.knot = knot;
    }

    Generation current() {
        return current;
    }

    void boot(List<Path> paths, String label) throws Exception {
        ModSource source = ModSource.open(modId, paths, snapshotRoot, label);
        try {
            current = Generation.create(modId, ++counter, source, knot);
        } catch (Exception | LinkageError e) {
            source.close();
            throw e;
        }
        Linker.install(modId, target -> {
            Generation generation = pipeline.pending.getOrDefault(modId, current);
            return generation == null ? null : generation.holder(target);
        });
    }

    <T> T createEntrypoint(String value, Class<T> type) throws Exception {
        return instantiate(current, value, type);
    }

    private static <T> T instantiate(Generation generation, String value, Class<T> type) throws Exception {
        String className = value;
        String member = null;
        int split = value.indexOf("::");
        if (split >= 0) {
            className = value.substring(0, split);
            member = value.substring(split + 2);
        }
        Class<?> owner = Class.forName(className, true, generation.loader);
        if (member == null) {
            try {
                Field instance = owner.getDeclaredField("INSTANCE");
                if (Modifier.isStatic(instance.getModifiers()) && type.isAssignableFrom(instance.getType())) {
                    instance.setAccessible(true);
                    return type.cast(instance.get(null));
                }
            } catch (NoSuchFieldException ignored) {
            }
            if (!type.isAssignableFrom(owner)) throw new IllegalArgumentException(className + " is not a " + type.getName());
            var constructor = owner.getDeclaredConstructor();
            constructor.setAccessible(true);
            return type.cast(constructor.newInstance());
        }
        for (Field field : owner.getDeclaredFields()) {
            if (field.getName().equals(member) && Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                return type.cast(field.get(null));
            }
        }
        for (Method method : owner.getDeclaredMethods()) {
            if (method.getName().equals(member) && Modifier.isStatic(method.getModifiers())) {
                method.setAccessible(true);
                return MethodHandleProxies.asInterfaceInstance(type, MethodHandles.lookup().unreflect(method));
            }
        }
        throw new NoSuchFieldException(value);
    }

    List<Path> reloadPaths() {
        String property = System.getProperty("hotreload." + modId + ".source");
        if (property == null || property.isBlank()) return updatedPaths != null ? updatedPaths : bootPaths;
        List<Path> paths = new ArrayList<>();
        for (String part : property.split(File.pathSeparator)) {
            if (!part.isBlank()) paths.add(Path.of(part.strip()));
        }
        return paths;
    }

    HotReload.Result reload() {
        List<Path> paths = reloadPaths();
        return reload(paths, paths.toString());
    }

    HotReload.Result reload(List<Path> paths, String label) {
        return reload(paths, label, null);
    }

    synchronized HotReload.Result reload(List<Path> paths, String label, String sha256) {
        if (!ClientBridge.onClientThread()) throw new IllegalStateException("hot reload must run on the client thread");
        if (reloading) return result(false, "a reload of " + modId + " is already running", 0);
        reloading = true;
        long started = System.nanoTime();
        Generation previous = current;
        try {
            ModSource source;
            try {
                source = ModSource.open(modId, paths, snapshotRoot, label, sha256);
            } catch (Exception e) {
                return result(false, "could not read " + modId + " from " + label + ": " + e.getMessage(), started);
            }
            Generation next;
            try {
                next = Generation.create(modId, ++counter, source, knot);
            } catch (Throwable e) {
                source.close();
                ReloadLog.error("hot reload: could not prepare " + modId + " from " + label, e);
                return result(false, "mixin setup failed: " + rootMessage(e), started);
            }
            Plan plan;
            try {
                plan = publish(previous, next);
            } catch (Throwable e) {
                next.closeWeaver();
                next.closeLoader();
                ReloadLog.error("hot reload: " + modId + " cannot be swapped in", e);
                return result(false, rootMessage(e), started);
            }
            long prepared = System.nanoTime();
            try {
                teardown(previous);
                activate(next, plan);
            } catch (Throwable failure) {
                ReloadLog.error("hot reload: " + modId + " generation " + next.id + " failed to start, restoring generation " + previous.id + " code", failure);
                HotReload.Result restored = restore(previous, next);
                return restored != null ? restored : result(false, modId + " is broken until restart: " + rootMessage(failure), started);
            }
            retire(previous);
            Teardown.attempt("update mod metadata version", () -> Teardown.updateVersion(modId, next.source.version));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            long prepareMillis = TimeUnit.NANOSECONDS.toMillis(prepared - started);
            ReloadLog.info("hot reload: %s %s -> generation %d in %d ms (prepare %d ms, swap %d ms, %d classes redefined, %d call sites relinked)",
                modId, next.source.version, next.id, millis, prepareMillis, millis - prepareMillis, plan.redefinitions.size(), plan.relinked);
            String assets = previous.source.assetsHash.equals(next.source.assetsHash) ? "" : ", " + refreshAssets(next);
            return result(true, "reloaded " + modId + " " + next.source.version + " in " + millis + " ms (" + plan.redefinitions.size() + " classes redefined" + assets + ")", started);
        } finally {
            reloading = false;
        }
    }

    private static final class Plan {
        final Map<Class<?>, byte[]> redefinitions = new LinkedHashMap<>();
        final Map<String, byte[]> currentBytes = new HashMap<>();
        final List<ClassPipeline.Woven> woven = new ArrayList<>();
        int relinked;
    }

    private Plan plan(Generation previous, Generation next) throws Exception {
        List<String> bundled = new ArrayList<>();
        for (ModSource.Nested jar : next.source.nested) {
            String problem = nestedProblem(previous.source, jar);
            if (problem != null) bundled.add(problem);
        }
        if (!bundled.isEmpty()) throw new RestartRequired("bundled jars changed: " + String.join(", ", bundled));
        if (!Objects.equals(previous.source.accessWidenerHash, next.source.accessWidenerHash)) {
            throw new RestartRequired("access widener changed");
        }
        List<String> unmet = new ArrayList<>();
        for (Map.Entry<String, List<String>> dependency : next.source.depends.entrySet()) {
            var installed = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer(dependency.getKey());
            if (installed.isEmpty()) {
                unmet.add(dependency.getKey() + " (not installed)");
                continue;
            }
            var version = installed.get().getMetadata().getVersion();
            boolean matches = dependency.getValue().isEmpty();
            for (String range : dependency.getValue()) {
                try {
                    if (net.fabricmc.loader.api.metadata.version.VersionPredicate.parse(range).test(version)) matches = true;
                } catch (net.fabricmc.loader.api.VersionParsingException e) {
                    unmet.add(dependency.getKey() + " has unparsable range " + range);
                }
            }
            if (!matches) unmet.add(dependency.getKey() + " " + dependency.getValue() + " (found " + version.getFriendlyString() + ")");
        }
        if (!unmet.isEmpty()) throw new RestartRequired("dependencies not satisfied: " + String.join(", ", unmet));
        for (String itf : union(previous.source.mixinInterfaces, next.source.mixinInterfaces)) {
            if (!Objects.equals(previous.source.interfaceHashes.get(itf), next.source.interfaceHashes.get(itf)) && loaded(itf.replace('/', '.'))) {
                throw new RestartRequired("mixin interface " + itf.replace('/', '.') + " changed, restart required ("
                    + previous.source.interfaceHashes.get(itf) + " -> " + next.source.interfaceHashes.get(itf) + " from " + next.source.paths + ")");
            }
        }
        Set<String> names = new HashSet<>();
        for (String target : union(previous.targets, next.targets)) names.add(target.replace('.', '/'));
        Map<String, Class<?>> loaded = new HashMap<>();
        for (String name : names) {
            Class<?> type = pipeline.loadedInKnot(name);
            if (type != null) loaded.put(name, type);
        }
        List<String> missing = new ArrayList<>();
        for (String name : loaded.keySet()) {
            if (!pipeline.base.containsKey(name)) missing.add(name);
        }
        Map<String, byte[]> captured = pipeline.captureOriginals(missing);
        for (Map.Entry<String, byte[]> entry : captured.entrySet()) {
            pipeline.base.put(entry.getKey(), entry.getValue());
            pipeline.current.put(entry.getKey(), entry.getValue());
            pipeline.shapes.put(entry.getKey(), ClassPipeline.shape(entry.getValue()));
        }
        Plan plan = new Plan();
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, Class<?>> entry : loaded.entrySet()) {
            String name = entry.getKey();
            byte[] base = pipeline.base.get(name);
            if (base == null) {
                problems.add(name + ": original bytes unavailable");
                continue;
            }
            ClassPipeline.Woven woven;
            try {
                woven = pipeline.weave(name, base, Map.of(modId, next));
            } catch (Throwable e) {
                problems.add(name.replace('/', '.') + ": " + rootMessage(e));
                continue;
            }
            if (next.degraded.contains(name) && !previous.degraded.contains(name)) {
                problems.add(name.replace('/', '.') + ": a mixin injector no longer finds its target (see log)");
                continue;
            }
            String before = pipeline.shapes.get(name);
            String after = ClassPipeline.shape(woven.bytes());
            if (!after.equals(before)) {
                problems.add(name.replace('/', '.') + " changes shape (restart required): " + ClassPipeline.shapeDiff(before, after));
                continue;
            }
            plan.woven.add(woven);
            byte[] currentBytes = pipeline.current.get(name);
            if (!Arrays.equals(currentBytes, woven.bytes())) {
                if (Boolean.getBoolean("hotreload.dumpChanges")) dumpChange(name, currentBytes, woven.bytes());
                plan.redefinitions.put(entry.getValue(), woven.bytes());
                plan.currentBytes.put(name, woven.bytes());
            }
        }
        if (!plan.redefinitions.isEmpty() && !pipeline.redefiner.canRedefine()) {
            List<String> changed = new ArrayList<>();
            for (Class<?> type : plan.redefinitions.keySet()) changed.add(type.getName());
            problems.add("no class redefinition available (" + pipeline.redefiner.name() + "), restart required to change mixins on " + changed);
        }
        if (!problems.isEmpty()) throw new RestartRequired(String.join("\n", problems));
        return plan;
    }

    private String nestedProblem(ModSource previous, ModSource.Nested jar) {
        for (ModSource.Nested old : previous.nested) {
            if (old.sha256().equals(jar.sha256()) || (jar.id() != null && jar.id().equals(old.id()) && Objects.equals(jar.version(), old.version()))) return null;
        }
        if (jar.id() != null) {
            var installed = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer(jar.id());
            if (installed.isPresent()) {
                String version = installed.get().getMetadata().getVersion().getFriendlyString();
                return version.equals(jar.version()) ? null : jar.id() + " " + version + " -> " + jar.version();
            }
        }
        if (jar.sampleClass() != null && knot.getResource(jar.sampleClass()) != null) return null;
        return jar.label() + " is new";
    }

    synchronized HotReload.Preflight preflight(List<Path> paths, String label) {
        Generation previous = current;
        ModSource source;
        try {
            source = ModSource.open(modId, paths, null, label);
        } catch (Exception e) {
            return new HotReload.Preflight(false, false, "could not read " + label + ": " + e.getMessage());
        }
        Generation next;
        try {
            next = Generation.create(modId, 0, source, knot);
        } catch (Throwable e) {
            source.close();
            return new HotReload.Preflight(false, false, "mixin setup failed: " + rootMessage(e));
        }
        try {
            plan(previous, next);
            return new HotReload.Preflight(true, false, null);
        } catch (RestartRequired e) {
            return new HotReload.Preflight(false, true, e.getMessage());
        } catch (Throwable e) {
            ReloadLog.warn("hot reload: preflight of " + modId + " from " + label + " failed", e);
            return new HotReload.Preflight(false, false, rootMessage(e));
        } finally {
            next.closeWeaver();
            next.closeLoader();
        }
    }

    private String refreshAssets(Generation generation) {
        try {
            Teardown.refreshAssets(modId, generation.source.paths);
            return "assets changed, reloading resources";
        } catch (Throwable e) {
            ReloadLog.warn("hot reload: could not reload resources of " + modId, e);
            return "assets changed: press F3+T to see them (" + rootMessage(e) + ")";
        }
    }

    private void dumpChange(String name, byte[] before, byte[] after) {
        try {
            Path dir = snapshotRoot == null ? Path.of(".hotreload", "changes") : snapshotRoot.resolveSibling("changes");
            Files.createDirectories(dir);
            String base = name.replace('/', '.') + "-" + counter;
            Files.write(dir.resolve(base + "-before.class"), before);
            Files.write(dir.resolve(base + "-after.class"), after);
            ReloadLog.info("hot reload: %s changed, dumped to %s", name.replace('/', '.'), dir);
        } catch (IOException e) {
            ReloadLog.debug("hot reload: could not dump %s: %s", name, e);
        }
    }

    private Plan publish(Generation previous, Generation next) throws Exception {
        pipeline.lock();
        try {
            Plan plan = plan(previous, next);
            pipeline.pending.put(modId, next);
            return plan;
        } finally {
            pipeline.unlock();
        }
    }

    private void activate(Generation next, Plan plan) throws Throwable {
        pipeline.lock();
        try {
            for (ClassPipeline.Woven woven : plan.woven) pipeline.install(woven);
            if (!plan.redefinitions.isEmpty()) {
                pipeline.redefiner.redefine(plan.redefinitions);
                pipeline.current.putAll(plan.currentBytes);
            }
            current = next;
            FieldSlots.reset(modId);
            plan.relinked = Linker.relink(modId);
        } finally {
            pipeline.pending.remove(modId);
            pipeline.unlock();
        }
        start(next);
    }

    private HotReload.Result restore(Generation previous, Generation failed) {
        long started = System.nanoTime();
        pipeline.pending.remove(modId);
        attemptTeardown(failed);
        try {
            ModSource source = ModSource.open(modId, previous.source.paths, null, previous.source.label);
            Generation again = Generation.create(modId, ++counter, source, knot);
            activate(again, publish(current, again));
            retire(previous);
            retire(failed);
            return result(false, "reload failed, restored " + modId + " " + again.source.version + " (generation " + again.id + "), check the log", started);
        } catch (Throwable restoreFailure) {
            ReloadLog.error("hot reload: could not restore " + modId, restoreFailure);
            return null;
        }
    }

    private void attemptTeardown(Generation generation) {
        try {
            teardown(generation);
        } catch (Throwable e) {
            ReloadLog.warn("hot reload: teardown of a failed generation threw", e);
        }
    }

    private void teardown(Generation generation) throws ReflectiveOperationException {
        ClassLoader owner = generation.loader;
        Teardown.attempt("close screen", () -> Teardown.closeScreen(owner));
        for (String[] entry : generation.source.entrypoints.getOrDefault("hotreload:unload", List.of())) {
            Teardown.attempt("run unload entrypoint " + entry[1], () -> {
                instantiate(generation, entry[1], Runnable.class).run();
                return null;
            });
        }
        if (HotReloadFramework.clientStarted) Teardown.attempt("run client stopping listeners", () -> {
            Teardown.fireClientStopping(owner);
            return null;
        });
        Teardown.attempt("remove fabric listeners", () -> Teardown.removeListeners(owner));
        Teardown.attempt("remove key mappings", () -> ClientHooks.removeKeys(owner));
        Teardown.attempt("undo hud layers", () -> ClientHooks.undoHud(owner));
        Teardown.attempt("remove resource reload listeners", () -> Teardown.removeReloadListeners(owner));
        Teardown.attempt("release textures", () -> Teardown.releaseTextures(owner));
        Teardown.attempt("remove sound listeners", () -> Teardown.removeSoundListeners(owner));
        Teardown.attempt("clear entrypoint caches", () -> Teardown.clearEntrypointCaches(modId));
    }

    private void start(Generation generation) throws Throwable {
        ClientHooks.lateRegistration = true;
        try {
            for (String[] entry : generation.source.entrypoints.getOrDefault("main", List.of())) {
                instantiate(generation, entry[1], ModInitializer.class).onInitialize();
            }
            for (String[] entry : generation.source.entrypoints.getOrDefault("client", List.of())) {
                instantiate(generation, entry[1], ClientModInitializer.class).onInitializeClient();
            }
            if (HotReloadFramework.clientStarted) Teardown.attempt("replay client started", () -> {
                Teardown.fireClientStarted(generation.loader);
                return null;
            });
            Teardown.attempt("replay join", () -> {
                Teardown.fireJoin(generation.loader);
                return null;
            });
        } finally {
            ClientHooks.lateRegistration = false;
        }
        Teardown.attempt("rebuild client commands", () -> {
            Teardown.rebuildCommands();
            return null;
        });
        Teardown.attempt("resize screen", () -> {
            Teardown.resizeScreen();
            return null;
        });
    }

    private static final Cleaner CLEANER = Cleaner.create();

    private void retire(Generation generation) {
        generation.closeWeaver();
        ModClassLoader loader = generation.loader;
        Teardown.attempt("guard queued client tasks", () -> Teardown.guardQueuedTasks(loader));
        CLEANER.register(loader, generation.source::close);
        String name = loader.getName();
        WeakReference<ClassLoader> reference = new WeakReference<>(loader);
        Thread sweeper = new Thread(() -> {
            sweep(reference);
            if (Boolean.getBoolean("hotreload.leakCheck")) leakCheck(reference, name);
        }, "hotreload-sweep-" + name);
        sweeper.setDaemon(true);
        sweeper.start();
    }

    private void sweep(WeakReference<ClassLoader> reference) {
        ClassLoader loader = reference.get();
        if (loader == null) return;
        try {
            lastSweep = Threads.sweep(loader);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void leakCheck(WeakReference<ClassLoader> reference, String name) {
        long begin = System.nanoTime();
        boolean collected = false;
        try {
            Thread.sleep(2000);
            for (int attempt = 0; attempt < 20 && !collected; attempt++) {
                System.gc();
                Thread.sleep(500);
                collected = reference.get() == null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
        if (collected) ReloadLog.info("hot reload: leak check ok, %s was garbage collected after %d ms", name, waited);
        else ReloadLog.warn("hot reload: leak check failed, %s is still reachable after %d ms", name, waited);
    }

    private boolean loaded(String dotted) {
        return pipeline.loadedInKnot(dotted) != null;
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> out = new HashSet<>(first);
        out.addAll(second);
        return out;
    }

    private HotReload.Result result(boolean success, String message, long started) {
        long millis = started == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        Generation generation = current;
        return new HotReload.Result(success, message, generation == null ? null : generation.source.version, millis, generation == null ? 0 : generation.id);
    }

    static String rootMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String message = root.getMessage();
        return root.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    static final class RestartRequired extends Exception {
        RestartRequired(String message) {
            super(message);
        }
    }
}
