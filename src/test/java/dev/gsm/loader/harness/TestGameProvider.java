package dev.gsm.loader.harness;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import net.fabricmc.loader.impl.FormattedException;
import net.fabricmc.loader.impl.game.GameProvider;
import net.fabricmc.loader.impl.game.patch.GameTransformer;
import net.fabricmc.loader.impl.launch.FabricLauncher;
import net.fabricmc.loader.impl.metadata.BuiltinModMetadata;
import net.fabricmc.loader.impl.util.Arguments;

public final class TestGameProvider implements GameProvider {
    private static final String ENTRYPOINT = "dev.gsm.loader.dummygame.DummyGameMain";
    private final GameTransformer transformer = new GameTransformer();
    private Arguments arguments;
    private Path gameDir;
    private Path gameJar;
    private String mcVersion;

    @Override
    public String getGameId() {
        return "minecraft";
    }

    @Override
    public String getGameName() {
        return "Minecraft";
    }

    @Override
    public String getRawGameVersion() {
        return mcVersion;
    }

    @Override
    public String getNormalizedGameVersion() {
        return mcVersion;
    }

    @Override
    public Collection<BuiltinMod> getBuiltinMods() {
        List<BuiltinMod> mods = new ArrayList<>();
        mods.add(new BuiltinMod(
            Collections.singletonList(gameJar),
            new BuiltinModMetadata.Builder("minecraft", mcVersion).setName("Minecraft").build()
        ));
        String extra = System.getProperty("gsm.test.extraMods", "");
        if (!extra.isBlank()) {
            for (String entry : extra.split(",")) {
                String trimmed = entry.trim();
                int eq = trimmed.indexOf('=');
                if (eq > 0) {
                    String id = trimmed.substring(0, eq).trim();
                    String ver = trimmed.substring(eq + 1).trim();
                    mods.add(new BuiltinMod(
                        Collections.emptyList(),
                        new BuiltinModMetadata.Builder(id, ver).setName(id).build()
                    ));
                }
            }
        }
        return mods;
    }

    @Override
    public String getEntrypoint() {
        return ENTRYPOINT;
    }

    @Override
    public Path getLaunchDirectory() {
        return gameDir;
    }

    @Override
    public boolean requiresUrlClassLoader() {
        return false;
    }

    @Override
    public Set<BuiltinTransform> getBuiltinTransforms(String className) {
        if (className.startsWith("dev.gsm.loader.dummygame.")) {
            return Set.of(BuiltinTransform.CLASS_TWEAKS);
        }
        return Collections.emptySet();
    }

    @Override
    public boolean isEnabled() {
        return System.getProperty("gsm.test.gameDir") != null;
    }

    @Override
    public boolean locateGame(FabricLauncher launcher, String[] args) {
        String dir = System.getProperty("gsm.test.gameDir");
        String jar = System.getProperty("gsm.test.gameJar");
        if (dir == null || jar == null) {
            return false;
        }
        this.gameDir = Path.of(dir).toAbsolutePath().normalize();
        this.gameJar = Path.of(jar).toAbsolutePath().normalize();
        this.mcVersion = System.getProperty("gsm.test.mcVersion", "26.2");
        this.arguments = new Arguments();
        this.arguments.parse(args);
        return true;
    }

    @Override
    public void initialize(FabricLauncher launcher) {
        launcher.setValidParentClassPath(launcher.getClassPath());
        transformer.locateEntrypoints(launcher, Collections.singletonList(gameJar));
    }

    @Override
    public GameTransformer getEntrypointTransformer() {
        return transformer;
    }

    @Override
    public void unlockClassPath(FabricLauncher launcher) {
        launcher.addToClassPath(gameJar);
        String extraJar = System.getProperty("gsm.test.extraGameJar");
        if (extraJar != null && !extraJar.isBlank()) {
            launcher.addToClassPath(Path.of(extraJar).toAbsolutePath().normalize());
        }
    }

    @Override
    public void launch(ClassLoader loader) {
        try {
            Class<?> mainClass = loader.loadClass(ENTRYPOINT);
            MethodHandle invoker = MethodHandles.lookup()
                .findStatic(mainClass, "main", MethodType.methodType(void.class, String[].class));
            invoker.invokeExact(arguments.toArray());
        } catch (Throwable t) {
            throw new FormattedException("Test game launch failed", t);
        }
    }

    @Override
    public Arguments getArguments() {
        return arguments;
    }

    @Override
    public String[] getLaunchArguments(boolean sanitize) {
        return arguments.toArray();
    }

    @Override
    public String getRuntimeNamespace(String defaultNs) {
        return "official";
    }

    @Override
    public String getDefaultModDistributionNamespace(String defaultNs) {
        return "official";
    }

    @Override
    public boolean canOpenErrorGui() {
        return false;
    }

    @Override
    public boolean hasAwtSupport() {
        return false;
    }
}
