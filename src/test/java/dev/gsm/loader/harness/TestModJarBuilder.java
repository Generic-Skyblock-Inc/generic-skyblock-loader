package dev.gsm.loader.harness;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

public final class TestModJarBuilder {
    private TestModJarBuilder() {}

    public static Path buildDummyGameJar(Path workDir) throws IOException {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("dev/gsm/loader/dummygame/DummyGameTarget.java", """
            package dev.gsm.loader.dummygame;

            import java.util.ArrayList;
            import java.util.List;

            public final class DummyGameTarget {
                public static String greeting() {
                    return "vanilla";
                }

                public static String appendTag(String base) {
                    List<String> tags = new ArrayList<>();
                    tags.add(base);
                    collectTags(tags);
                    return String.join("+", tags);
                }

                public static void collectTags(List<String> tags) {}

                private static String widenedSecret() {
                    return "widened-ok";
                }
            }
            """);
        sources.put("dev/gsm/loader/dummygame/DummyGameMain.java", """
            package dev.gsm.loader.dummygame;

            import java.io.OutputStream;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.util.Properties;
            import net.fabricmc.api.ClientModInitializer;
            import net.fabricmc.loader.api.FabricLoader;
            import net.fabricmc.loader.api.ModContainer;
            import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
            import net.fabricmc.loader.impl.FabricLoaderImpl;
            import org.spongepowered.asm.mixin.Mixins;
            import org.spongepowered.asm.mixin.transformer.Config;

            public final class DummyGameMain {
                public static void main(String[] args) throws Exception {
                    FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
                    loader.prepareModInit(loader.getGameDir(), new DummyGameMain());
                    String mode = System.getProperty("gsm.test.mode", "synthetic");
                    Properties report = new Properties();
                    report.setProperty("gsmLoaded", Boolean.toString(loader.isModLoaded("gsm")));
                    loader.getModContainer("gsm").ifPresent(c -> {
                        report.setProperty("gsmVersion", c.getMetadata().getVersion().getFriendlyString());
                        c.findPath("assets/gsm/lang/en_us.json").ifPresent(path -> {
                            try {
                                report.setProperty("assetFound", "true");
                                report.setProperty("assetLength", Integer.toString(Files.readString(path).length()));
                            } catch (Exception e) {
                                report.setProperty("assetError", e.toString());
                            }
                        });
                    });

                    boolean preLaunchRegistered = loader.getEntrypointContainers("preLaunch", PreLaunchEntrypoint.class)
                        .stream().anyMatch(c -> "gsm".equals(c.getProvider().getMetadata().getId()));
                    boolean clientRegistered = loader.getEntrypointContainers("client", ClientModInitializer.class)
                        .stream().anyMatch(c -> "gsm".equals(c.getProvider().getMetadata().getId()));
                    report.setProperty("preLaunchRegistered", Boolean.toString(preLaunchRegistered));
                    report.setProperty("clientRegistered", Boolean.toString(clientRegistered));

                    if ("synthetic".equals(mode)) {
                        loader.invokeEntrypoints("client", ClientModInitializer.class, ClientModInitializer::onInitializeClient);
                        report.setProperty("mixinGreeting", DummyGameTarget.greeting());
                        report.setProperty("mixinChain", DummyGameTarget.appendTag("start"));
                        report.setProperty("preLaunchRan", System.getProperty("gsm.synthetic.preLaunchRan", "false"));
                        report.setProperty("clientInitRan", System.getProperty("gsm.synthetic.clientInitRan", "false"));
                        report.setProperty("nestedLoaded", Boolean.toString(loader.isModLoaded("gsm_nested_dep")));
                        report.setProperty("nestedVersion", loader.getModContainer("gsm_nested_dep")
                            .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse(""));
                        report.setProperty("nestedValue", System.getProperty("gsm.synthetic.nestedValue", ""));
                        report.setProperty("alphaPreLaunch", System.getProperty("alpha.preLaunch", "false"));
                        report.setProperty("alphaClient", System.getProperty("alpha.client", "false"));
                        report.setProperty("alphaWidened", System.getProperty("alpha.widened", ""));
                        report.setProperty("alphaAsset", System.getProperty("alpha.asset", ""));
                        report.setProperty("zebraPreLaunch", System.getProperty("zebra.preLaunch", "false"));
                        report.setProperty("zebraClient", System.getProperty("zebra.client", "false"));
                        report.setProperty("zebraSeesGsm", System.getProperty("zebra.seesGsm", "false"));
                        java.util.Set<String> seenIds = new java.util.HashSet<>();
                        boolean duplicateIds = false;
                        boolean allRootsOk = true;
                        for (ModContainer mod : loader.getAllMods()) {
                            if (!seenIds.add(mod.getMetadata().getId())) {
                                duplicateIds = true;
                            }
                            if (mod.getOrigin().getKind() == net.fabricmc.loader.api.metadata.ModOrigin.Kind.PATH
                                && !mod.getOrigin().getPaths().isEmpty()) {
                                if (mod.getRootPaths().isEmpty()) {
                                    allRootsOk = false;
                                }
                            }
                        }
                        report.setProperty("duplicateModIds", Boolean.toString(duplicateIds));
                        report.setProperty("allModRootsOk", Boolean.toString(allRootsOk));
                    } else if ("real-gsm".equals(mode)) {
                        report.setProperty("skijaSharedLoaded", Boolean.toString(loader.isModLoaded("io_github_humbleui_skija-shared")));
                        report.setProperty("skijaTypesLoaded", Boolean.toString(loader.isModLoaded("io_github_humbleui_types")));
                        Class<?> rect = Class.forName("io.github.humbleui.types.Rect", false, DummyGameMain.class.getClassLoader());
                        report.setProperty("skijaRectClass", rect.getName());
                        boolean hasGsmMixin = false;
                        for (Config config : Mixins.getConfigs()) {
                            if ("gsm.mixins.json".equals(config.getName())) {
                                hasGsmMixin = true;
                            }
                        }
                        if (!hasGsmMixin) {
                            var loaded = loader.getModContainer("gsm");
                            if (loaded.isPresent()) {
                                hasGsmMixin = loaded.get().getMetadata() instanceof net.fabricmc.loader.impl.metadata.LoaderModMetadata meta
                                    && meta.getMixinConfigs(net.fabricmc.api.EnvType.CLIENT).contains("gsm.mixins.json");
                            }
                        }
                        report.setProperty("gsmMixinDeclared", Boolean.toString(hasGsmMixin));
                        java.util.Set<String> seenIds = new java.util.HashSet<>();
                        boolean duplicateIds = false;
                        for (ModContainer mod : loader.getAllMods()) {
                            if (!seenIds.add(mod.getMetadata().getId())) {
                                duplicateIds = true;
                            }
                        }
                        report.setProperty("duplicateModIds", Boolean.toString(duplicateIds));
                        report.setProperty("totalMods", Integer.toString(loader.getAllMods().size()));
                        report.setProperty("alphaPreLaunch", System.getProperty("alpha.preLaunch", "false"));
                        report.setProperty("zebraPreLaunch", System.getProperty("zebra.preLaunch", "false"));
                        report.setProperty("mixinChain", DummyGameTarget.appendTag("start"));
                    }

                    Thread.sleep(Long.getLong("gsm.test.waitMillis", 0));
                    Path resultFile = Path.of(System.getProperty("gsm.test.resultFile"));
                    Files.createDirectories(resultFile.getParent());
                    try (OutputStream out = Files.newOutputStream(resultFile)) {
                        report.store(out, null);
                    }
                }
            }
            """);

        Path classesDir = compile(workDir.resolve("game-compile"), sources, System.getProperty("java.class.path"));
        Path jarPath = workDir.resolve("dummy-game.jar");
        packJar(jarPath, classesDir, Map.of());
        return jarPath;
    }

    public static byte[] buildSyntheticGsmJar(Path workDir, Path dummyGameJar, String version) throws IOException {
        return buildSyntheticGsmJar(workDir, dummyGameJar, version, ">=26.2 <26.3");
    }

    public static byte[] buildSyntheticGsmJar(Path workDir, Path dummyGameJar, String version, String minecraftRange) throws IOException {
        Map<String, String> nestedSources = Map.of(
            "dev/gsm/nested/NestedHelper.java", """
                package dev.gsm.nested;

                public final class NestedHelper {
                    public static String value() {
                        return "nested-ok";
                    }
                }
                """
        );
        Path nestedClasses = compile(workDir.resolve("nested-compile-" + version), nestedSources, System.getProperty("java.class.path"));
        byte[] nestedJarBytes = packJarToBytes(
            nestedClasses,
            Map.of(
                "fabric.mod.json",
                "{\"schemaVersion\":1,\"id\":\"gsm_nested_dep\",\"version\":\"1.0.0\",\"name\":\"Nested Dep\"}".getBytes(StandardCharsets.UTF_8)
            )
        );
        Path nestedJarPath = workDir.resolve("gsm-nested-1.0.0.jar");
        Files.write(nestedJarPath, nestedJarBytes);

        String classpath = System.getProperty("java.class.path")
            + java.io.File.pathSeparator + dummyGameJar
            + java.io.File.pathSeparator + nestedJarPath;

        Map<String, String> gsmSources = new LinkedHashMap<>();
        gsmSources.put("dev/gsm/SyntheticPreLaunch.java", """
            package dev.gsm;

            import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

            public final class SyntheticPreLaunch implements PreLaunchEntrypoint {
                @Override
                public void onPreLaunch() {
                    System.setProperty("gsm.synthetic.preLaunchRan", "true");
                }
            }
            """);
        gsmSources.put("dev/gsm/SyntheticGsmMod.java", """
            package dev.gsm;

            import dev.gsm.nested.NestedHelper;
            import net.fabricmc.api.ClientModInitializer;

            public final class SyntheticGsmMod implements ClientModInitializer {
                @Override
                public void onInitializeClient() {
                    System.setProperty("gsm.synthetic.clientInitRan", "true");
                    System.setProperty("gsm.synthetic.nestedValue", NestedHelper.value());
                }
            }
            """);
        gsmSources.put("dev/gsm/mixin/DummyGameTargetMixin.java", """
            package dev.gsm.mixin;

            import dev.gsm.loader.dummygame.DummyGameTarget;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Inject;
            import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

            @Mixin(DummyGameTarget.class)
            public final class DummyGameTargetMixin {
                @Inject(method = "greeting", at = @At("HEAD"), cancellable = true)
                private static void gsm$overrideGreeting(CallbackInfoReturnable<String> cir) {
                    cir.setReturnValue("mixin-applied-%s");
                }
            }
            """.formatted(version));

        Path gsmClasses = compile(workDir.resolve("gsm-compile-" + version), gsmSources, classpath);

        Map<String, byte[]> extraResources = new LinkedHashMap<>();
        extraResources.put("fabric.mod.json", """
            {
              "schemaVersion": 1,
              "id": "gsm",
              "version": "%s",
              "name": "Generic SkyBlock Mod",
              "environment": "client",
              "entrypoints": {
                "preLaunch": ["dev.gsm.SyntheticPreLaunch"],
                "client": ["dev.gsm.SyntheticGsmMod"]
              },
              "mixins": ["gsm.mixins.json"],
              "depends": {
                "fabricloader": ">=0.19.5",
                "minecraft": "%s",
                "fabric-api": ">=0.161.0+26.2",
                "fabric-language-kotlin": ">=1.13.10+kotlin.2.3.20"
              },
              "jars": [
                {"file": "META-INF/jars/gsm-nested-1.0.0.jar"}
              ]
            }
            """.formatted(version, minecraftRange).getBytes(StandardCharsets.UTF_8));
        extraResources.put("gsm.mixins.json", """
            {
              "required": true,
              "package": "dev.gsm.mixin",
              "compatibilityLevel": "JAVA_21",
              "client": [
                "DummyGameTargetMixin"
              ],
              "injectors": {
                "defaultRequire": 1
              }
            }
            """.getBytes(StandardCharsets.UTF_8));
        extraResources.put("assets/gsm/lang/en_us.json", "{\"key.gsm.menu\":\"Open GSM\"}".getBytes(StandardCharsets.UTF_8));
        extraResources.put("META-INF/jars/gsm-nested-1.0.0.jar", nestedJarBytes);

        return packJarToBytes(gsmClasses, extraResources);
    }

    public static byte[] buildCompanionAlphaMod(Path workDir, Path dummyGameJar) throws IOException {
        Map<String, String> nestedSources = Map.of(
            "dev/gsm/nested/NestedHelper.java", """
                package dev.gsm.nested;

                public final class NestedHelper {
                    public static String value() {
                        return "nested-v2-from-alpha";
                    }
                }
                """
        );
        Path nestedClasses = compile(workDir.resolve("alpha-nested-compile"), nestedSources, System.getProperty("java.class.path"));
        byte[] nestedJarBytes = packJarToBytes(
            nestedClasses,
            Map.of(
                "fabric.mod.json",
                "{\"schemaVersion\":1,\"id\":\"gsm_nested_dep\",\"version\":\"2.0.0\",\"name\":\"Nested Dep v2\"}".getBytes(StandardCharsets.UTF_8)
            )
        );

        String classpath = System.getProperty("java.class.path") + java.io.File.pathSeparator + dummyGameJar;
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("com/example/alpha/AlphaLanguageAdapter.java", """
            package com.example.alpha;

            import net.fabricmc.loader.api.LanguageAdapter;
            import net.fabricmc.loader.api.LanguageAdapterException;
            import net.fabricmc.loader.api.ModContainer;

            public final class AlphaLanguageAdapter implements LanguageAdapter {
                @Override
                public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
                    try {
                        return type.cast(Class.forName(value, true, getClass().getClassLoader()).getDeclaredConstructor().newInstance());
                    } catch (Exception e) {
                        throw new LanguageAdapterException(e);
                    }
                }
            }
            """);
        sources.put("com/example/alpha/AlphaPreLaunch.java", """
            package com.example.alpha;

            import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

            public final class AlphaPreLaunch implements PreLaunchEntrypoint {
                @Override
                public void onPreLaunch() {
                    System.setProperty("alpha.preLaunch", "true");
                }
            }
            """);
        sources.put("com/example/alpha/AlphaClientMod.java", """
            package com.example.alpha;

            import dev.gsm.loader.dummygame.DummyGameTarget;
            import java.lang.reflect.Method;
            import java.nio.file.Files;
            import net.fabricmc.api.ClientModInitializer;
            import net.fabricmc.loader.api.FabricLoader;

            public final class AlphaClientMod implements ClientModInitializer {
                @Override
                public void onInitializeClient() {
                    System.setProperty("alpha.client", "true");
                    try {
                        Method secret = DummyGameTarget.class.getMethod("widenedSecret");
                        System.setProperty("alpha.widened", String.valueOf(secret.invoke(null)));
                    } catch (Exception e) {
                        System.setProperty("alpha.widened", "error:" + e);
                    }
                    FabricLoader.getInstance().getModContainer("alpha-mod")
                        .flatMap(c -> c.findPath("assets/alpha/info.txt"))
                        .ifPresent(p -> {
                            try {
                                System.setProperty("alpha.asset", Files.readString(p).trim());
                            } catch (Exception ignored) {
                            }
                        });
                }
            }
            """);
        sources.put("com/example/alpha/mixin/AlphaTargetMixin.java", """
            package com.example.alpha.mixin;

            import dev.gsm.loader.dummygame.DummyGameTarget;
            import java.util.List;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Inject;
            import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

            @Mixin(DummyGameTarget.class)
            public final class AlphaTargetMixin {
                @Inject(method = "collectTags", at = @At("HEAD"))
                private static void alpha$tag(List<String> tags, CallbackInfo ci) {
                    tags.add("alpha");
                }
            }
            """);

        Path classes = compile(workDir.resolve("alpha-compile"), sources, classpath);
        Map<String, byte[]> extra = new LinkedHashMap<>();
        extra.put("fabric.mod.json", """
            {
              "schemaVersion": 1,
              "id": "alpha-mod",
              "version": "1.0.0",
              "name": "Alpha Companion Mod",
              "environment": "client",
              "languageAdapters": {
                "alpha-lang": "com.example.alpha.AlphaLanguageAdapter"
              },
              "entrypoints": {
                "preLaunch": ["com.example.alpha.AlphaPreLaunch"],
                "client": [{"adapter": "alpha-lang", "value": "com.example.alpha.AlphaClientMod"}]
              },
              "accessWidener": "alpha.accesswidener",
              "mixins": ["alpha.mixins.json"],
              "jars": [
                {"file": "META-INF/jars/gsm-nested-2.0.0.jar"}
              ]
            }
            """.getBytes(StandardCharsets.UTF_8));
        extra.put("alpha.accesswidener", "accessWidener\tv2\tofficial\naccessible\tmethod\tdev/gsm/loader/dummygame/DummyGameTarget\twidenedSecret\t()Ljava/lang/String;\n".getBytes(StandardCharsets.UTF_8));
        extra.put("alpha.mixins.json", """
            {
              "required": true,
              "package": "com.example.alpha.mixin",
              "compatibilityLevel": "JAVA_21",
              "client": ["AlphaTargetMixin"],
              "injectors": {"defaultRequire": 1}
            }
            """.getBytes(StandardCharsets.UTF_8));
        extra.put("assets/alpha/info.txt", "alpha-asset-ok".getBytes(StandardCharsets.UTF_8));
        extra.put("META-INF/jars/gsm-nested-2.0.0.jar", nestedJarBytes);
        return packJarToBytes(classes, extra);
    }

    public static byte[] buildCompanionZebraMod(Path workDir, Path dummyGameJar) throws IOException {
        String classpath = System.getProperty("java.class.path") + java.io.File.pathSeparator + dummyGameJar;
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("com/example/zebra/ZebraLanguageAdapter.java", """
            package com.example.zebra;

            import net.fabricmc.loader.api.LanguageAdapter;
            import net.fabricmc.loader.api.LanguageAdapterException;
            import net.fabricmc.loader.api.ModContainer;

            public final class ZebraLanguageAdapter implements LanguageAdapter {
                @Override
                public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
                    try {
                        return type.cast(Class.forName(value, true, getClass().getClassLoader()).getDeclaredConstructor().newInstance());
                    } catch (Exception e) {
                        throw new LanguageAdapterException(e);
                    }
                }
            }
            """);
        sources.put("com/example/zebra/ZebraPreLaunch.java", """
            package com.example.zebra;

            import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

            public final class ZebraPreLaunch implements PreLaunchEntrypoint {
                @Override
                public void onPreLaunch() {
                    System.setProperty("zebra.preLaunch", "true");
                }
            }
            """);
        sources.put("com/example/zebra/ZebraClientMod.java", """
            package com.example.zebra;

            import net.fabricmc.api.ClientModInitializer;
            import net.fabricmc.loader.api.FabricLoader;

            public final class ZebraClientMod implements ClientModInitializer {
                @Override
                public void onInitializeClient() {
                    System.setProperty("zebra.client", "true");
                    System.setProperty("zebra.seesGsm", Boolean.toString(FabricLoader.getInstance().isModLoaded("gsm")));
                }
            }
            """);
        sources.put("com/example/zebra/mixin/ZebraTargetMixin.java", """
            package com.example.zebra.mixin;

            import dev.gsm.loader.dummygame.DummyGameTarget;
            import java.util.List;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            import org.spongepowered.asm.mixin.injection.Inject;
            import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

            @Mixin(DummyGameTarget.class)
            public final class ZebraTargetMixin {
                @Inject(method = "collectTags", at = @At("HEAD"))
                private static void zebra$tag(List<String> tags, CallbackInfo ci) {
                    tags.add("zebra");
                }
            }
            """);

        Path classes = compile(workDir.resolve("zebra-compile"), sources, classpath);
        Map<String, byte[]> extra = new LinkedHashMap<>();
        extra.put("fabric.mod.json", """
            {
              "schemaVersion": 1,
              "id": "zebra-mod",
              "version": "1.0.0",
              "name": "Zebra Companion Mod",
              "environment": "client",
              "languageAdapters": {
                "zebra-lang": "com.example.zebra.ZebraLanguageAdapter"
              },
              "entrypoints": {
                "preLaunch": ["com.example.zebra.ZebraPreLaunch"],
                "client": [{"adapter": "zebra-lang", "value": "com.example.zebra.ZebraClientMod"}]
              },
              "mixins": ["zebra.mixins.json"]
            }
            """.getBytes(StandardCharsets.UTF_8));
        extra.put("zebra.mixins.json", """
            {
              "required": true,
              "package": "com.example.zebra.mixin",
              "compatibilityLevel": "JAVA_21",
              "client": ["ZebraTargetMixin"],
              "injectors": {"defaultRequire": 1}
            }
            """.getBytes(StandardCharsets.UTF_8));
        return packJarToBytes(classes, extra);
    }

    public static byte[] buildBreaksGsmMod(String breaksRange) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("fabric.mod.json"));
            String json = """
                {
                  "schemaVersion": 1,
                  "id": "breaks-old-gsm",
                  "version": "1.0.0",
                  "name": "Breaks Old GSM",
                  "environment": "client",
                  "breaks": {
                    "gsm": "%s"
                  }
                }
                """.formatted(breaksRange);
            zip.write(json.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private static Path compile(Path dir, Map<String, String> sources, String classpath) throws IOException {
        Path srcDir = dir.resolve("src");
        Path outDir = dir.resolve("classes");
        Files.createDirectories(srcDir);
        Files.createDirectories(outDir);

        List<Path> sourceFiles = new ArrayList<>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path file = srcDir.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
            sourceFiles.add(file);
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK compiler unavailable");
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(sourceFiles);
            List<String> options = List.of("--release", "21", "-proc:none", "-cp", classpath, "-d", outDir.toString());
            Boolean ok = compiler.getTask(null, fileManager, diagnostics, options, null, units).call();
            if (!Boolean.TRUE.equals(ok)) {
                throw new IOException("Test compilation failed: " + diagnostics.getDiagnostics());
            }
        }
        return outDir;
    }

    private static void packJar(Path target, Path classesDir, Map<String, byte[]> extraEntries) throws IOException {
        Files.write(target, packJarToBytes(classesDir, extraEntries));
    }

    private static byte[] packJarToBytes(Path classesDir, Map<String, byte[]> extraEntries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            try (Stream<Path> walk = Files.walk(classesDir)) {
                for (Path file : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                    String name = classesDir.relativize(file).toString().replace('\\', '/');
                    zip.putNextEntry(new ZipEntry(name));
                    zip.write(Files.readAllBytes(file));
                    zip.closeEntry();
                }
            }
            for (Map.Entry<String, byte[]> entry : extraEntries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
