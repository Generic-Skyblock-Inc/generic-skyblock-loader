package dev.gsm.loader.reload.weaver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import org.spongepowered.asm.mixin.transformer.ext.ITargetClassContext;

final class RedirectReplayTest implements Opcodes {
    private static final String MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String OP_DESC = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
    private static final String WRAP_RUNTIME = "com/llamalad7/mixinextras/injector/wrapoperation/WrapOperationRuntime";
    private static final Handle LMF = new Handle(
        H_INVOKESTATIC,
        "java/lang/invoke/LambdaMetafactory",
        "metafactory",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
            + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
            + "Ljava/lang/invoke/CallSite;",
        false
    );

    @Test
    void redirectWithCompoundAndBranchingArgumentsReplaysCleanly() throws Exception {
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("test/Helper", helperBytes());
        classes.put("test/OtherMixin", redirectMixinBytes("test/OtherMixin", "redirectTarget", "(Ljava/lang/String;I)Z", "Ltest/Helper;check(Ljava/lang/String;I)Z"));

        ClassNode target = targetClass("test/Target");
        target.fields.add(new FieldNode(ACC_PRIVATE, "name", "Ljava/lang/String;", null, null));

        MethodNode handler = mergedMethod(ACC_PRIVATE, "redirect$abc$redirectTarget", "(Ljava/lang/String;I)Z", "test.OtherMixin");
        handler.instructions.add(new InsnNode(ICONST_1));
        handler.instructions.add(new InsnNode(IRETURN));
        handler.maxStack = 1;
        handler.maxLocals = 3;
        target.methods.add(handler);

        MethodNode method = new MethodNode(ACC_PUBLIC, "work", "(Z)Z", null, null);
        LabelNode elseBranch = new LabelNode();
        LabelNode join = new LabelNode();
        method.instructions.add(new VarInsnNode(ALOAD, 0));
        method.instructions.add(new VarInsnNode(ALOAD, 0));
        method.instructions.add(new FieldInsnNode(GETFIELD, "test/Target", "name", "Ljava/lang/String;"));
        method.instructions.add(new VarInsnNode(ILOAD, 1));
        method.instructions.add(new JumpInsnNode(IFEQ, elseBranch));
        method.instructions.add(new LdcInsnNode(42));
        method.instructions.add(new JumpInsnNode(GOTO, join));
        method.instructions.add(elseBranch);
        method.instructions.add(new MethodInsnNode(INVOKESTATIC, "test/Helper", "compute", "()I", false));
        method.instructions.add(join);
        method.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "test/Target", handler.name, handler.desc, false));
        method.instructions.add(new InsnNode(IRETURN));
        method.maxStack = 4;
        method.maxLocals = 2;
        target.methods.add(method);

        RedirectReplay replay = new RedirectReplay(classes::get, (level, msg) -> {});
        ITargetClassContext context = contextFor(target);

        replay.preApply(context);
        assertTrue(hasCall(method, "test/Helper", "check", "(Ljava/lang/String;I)Z"));
        assertFalse(hasCall(method, "test/Target", handler.name, handler.desc));
        verify(target);

        replay.postApply(context);
        assertFalse(hasCall(method, "test/Helper", "check", "(Ljava/lang/String;I)Z"));
        assertTrue(hasCall(method, "test/Target", handler.name, handler.desc));
        verify(target);
    }

    @Test
    void redirectWithDuplicatedReceiverIsNotMutated() throws Exception {
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("test/Helper", helperBytes());
        classes.put("test/OtherMixin", redirectMixinBytes("test/OtherMixin", "redirectTarget", "(Ljava/lang/String;I)Z", "Ltest/Helper;check(Ljava/lang/String;I)Z"));

        ClassNode target = targetClass("test/Target");
        target.fields.add(new FieldNode(ACC_PRIVATE, "name", "Ljava/lang/String;", null, null));

        MethodNode handler = mergedMethod(ACC_PRIVATE, "redirect$abc$redirectTarget", "(Ljava/lang/String;I)Z", "test.OtherMixin");
        handler.instructions.add(new InsnNode(ICONST_1));
        handler.instructions.add(new InsnNode(IRETURN));
        handler.maxStack = 1;
        handler.maxLocals = 3;
        target.methods.add(handler);

        MethodNode method = new MethodNode(ACC_PUBLIC, "work", "()Z", null, null);
        method.instructions.add(new VarInsnNode(ALOAD, 0));
        method.instructions.add(new InsnNode(DUP));
        method.instructions.add(new FieldInsnNode(GETFIELD, "test/Target", "name", "Ljava/lang/String;"));
        method.instructions.add(new InsnNode(ICONST_1));
        method.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "test/Target", handler.name, handler.desc, false));
        method.instructions.add(new InsnNode(IRETURN));
        method.maxStack = 4;
        method.maxLocals = 1;
        target.methods.add(method);

        RedirectReplay replay = new RedirectReplay(classes::get, (level, msg) -> {});
        ITargetClassContext context = contextFor(target);

        replay.preApply(context);
        assertTrue(hasCall(method, "test/Target", handler.name, handler.desc));
        assertFalse(hasCall(method, "test/Helper", "check", "(Ljava/lang/String;I)Z"));
        verify(target);
    }

    @Test
    void wrapOperationOverRedirectUnwrapsWithCompoundArgsAndChainsIntoNewBridge() throws Exception {
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("test/Helper", helperBytes());
        classes.put("test/FabricMixin", redirectMixinBytes("test/FabricMixin", "fabricRedirect", "(Ljava/lang/String;I)Z", "Ltest/Helper;check(Ljava/lang/String;I)Z"));

        ClassNode target = targetClass("test/Target");
        target.fields.add(new FieldNode(ACC_PRIVATE, "name", "Ljava/lang/String;", null, null));

        MethodNode redirectHandler = mergedMethod(ACC_PRIVATE, "redirect$zno$fabricRedirect", "(Ljava/lang/String;I)Z", "test.FabricMixin");
        redirectHandler.instructions.add(new InsnNode(ICONST_1));
        redirectHandler.instructions.add(new InsnNode(IRETURN));
        redirectHandler.maxStack = 1;
        redirectHandler.maxLocals = 3;
        target.methods.add(redirectHandler);

        MethodNode debugifyBridge = new MethodNode(ACC_PRIVATE | ACC_SYNTHETIC, "mixinextras$bridge$redirect$1", "([Ljava/lang/Object;)Ljava/lang/Boolean;", null, null);
        debugifyBridge.instructions.add(new VarInsnNode(ALOAD, 1));
        debugifyBridge.instructions.add(new IntInsnNode(BIPUSH, 2));
        debugifyBridge.instructions.add(new LdcInsnNode("[String, int]"));
        debugifyBridge.instructions.add(new MethodInsnNode(INVOKESTATIC, WRAP_RUNTIME, "checkArgumentCount", "([Ljava/lang/Object;ILjava/lang/String;)V", false));
        debugifyBridge.instructions.add(new VarInsnNode(ALOAD, 0));
        debugifyBridge.instructions.add(new LdcInsnNode("a"));
        debugifyBridge.instructions.add(new InsnNode(ICONST_1));
        debugifyBridge.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "test/Target", redirectHandler.name, redirectHandler.desc, false));
        debugifyBridge.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false));
        debugifyBridge.instructions.add(new InsnNode(ARETURN));
        debugifyBridge.maxStack = 4;
        debugifyBridge.maxLocals = 2;
        target.methods.add(debugifyBridge);

        MethodNode wrapHandler = mergedMethod(ACC_PRIVATE, "wrapOperation$dbg$wrap", "(Ljava/lang/String;I" + OP_DESC + ")Z", "test.DebugifyMixin");
        wrapHandler.instructions.add(new InsnNode(ICONST_1));
        wrapHandler.instructions.add(new InsnNode(IRETURN));
        wrapHandler.maxStack = 1;
        wrapHandler.maxLocals = 4;
        target.methods.add(wrapHandler);

        InvokeDynamicInsnNode debugifyIndy = operationIndy("test/Target", debugifyBridge, true);
        MethodNode method = new MethodNode(ACC_PUBLIC, "sameDestroyTarget", "()Z", null, null);
        method.instructions.add(new VarInsnNode(ALOAD, 0));
        method.instructions.add(new VarInsnNode(ALOAD, 0));
        method.instructions.add(new FieldInsnNode(GETFIELD, "test/Target", "name", "Ljava/lang/String;"));
        method.instructions.add(new MethodInsnNode(INVOKESTATIC, "test/Helper", "compute", "()I", false));
        method.instructions.add(new VarInsnNode(ALOAD, 0));
        method.instructions.add(debugifyIndy);
        method.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "test/Target", wrapHandler.name, wrapHandler.desc, false));
        method.instructions.add(new InsnNode(IRETURN));
        method.maxStack = 5;
        method.maxLocals = 1;
        target.methods.add(method);

        RedirectReplay replay = new RedirectReplay(classes::get, (level, msg) -> {});
        ITargetClassContext context = contextFor(target);

        replay.preApply(context);
        MethodInsnNode unwrapped = findCall(method, "test/Helper", "check", "(Ljava/lang/String;I)Z");
        assertNotNull(unwrapped);
        assertFalse(hasCall(method, "test/Target", wrapHandler.name, wrapHandler.desc));
        verify(target);

        MethodNode gsmBridge = new MethodNode(ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC, "mixinextras$bridge$check$2", "([Ljava/lang/Object;)Ljava/lang/Boolean;", null, null);
        gsmBridge.instructions.add(new VarInsnNode(ALOAD, 0));
        gsmBridge.instructions.add(new IntInsnNode(BIPUSH, 2));
        gsmBridge.instructions.add(new LdcInsnNode("[String, int]"));
        gsmBridge.instructions.add(new MethodInsnNode(INVOKESTATIC, WRAP_RUNTIME, "checkArgumentCount", "([Ljava/lang/Object;ILjava/lang/String;)V", false));
        gsmBridge.instructions.add(new VarInsnNode(ALOAD, 0));
        gsmBridge.instructions.add(new InsnNode(ICONST_0));
        gsmBridge.instructions.add(new InsnNode(AALOAD));
        gsmBridge.instructions.add(new org.objectweb.asm.tree.TypeInsnNode(CHECKCAST, "java/lang/String"));
        gsmBridge.instructions.add(new VarInsnNode(ALOAD, 0));
        gsmBridge.instructions.add(new InsnNode(ICONST_1));
        gsmBridge.instructions.add(new InsnNode(AALOAD));
        gsmBridge.instructions.add(new org.objectweb.asm.tree.TypeInsnNode(CHECKCAST, "java/lang/Integer"));
        gsmBridge.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false));
        gsmBridge.instructions.add(new MethodInsnNode(INVOKESTATIC, "test/Helper", "check", "(Ljava/lang/String;I)Z", false));
        gsmBridge.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false));
        gsmBridge.instructions.add(new InsnNode(ARETURN));
        gsmBridge.maxStack = 4;
        gsmBridge.maxLocals = 1;
        target.methods.add(gsmBridge);

        MethodNode gsmHandler = mergedMethod(ACC_PRIVATE | ACC_STATIC, "wrapOperation$gsm$wrap", "(Ljava/lang/String;I" + OP_DESC + ")Z", "test.GsmMixin");
        gsmHandler.instructions.add(new InsnNode(ICONST_1));
        gsmHandler.instructions.add(new InsnNode(IRETURN));
        gsmHandler.maxStack = 1;
        gsmHandler.maxLocals = 3;
        target.methods.add(gsmHandler);

        InvokeDynamicInsnNode gsmIndy = operationIndy("test/Target", gsmBridge, false);
        method.instructions.insertBefore(unwrapped, gsmIndy);
        method.instructions.set(unwrapped, new MethodInsnNode(INVOKESTATIC, "test/Target", gsmHandler.name, gsmHandler.desc, false));
        method.maxStack = 6;

        replay.postApply(context);
        replay.postLate(context);

        assertEquals(0, gsmBridge.access & ACC_STATIC);
        assertEquals("(Ltest/Target;)" + OP_DESC, gsmIndy.desc);
        assertTrue(hasCall(gsmBridge, "test/Target", wrapHandler.name, wrapHandler.desc));
        assertFalse(hasCall(gsmBridge, "test/Helper", "check", "(Ljava/lang/String;I)Z"));
        verify(target);
    }

    @Test
    void wrapMethodSwapsOriginalBodyForInjectionAndRestoresWrapper() throws Exception {
        ClassNode target = targetClass("test/Target");

        MethodNode wrappedBody = new MethodNode(ACC_PRIVATE, "renderLevel$mixinextras$wrapped", "()I", null, null);
        wrappedBody.instructions.add(new MethodInsnNode(INVOKESTATIC, "test/Helper", "compute", "()I", false));
        wrappedBody.instructions.add(new InsnNode(IRETURN));
        wrappedBody.maxStack = 1;
        wrappedBody.maxLocals = 1;
        target.methods.add(wrappedBody);

        MethodNode wrapBridge = new MethodNode(ACC_PRIVATE | ACC_SYNTHETIC, "mixinextras$bridge$renderLevel$1", "([Ljava/lang/Object;)Ljava/lang/Integer;", null, null);
        wrapBridge.instructions.add(new VarInsnNode(ALOAD, 0));
        wrapBridge.instructions.add(new MethodInsnNode(INVOKESPECIAL, "test/Target", wrappedBody.name, wrappedBody.desc, false));
        wrapBridge.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false));
        wrapBridge.instructions.add(new InsnNode(ARETURN));
        wrapBridge.maxStack = 2;
        wrapBridge.maxLocals = 2;
        target.methods.add(wrapBridge);

        MethodNode wrapMethodHandler = mergedMethod(ACC_PRIVATE, "wrapMethod$se$wrap", "(" + OP_DESC + ")I", "test.SodiumExtraMixin");
        wrapMethodHandler.instructions.add(new InsnNode(ICONST_0));
        wrapMethodHandler.instructions.add(new InsnNode(IRETURN));
        wrapMethodHandler.maxStack = 1;
        wrapMethodHandler.maxLocals = 2;
        target.methods.add(wrapMethodHandler);

        MethodNode entry = new MethodNode(ACC_PUBLIC, "renderLevel", "()I", null, null);
        entry.instructions.add(new VarInsnNode(ALOAD, 0));
        entry.instructions.add(new VarInsnNode(ALOAD, 0));
        entry.instructions.add(operationIndy("test/Target", wrapBridge, true));
        entry.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "test/Target", wrapMethodHandler.name, wrapMethodHandler.desc, false));
        entry.instructions.add(new InsnNode(IRETURN));
        entry.maxStack = 3;
        entry.maxLocals = 1;
        target.methods.add(entry);

        RedirectReplay replay = new RedirectReplay(name -> null, (level, msg) -> {});
        ITargetClassContext context = contextFor(target);

        replay.preApply(context);
        assertTrue(hasCall(entry, "test/Helper", "compute", "()I"));
        assertFalse(hasCall(entry, "test/Target", wrapMethodHandler.name, wrapMethodHandler.desc));

        MethodInsnNode computeCall = findCall(entry, "test/Helper", "compute", "()I");
        entry.instructions.insert(computeCall, new MethodInsnNode(INVOKESTATIC, "test/Helper", "tweak", "(I)I", false));

        replay.postApply(context);
        replay.postLate(context);

        assertTrue(hasCall(entry, "test/Target", wrapMethodHandler.name, wrapMethodHandler.desc));
        assertTrue(hasCall(wrappedBody, "test/Helper", "tweak", "(I)I"));
        verify(target);
    }

    private static ClassNode targetClass(String name) {
        ClassNode node = new ClassNode();
        node.visit(V21, ACC_PUBLIC, name, null, "java/lang/Object", null);
        return node;
    }

    private static MethodNode mergedMethod(int access, String name, String desc, String mixin) {
        MethodNode method = new MethodNode(access, name, desc, null, null);
        AnnotationNode ann = new AnnotationNode(MERGED);
        ann.values = List.of("mixin", mixin);
        method.invisibleAnnotations = new ArrayList<>(List.of(ann));
        return method;
    }

    private static InvokeDynamicInsnNode operationIndy(String owner, MethodNode bridge, boolean instance) {
        String indyDesc = instance ? "(L" + owner + ";)" + OP_DESC : "()" + OP_DESC;
        Handle handle = new Handle(instance ? H_INVOKESPECIAL : H_INVOKESTATIC, owner, bridge.name, bridge.desc, false);
        Type erased = Type.getMethodType("([Ljava/lang/Object;)Ljava/lang/Object;");
        Type specialized = Type.getMethodType("([Ljava/lang/Object;)" + Type.getReturnType(bridge.desc).getDescriptor());
        return new InvokeDynamicInsnNode("call", indyDesc, LMF, erased, handle, specialized);
    }

    private static byte[] helperBytes() {
        ClassNode node = new ClassNode();
        node.visit(V21, ACC_PUBLIC, "test/Helper", null, "java/lang/Object", null);
        node.methods.add(new MethodNode(ACC_PUBLIC | ACC_STATIC, "check", "(Ljava/lang/String;I)Z", null, null));
        node.methods.add(new MethodNode(ACC_PUBLIC | ACC_STATIC, "compute", "()I", null, null));
        node.methods.add(new MethodNode(ACC_PUBLIC | ACC_STATIC, "tweak", "(I)I", null, null));
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] redirectMixinBytes(String name, String methodName, String desc, String atTarget) {
        ClassNode node = new ClassNode();
        node.visit(V21, ACC_PUBLIC, name, null, "java/lang/Object", null);
        MethodNode m = new MethodNode(ACC_PRIVATE, methodName, desc, null, null);
        AnnotationNode at = new AnnotationNode("Lorg/spongepowered/asm/mixin/injection/At;");
        at.values = List.of("value", "INVOKE", "target", atTarget);
        AnnotationNode redirect = new AnnotationNode(REDIRECT);
        redirect.values = List.of("at", at);
        m.invisibleAnnotations = List.of(redirect);
        node.methods.add(m);
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static ITargetClassContext contextFor(ClassNode node) {
        return (ITargetClassContext) Proxy.newProxyInstance(
            ITargetClassContext.class.getClassLoader(),
            new Class<?>[]{ITargetClassContext.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getClassNode" -> node;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            }
        );
    }

    private static boolean hasCall(MethodNode method, String owner, String name, String desc) {
        return findCall(method, owner, name, desc) != null;
    }

    private static MethodInsnNode findCall(MethodNode method, String owner, String name, String desc) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc)) {
                return call;
            }
        }
        return null;
    }

    private static void verify(ClassNode node) throws Exception {
        Analyzer<?> analyzer = new Analyzer<>(new BasicVerifier());
        for (MethodNode method : node.methods) {
            if (method.instructions.size() > 0) analyzer.analyze(node.name, method);
        }
    }
}
