package dev.gsm.loader.reload.weaver;

import com.llamalad7.mixinextras.MixinExtrasBootstrap;
import com.llamalad7.mixinextras.service.MixinExtrasService;
import com.llamalad7.mixinextras.sugar.impl.ref.LocalRefClassGenerator;
import com.llamalad7.mixinextras.utils.ClassGenUtils;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.util.Printer;
import org.objectweb.asm.util.Textifier;
import org.objectweb.asm.util.TraceMethodVisitor;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.FabricUtil;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.Config;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.transformers.MixinClassWriter;

public final class WeaverEntry implements Function<Object[], Object> {
    private static final String MX_GENERATED = "com/llamalad7/mixinextras/sugar/impl/ref/generated/";
    private static final String MIXIN_SYNTHETIC = "org/spongepowered/asm/synthetic/";

    private final String modId;
    private final String holderPrefix;
    private final Set<String> modClasses;
    private final Set<String> mixinInterfaces;
    private final IMixinTransformer transformer;
    private final MixinEnvironment environment;
    private final Set<String> targets = new TreeSet<>();
    private final RedirectReplay replay;

    @SuppressWarnings("unchecked")
    public WeaverEntry(Map<String, Object> env) throws ReflectiveOperationException {
        WeaverService.env = env;
        this.modId = (String) env.get("modId");
        this.holderPrefix = (String) env.get("holderPrefix");
        this.modClasses = (Set<String>) env.get("modClasses");
        this.mixinInterfaces = (Set<String>) env.get("mixinInterfaces");
        String previousService = System.getProperty("mixin.service");
        String previousBootstrap = System.getProperty("mixin.bootstrapService");
        System.setProperty("mixin.service", WeaverService.class.getName());
        System.setProperty("mixin.bootstrapService", WeaverBootstrap.class.getName());
        try {
            MixinBootstrap.init();
            MixinExtrasBootstrap.init();
            for (String config : (List<String>) env.get("configs")) Mixins.addConfiguration(config);
            for (Config config : Mixins.getConfigs()) {
                config.getConfig().decorate(FabricUtil.KEY_MOD_ID, modId);
                config.getConfig().decorate(FabricUtil.KEY_COMPATIBILITY, FabricUtil.COMPATIBILITY_LATEST);
            }
            Method gotoPhase = MixinEnvironment.class.getDeclaredMethod("gotoPhase", MixinEnvironment.Phase.class);
            gotoPhase.setAccessible(true);
            gotoPhase.invoke(null, MixinEnvironment.Phase.INIT);
            gotoPhase.invoke(null, MixinEnvironment.Phase.DEFAULT);
        } finally {
            restore("mixin.service", previousService);
            restore("mixin.bootstrapService", previousBootstrap);
        }
        this.transformer = WeaverService.transformer;
        if (transformer == null) throw new IllegalStateException("mixin did not offer a transformer");
        this.environment = MixinEnvironment.getCurrentEnvironment();
        List<Config> configs = List.copyOf(Mixins.getConfigs());
        transformer.couldTransformClass(environment, "hotreload.Probe");
        this.replay = new RedirectReplay(WeaverService::classBytes, WeaverService.sink());
        RedirectReplay.install(transformer.getExtensions(), replay);
        for (Config config : configs) targets.addAll(config.getConfig().getTargets());
    }

    private boolean pregenerated;

    private void pregenerateLocalRefs() {
        if (pregenerated) return;
        try {
            MixinExtrasService.getInstance();
        } catch (IllegalStateException notReady) {
            return;
        }
        pregenerated = true;
        for (String descriptor : new String[]{"Z", "B", "C", "S", "I", "J", "F", "D", "Ljava/lang/Object;"}) {
            try {
                LocalRefClassGenerator.getForType(Type.getType(descriptor));
            } catch (Throwable failure) {
                WeaverService.sink().accept("warn", "[weaver] could not pregenerate local ref impl for " + descriptor + ": " + failure);
            }
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    @Override
    public Object apply(Object[] args) {
        return switch ((String) args[0]) {
            case "targets" -> Set.copyOf(targets);
            case "weave" -> weave((String) args[1], (byte[]) args[2]);
            default -> throw new IllegalArgumentException("unknown weaver op " + args[0]);
        };
    }

    private synchronized Map<String, Object> weave(String internal, byte[] input) {
        String dotted = internal.replace('/', '.');
        boolean target = targets.contains(dotted);
        boolean mixinInterface = mixinInterfaces.contains(internal);
        if (!target && !mixinInterface) return null;
        WeaverService.overrides.put(internal, input);
        try {
            ClassNode base = read(input, 0);
            ClassNode node = read(input, ClassReader.EXPAND_FRAMES);
            if (target) markClinit(node);
            boolean changed = transformer.transformClass(environment, dotted, node);
            pregenerateLocalRefs();
            Map<String, Object> result = new HashMap<>();
            if (mixinInterface && !target) {
                result.put("bytes", changed ? keepUntouchedCode(base, write(node)) : input);
                result.put("kind", "interface");
                return result;
            }
            Map<String, byte[]> generated = new LinkedHashMap<>();
            node = relocateGenerated(node, generated);
            String holderName = holderPrefix + internal.replace('/', '$');
            Outliner.Result outlined = new Outliner(modId, holderName, modClasses::contains, WeaverService::classBytes).outline(base, node);
            result.put("bytes", keepUntouchedCode(base, write(outlined.target())));
            if (outlined.holder() != null) {
                result.put("holder", write(outlined.holder()));
                result.put("holderName", holderName);
            }
            result.put("generated", generated);
            result.put("outlined", List.copyOf(outlined.outlined()));
            result.put("kept", List.copyOf(outlined.kept()));
            result.put("sideFields", List.copyOf(outlined.sideFields()));
            result.put("kind", "target");
            return result;
        } finally {
            WeaverService.overrides.remove(internal);
            replay.clear();
        }
    }

    private static void markClinit(ClassNode node) {
        for (MethodNode method : node.methods) {
            if (method.name.equals("<clinit>") && method.desc.equals("()V")) {
                method.instructions.add(new LdcInsnNode(Outliner.CLINIT_MARKER));
                method.instructions.add(new InsnNode(Opcodes.POP));
            }
        }
    }

    private ClassNode relocateGenerated(ClassNode node, Map<String, byte[]> generated) {
        Set<String> referenced = new LinkedHashSet<>();
        node.accept(new ClassRemapper(new ClassNode(), new Remapper() {
            @Override
            public String map(String internalName) {
                if ((internalName.startsWith(MX_GENERATED) && !internalName.endsWith("GeneratedImplDummy")) || internalName.startsWith(MIXIN_SYNTHETIC)) {
                    referenced.add(internalName);
                }
                return internalName;
            }
        }));
        if (referenced.isEmpty()) return node;
        Map<String, String> renames = new HashMap<>();
        Map<String, byte[]> sources = new HashMap<>();
        Map<String, byte[]> mxDefinitions = ClassGenUtils.getDefinitions();
        for (String name : referenced) {
            byte[] bytes = name.startsWith(MX_GENERATED)
                ? mxDefinitions.get(name.replace('/', '.'))
                : transformer.generateClass(environment, name.replace('/', '.'));
            if (bytes == null) continue;
            String pkg = name.substring(0, name.lastIndexOf('/') + 1);
            String simple = name.substring(name.lastIndexOf('/') + 1);
            String renamed = name.startsWith(MX_GENERATED) ? pkg + "HotReload$" + simple : pkg + "HotReload$" + hash(bytes);
            renames.put(name, renamed);
            sources.put(name, bytes);
        }
        if (renames.isEmpty()) return node;
        SimpleRemapper remapper = new SimpleRemapper(renames);
        for (Map.Entry<String, byte[]> entry : sources.entrySet()) {
            ClassWriter writer = new ClassWriter(0);
            new ClassReader(entry.getValue()).accept(new ClassRemapper(writer, remapper), 0);
            generated.put(renames.get(entry.getKey()), writer.toByteArray());
        }
        ClassNode remapped = new ClassNode();
        node.accept(new ClassRemapper(remapped, remapper));
        return remapped;
    }

    private static String hash(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception e) {
            return Integer.toHexString(new String(bytes, StandardCharsets.ISO_8859_1).hashCode());
        }
    }

    private static ClassNode read(byte[] bytes, int flags) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, flags);
        return node;
    }

    private static byte[] write(ClassNode node) {
        ClassWriter writer = new MixinClassWriter(ClassWriter.COMPUTE_FRAMES);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] keepUntouchedCode(ClassNode base, byte[] woven) {
        Map<String, MethodNode> originals = new HashMap<>();
        for (MethodNode method : base.methods) originals.put(method.name + method.desc, method);
        ClassNode node = read(woven, 0);
        for (MethodNode method : node.methods) {
            MethodNode original = originals.get(method.name + method.desc);
            if (original == null || !code(original).equals(code(method))) continue;
            method.instructions = original.instructions;
            method.tryCatchBlocks = original.tryCatchBlocks;
            method.localVariables = original.localVariables;
            method.maxStack = original.maxStack;
            method.maxLocals = original.maxLocals;
        }
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static String code(MethodNode method) {
        Printer printer = new Textifier(Opcodes.ASM9) {
            @Override
            public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            }
        };
        TraceMethodVisitor visitor = new TraceMethodVisitor(printer);
        for (TryCatchBlockNode block : method.tryCatchBlocks) block.accept(visitor);
        method.instructions.accept(visitor);
        return printer.getText().toString();
    }
}
