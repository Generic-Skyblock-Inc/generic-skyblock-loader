package dev.gsm.loader;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.discovery.ModDiscoverer;
import net.fabricmc.loader.impl.discovery.ModResolutionException;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.metadata.DependencyOverrides;
import net.fabricmc.loader.impl.metadata.VersionOverrides;
import net.fabricmc.loader.impl.util.LoaderUtil;

final class FabricModInjector {
    private FabricModInjector() {}

    static List<ModContainerImpl> inject(FabricLoaderImpl loader, Path gsmJar, Path processedModsDir) {
        Path normalizedJar = LoaderUtil.normalizeExistingPath(gsmJar);
        List<ModCandidateImpl> discovered = discoverModTree(loader, normalizedJar);
        List<ModCandidateImpl> toInject = selectCandidatesToInject(loader, discovered);
        validateDependencies(loader, toInject);
        extractNestedCandidates(toInject, processedModsDir);

        List<ModContainerImpl> containers = new ArrayList<>(toInject.size());
        for (ModCandidateImpl candidate : toInject) {
            for (Path path : candidate.getPaths()) {
                FabricLauncherBase.getLauncher().addToClassPath(path);
            }
            containers.add(new ModContainerImpl(candidate));
        }

        registerContainers(loader, containers);
        return containers;
    }

    private static List<ModCandidateImpl> discoverModTree(FabricLoaderImpl loader, Path normalizedJar) {
        ModDiscoverer discoverer = new ModDiscoverer(
            new VersionOverrides(),
            new DependencyOverrides(loader.getConfigDir())
        );
        addSingleJarFinder(discoverer, normalizedJar);
        Map<String, Set<ModCandidateImpl>> envDisabled = new HashMap<>();
        try {
            return discoverer.discoverMods(loader, envDisabled);
        } catch (ModResolutionException e) {
            throw new LoaderException("failed to analyze gsm jar " + normalizedJar.getFileName() + ": " + e.getMessage(), e);
        }
    }

    private static void addSingleJarFinder(ModDiscoverer discoverer, Path normalizedJar) {
        try {
            ClassLoader cl = ModDiscoverer.class.getClassLoader();
            Class<?> finderType = Class.forName("net.fabricmc.loader.impl.discovery.ModCandidateFinder", false, cl);
            Class<?> consumerType = Class.forName("net.fabricmc.loader.impl.discovery.ModCandidateFinder$ModCandidateConsumer", false, cl);
            Method accept = consumerType.getMethod("accept", List.class, boolean.class);
            accept.setAccessible(true);
            Object finder = Proxy.newProxyInstance(cl, new Class<?>[]{finderType}, (proxy, method, args) -> {
                if ("findCandidates".equals(method.getName()) && args != null && args.length == 1) {
                    accept.invoke(args[0], Collections.singletonList(normalizedJar), false);
                }
                return null;
            });
            Method addFinder = ModDiscoverer.class.getMethod("addCandidateFinder", finderType);
            addFinder.invoke(discoverer, finder);
        } catch (ReflectiveOperationException e) {
            throw new LoaderException("failed to configure fabric mod discoverer", e);
        }
    }

    private static List<ModCandidateImpl> selectCandidatesToInject(FabricLoaderImpl loader, List<ModCandidateImpl> discovered) {
        Map<String, ModCandidateImpl> byId = new LinkedHashMap<>();
        for (ModCandidateImpl candidate : discovered) {
            if (candidate.isBuiltin()) {
                continue;
            }
            String id = candidate.getId();
            if (!JarVerifier.TARGET_MOD_ID.equals(id) && loader.isModLoaded(id)) {
                continue;
            }
            ModCandidateImpl previous = byId.get(id);
            if (previous == null || candidate.getVersion().compareTo(previous.getVersion()) > 0) {
                byId.put(id, candidate);
            }
        }
        if (!byId.containsKey(JarVerifier.TARGET_MOD_ID)) {
            throw new LoaderException("downloaded jar did not contain a client-compatible gsm mod");
        }
        return new ArrayList<>(byId.values());
    }

    static void validateDependencies(FabricLoaderImpl loader, List<ModCandidateImpl> candidates) {
        Map<String, Version> incoming = new HashMap<>();
        for (ModCandidateImpl candidate : candidates) {
            incoming.put(candidate.getId(), candidate.getVersion());
            for (String provides : candidate.getProvides()) {
                incoming.putIfAbsent(provides, candidate.getVersion());
            }
        }

        List<String> problems = new ArrayList<>();
        for (ModCandidateImpl candidate : candidates) {
            String sourceLabel = candidate.getId() + " " + candidate.getVersion().getFriendlyString();
            for (ModDependency dependency : candidate.getMetadata().getDependencies()) {
                ModDependency.Kind kind = dependency.getKind();
                if (kind != ModDependency.Kind.DEPENDS && kind != ModDependency.Kind.BREAKS) {
                    continue;
                }
                Version installed = resolveInstalledVersion(loader, incoming, dependency.getModId());
                if (kind == ModDependency.Kind.DEPENDS) {
                    if (installed == null) {
                        problems.add(sourceLabel + " requires " + dependency.getModId() + " " + dependency.getVersionRequirements() + " (not installed)");
                    } else if (!dependency.matches(installed)) {
                        problems.add(sourceLabel + " requires " + dependency.getModId() + " " + dependency.getVersionRequirements() + " (found " + installed.getFriendlyString() + ")");
                    }
                } else if (installed != null && dependency.matches(installed)) {
                    problems.add(sourceLabel + " conflicts with " + dependency.getModId() + " " + installed.getFriendlyString());
                }
            }
        }

        for (ModContainer existing : loader.getAllMods()) {
            String existingLabel = existing.getMetadata().getId() + " " + existing.getMetadata().getVersion().getFriendlyString();
            for (ModDependency dependency : existing.getMetadata().getDependencies()) {
                if (dependency.getKind() != ModDependency.Kind.BREAKS) {
                    continue;
                }
                Version target = incoming.get(dependency.getModId());
                if (target != null && dependency.matches(target)) {
                    problems.add(existingLabel + " conflicts with " + dependency.getModId() + " " + target.getFriendlyString());
                }
            }
        }

        if (!problems.isEmpty()) {
            throw new LoaderException("incompatible environment for gsm:\n - " + String.join("\n - ", problems));
        }
    }

    private static Version resolveInstalledVersion(FabricLoaderImpl loader, Map<String, Version> incoming, String modId) {
        Optional<ModContainer> existing = loader.getModContainer(modId);
        if (existing.isPresent()) {
            return existing.get().getMetadata().getVersion();
        }
        return incoming.get(modId);
    }

    private static void extractNestedCandidates(List<ModCandidateImpl> candidates, Path processedModsDir) {
        for (ModCandidateImpl candidate : candidates) {
            if (candidate.hasPath()) {
                continue;
            }
            try {
                Path extracted = candidate.copyToDir(processedModsDir, false);
                candidate.setPaths(Collections.singletonList(LoaderUtil.normalizeExistingPath(extracted)));
            } catch (IOException e) {
                throw new LoaderException("failed to extract nested library " + candidate.getId() + ": " + e.getMessage(), e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void registerContainers(FabricLoaderImpl loader, List<ModContainerImpl> containers) {
        try {
            Field modsField = FabricLoaderImpl.class.getDeclaredField("mods");
            modsField.setAccessible(true);
            List<ModContainerImpl> currentMods = (List<ModContainerImpl>) modsField.get(loader);
            List<ModContainerImpl> updatedMods = new ArrayList<>(currentMods.size() + containers.size());
            updatedMods.addAll(currentMods);
            updatedMods.addAll(containers);
            modsField.set(loader, updatedMods);

            Field modMapField = FabricLoaderImpl.class.getDeclaredField("modMap");
            modMapField.setAccessible(true);
            Map<String, ModContainerImpl> modMap = (Map<String, ModContainerImpl>) modMapField.get(loader);
            for (ModContainerImpl container : containers) {
                modMap.put(container.getMetadata().getId(), container);
                for (String provides : container.getMetadata().getProvides()) {
                    modMap.putIfAbsent(provides, container);
                }
            }

            registerInjectedLanguageAdapters(loader, containers);
        } catch (ReflectiveOperationException e) {
            throw new LoaderException("failed to register gsm into fabric loader", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void registerInjectedLanguageAdapters(FabricLoaderImpl loader, List<ModContainerImpl> containers) throws ReflectiveOperationException {
        boolean hasAdapters = false;
        for (ModContainerImpl container : containers) {
            if (!container.getMetadata().getLanguageAdapterDefinitions().isEmpty()) {
                hasAdapters = true;
                break;
            }
        }
        if (!hasAdapters) {
            return;
        }
        Field adapterMapField = FabricLoaderImpl.class.getDeclaredField("adapterMap");
        adapterMapField.setAccessible(true);
        Map<String, LanguageAdapter> adapterMap = (Map<String, LanguageAdapter>) adapterMapField.get(loader);
        ClassLoader targetCl = FabricLauncherBase.getLauncher().getTargetClassLoader();
        for (ModContainerImpl container : containers) {
            for (Map.Entry<String, String> entry : container.getMetadata().getLanguageAdapterDefinitions().entrySet()) {
                if (adapterMap.containsKey(entry.getKey())) {
                    throw new LoaderException("duplicate language adapter key: " + entry.getKey());
                }
                LanguageAdapter adapter = (LanguageAdapter) Class.forName(entry.getValue(), true, targetCl)
                    .getDeclaredConstructor()
                    .newInstance();
                adapterMap.put(entry.getKey(), adapter);
            }
        }
    }
}
