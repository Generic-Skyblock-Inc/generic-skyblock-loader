package dev.gsm.loader.reload.weaver;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.injection.struct.InjectionNodes.InjectionNode;
import org.spongepowered.asm.mixin.injection.struct.Target;
import org.spongepowered.asm.mixin.transformer.ext.IExtension;
import org.spongepowered.asm.mixin.transformer.ext.IExtensionRegistry;
import org.spongepowered.asm.mixin.transformer.ext.ITargetClassContext;

final class RedirectReplay implements IExtension, Opcodes {
    private static final String MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String WRAPPED_SUFFIX = "$mixinextras$wrapped";
    private static final String BRIDGE_PREFIX = "mixinextras$bridge$";
    private static final Set<String> BOX_OWNERS = Set.of(
        "java/lang/Boolean", "java/lang/Byte", "java/lang/Character",
        "java/lang/Short", "java/lang/Integer", "java/lang/Long",
        "java/lang/Float", "java/lang/Double"
    );

    private record Site(MethodNode method, MethodInsnNode original, MethodInsnNode handler, LabelNode receiver, String mixin) {
    }

    private record WrapOpSite(MethodNode method, MethodInsnNode original, MethodInsnNode handler, LabelNode receiver,
                              boolean handlerStatic, boolean capturesThis, InvokeDynamicInsnNode operationIndy,
                              String mixin, Set<String> existingBridges) {
    }

    private record WrapMethodSite(MethodNode entry, MethodNode wrapped) {
    }

    private final ClassHeaders headers;
    private final BiConsumer<String, Object> log;
    private final Map<ITargetClassContext, List<Site>> pending = Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<ITargetClassContext, List<WrapOpSite>> pendingWrapOps = Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<ITargetClassContext, List<WrapMethodSite>> pendingWrapMethods = Collections.synchronizedMap(new IdentityHashMap<>());
    private final IExtension postLateExtension = new IExtension() {
        @Override
        public boolean checkActive(MixinEnvironment environment) {
            return true;
        }

        @Override
        public void preApply(ITargetClassContext context) {
        }

        @Override
        public void postApply(ITargetClassContext context) {
            postLate(context);
        }

        @Override
        public void export(MixinEnvironment env, String name, boolean force, ClassNode classNode) {
        }
    };

    RedirectReplay(Function<String, byte[]> bytes, BiConsumer<String, Object> log) {
        this.headers = new ClassHeaders(bytes);
        this.log = log;
    }

    static void install(IExtensionRegistry registry, RedirectReplay replay) throws ReflectiveOperationException {
        Field all = registry.getClass().getDeclaredField("extensions");
        Field active = registry.getClass().getDeclaredField("activeExtensions");
        all.setAccessible(true);
        active.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<IExtension> extensions = (List<IExtension>) all.get(registry);
        extensions.add(lateIndex(extensions), replay);
        extensions.add(replay.postLateExtension);
        @SuppressWarnings("unchecked")
        List<IExtension> current = new ArrayList<>((List<IExtension>) active.get(registry));
        current.add(lateIndex(current), replay);
        current.add(replay.postLateExtension);
        active.set(registry, Collections.unmodifiableList(current));
    }

    private static int lateIndex(List<IExtension> extensions) {
        for (int i = 0; i < extensions.size(); i++) {
            if (extensions.get(i).getClass().getName().endsWith("LateInjectionApplicatorExtension")) return i;
        }
        return extensions.size();
    }

    void clear() {
        pending.clear();
        pendingWrapOps.clear();
        pendingWrapMethods.clear();
    }

    @Override
    public boolean checkActive(MixinEnvironment environment) {
        return true;
    }

    @Override
    public void preApply(ITargetClassContext context) {
        ClassNode node = context.getClassNode();
        unwrapWrapMethods(context, node);

        Map<String, MethodNode> merged = new HashMap<>();
        Map<String, MethodNode> byKey = new HashMap<>();
        Set<String> existingBridges = new HashSet<>();
        for (MethodNode method : node.methods) {
            String key = method.name + method.desc;
            byKey.put(key, method);
            if (annotation(method, MERGED) != null) merged.put(key, method);
            if (method.name.startsWith(BRIDGE_PREFIX)) existingBridges.add(key);
        }
        if (merged.isEmpty()) return;

        List<Site> sites = new ArrayList<>();
        List<WrapOpSite> wrapOps = new ArrayList<>();
        for (MethodNode method : node.methods) {
            Frame<SourceValue>[] frames = null;
            boolean analyzed = false;
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(node.name)) continue;
                MethodNode handler = merged.get(call.name + call.desc);
                if (handler == null) continue;
                try {
                    if (!analyzed) {
                        frames = analyze(node.name, method);
                        analyzed = true;
                    }
                    Site site = unredirect(method, call, handler, frames);
                    if (site != null) {
                        sites.add(site);
                        frames = null;
                        analyzed = false;
                        continue;
                    }
                    WrapOpSite wrapOp = unwrapOperation(node, method, call, handler, merged, byKey, existingBridges, frames);
                    if (wrapOp != null) {
                        wrapOps.add(wrapOp);
                        frames = null;
                        analyzed = false;
                    }
                } catch (RuntimeException failure) {
                    log.accept("debug", "[weaver] could not replay " + call.name + " in " + node.name + "." + method.name + ": " + failure);
                }
            }
        }
        if (!sites.isEmpty()) pending.put(context, sites);
        if (!wrapOps.isEmpty()) pendingWrapOps.put(context, wrapOps);
    }

    private void unwrapWrapMethods(ITargetClassContext context, ClassNode node) {
        Map<String, MethodNode> byKey = new HashMap<>();
        for (MethodNode method : node.methods) byKey.put(method.name + method.desc, method);
        List<WrapMethodSite> sites = new ArrayList<>();
        Set<MethodNode> claimed = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodNode method : node.methods) {
            if (method.name.contains(WRAPPED_SUFFIX) || method.name.startsWith(BRIDGE_PREFIX)) continue;
            MethodNode innermost = followWrapMethodChain(node, method, byKey);
            if (innermost == null || innermost == method || !claimed.add(innermost)) continue;
            if (!innermost.desc.equals(method.desc)) continue;
            if (((innermost.access & ACC_STATIC) != 0) != ((method.access & ACC_STATIC) != 0)) continue;
            swapBodies(method, innermost);
            sites.add(new WrapMethodSite(method, innermost));
            log.accept("debug", "[weaver] unwrapped @WrapMethod " + node.name + "." + method.name + " <- " + innermost.name);
        }
        if (!sites.isEmpty()) pendingWrapMethods.put(context, sites);
    }

    private MethodNode followWrapMethodChain(ClassNode node, MethodNode start, Map<String, MethodNode> byKey) {
        MethodNode current = start;
        Set<MethodNode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (seen.add(current)) {
            MethodNode next = nextWrappedTarget(node, current, byKey);
            if (next == null) break;
            current = next;
        }
        return current == start ? null : current;
    }

    private MethodNode nextWrappedTarget(ClassNode node, MethodNode method, Map<String, MethodNode> byKey) {
        for (AbstractInsnNode insn : method.instructions) {
            if (!(insn instanceof InvokeDynamicInsnNode indy)) continue;
            if (!"call".equals(indy.name) || !isOperationType(Type.getReturnType(indy.desc))) continue;
            MethodNode bridge = bridgeMethod(node, indy, byKey);
            if (bridge == null) continue;
            for (AbstractInsnNode bInsn : bridge.instructions) {
                if (bInsn instanceof MethodInsnNode call && call.owner.equals(node.name) && call.name.contains(WRAPPED_SUFFIX)) {
                    MethodNode target = byKey.get(call.name + call.desc);
                    if (target != null) return target;
                }
            }
        }
        return null;
    }

    private static void swapBodies(MethodNode a, MethodNode b) {
        InsnList insns = a.instructions;
        a.instructions = b.instructions;
        b.instructions = insns;
        List<TryCatchBlockNode> tcb = a.tryCatchBlocks;
        a.tryCatchBlocks = b.tryCatchBlocks;
        b.tryCatchBlocks = tcb;
        List<LocalVariableNode> lvs = a.localVariables;
        a.localVariables = b.localVariables;
        b.localVariables = lvs;
        int maxStack = a.maxStack;
        a.maxStack = b.maxStack;
        b.maxStack = maxStack;
        int maxLocals = a.maxLocals;
        a.maxLocals = b.maxLocals;
        b.maxLocals = maxLocals;
    }

    private WrapOpSite unwrapOperation(ClassNode node, MethodNode method, MethodInsnNode call, MethodNode handler,
                                       Map<String, MethodNode> merged, Map<String, MethodNode> byKey, Set<String> existingBridges,
                                       Frame<SourceValue>[] frames) {
        Type[] handlerArgs = Type.getArgumentTypes(handler.desc);
        if (handlerArgs.length == 0 || !isOperationType(handlerArgs[handlerArgs.length - 1])) return null;
        boolean handlerStatic = (handler.access & ACC_STATIC) != 0;
        if (handlerStatic != (call.getOpcode() == INVOKESTATIC)) return null;
        if (frames == null) return null;

        int callIndex = method.instructions.indexOf(call);
        if (callIndex < 0 || callIndex >= frames.length) return null;
        Frame<SourceValue> callFrame = frames[callIndex];
        int totalPopped = handlerArgs.length + (handlerStatic ? 0 : 1);
        if (callFrame == null || callFrame.getStackSize() < totalPopped) return null;

        int opSlot = callFrame.getStackSize() - 1;
        AbstractInsnNode opProducer = soleProducer(method, frames, callIndex, opSlot);
        if (!(opProducer instanceof InvokeDynamicInsnNode indy)) return null;
        if (!"call".equals(indy.name) || !isOperationType(Type.getReturnType(indy.desc))) return null;

        Type[] indyArgs = Type.getArgumentTypes(indy.desc);
        if (indyArgs.length > 1) return null;
        boolean capturesThis = indyArgs.length == 1;
        AbstractInsnNode captureInsn = null;
        if (capturesThis) {
            if (!indyArgs[0].getInternalName().equals(node.name)) return null;
            int indyIndex = method.instructions.indexOf(indy);
            if (indyIndex < 0 || indyIndex >= frames.length) return null;
            Frame<SourceValue> indyFrame = frames[indyIndex];
            if (indyFrame == null || indyFrame.getStackSize() < 1) return null;
            captureInsn = soleThisLoad(method, frames, indyIndex, indyFrame.getStackSize() - 1);
            if (captureInsn == null) return null;
        }

        MethodNode bridge = bridgeMethod(node, indy, byKey);
        if (bridge == null) return null;
        MethodInsnNode original = extractBridgeInvoke(node, bridge, handlerArgs.length - 1, Type.getReturnType(handler.desc), merged, byKey, new HashSet<>());
        if (original == null) return null;

        AbstractInsnNode receiver = null;
        if (!handlerStatic) {
            receiver = soleThisLoad(method, frames, callIndex, callFrame.getStackSize() - totalPopped);
            if (receiver == null || receiver == captureInsn) return null;
        }

        LabelNode marker = null;
        if (receiver != null) {
            marker = new LabelNode();
            method.instructions.set(receiver, marker);
        }
        if (captureInsn != null) method.instructions.remove(captureInsn);
        method.instructions.remove(indy);
        MethodInsnNode originalClone = (MethodInsnNode) original.clone(Map.of());
        method.instructions.set(call, originalClone);

        AnnotationNode mergedInfo = annotation(handler, MERGED);
        String mixin = mergedInfo == null ? handler.name : String.valueOf(value(mergedInfo, "mixin"));
        log.accept("debug", "[weaver] unwrapped @WrapOperation " + mixin + " -> " + originalClone.owner + "." + originalClone.name
            + " in " + node.name + "." + method.name);
        return new WrapOpSite(method, originalClone, call, marker, handlerStatic, capturesThis, indy, mixin, Set.copyOf(existingBridges));
    }

    private Frame<SourceValue>[] analyze(String owner, MethodNode method) {
        try {
            return new Analyzer<>(new SourceInterpreter()).analyze(owner, method);
        } catch (AnalyzerException failure) {
            log.accept("debug", "[weaver] stack analysis failed for " + owner + "." + method.name + ": " + failure.getMessage());
            return null;
        }
    }

    private static AbstractInsnNode soleThisLoad(MethodNode method, Frame<SourceValue>[] frames, int consumerIndex, int stackSlot) {
        AbstractInsnNode producer = soleProducer(method, frames, consumerIndex, stackSlot);
        if (producer instanceof VarInsnNode load && load.getOpcode() == ALOAD && load.var == 0) return load;
        return null;
    }

    private static AbstractInsnNode soleProducer(MethodNode method, Frame<SourceValue>[] frames, int consumerIndex, int stackSlot) {
        Frame<SourceValue> frame = frames[consumerIndex];
        if (frame == null || stackSlot < 0 || stackSlot >= frame.getStackSize()) return null;
        Set<AbstractInsnNode> producers = frame.getStack(stackSlot).insns;
        if (producers.size() != 1) return null;
        AbstractInsnNode producer = producers.iterator().next();
        if (!exclusivelyConsumedBy(method, frames, producer, consumerIndex, stackSlot)) return null;
        return producer;
    }

    private static boolean exclusivelyConsumedBy(MethodNode method, Frame<SourceValue>[] frames, AbstractInsnNode producer,
                                                 int consumerIndex, int consumerSlot) {
        AbstractInsnNode[] insns = method.instructions.toArray();
        for (int i = 0; i < insns.length && i < frames.length; i++) {
            Frame<SourceValue> frame = frames[i];
            if (frame == null) continue;
            int popped = poppedSlots(insns[i], frame);
            if (popped <= 0) continue;
            int stackSize = frame.getStackSize();
            int start = Math.max(0, stackSize - popped);
            for (int s = start; s < stackSize; s++) {
                if (i == consumerIndex && s == consumerSlot) continue;
                if (frame.getStack(s).insns.contains(producer)) return false;
            }
        }
        return true;
    }

    private static int poppedSlots(AbstractInsnNode insn, Frame<SourceValue> frame) {
        int op = insn.getOpcode();
        if (op < 0) return 0;
        return switch (op) {
            case NOP, ACONST_NULL, ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5,
                 LCONST_0, LCONST_1, FCONST_0, FCONST_1, FCONST_2, DCONST_0, DCONST_1,
                 BIPUSH, SIPUSH, LDC, ILOAD, LLOAD, FLOAD, DLOAD, ALOAD,
                 IINC, GOTO, JSR, RET, RETURN, GETSTATIC, NEW -> 0;
            case ISTORE, LSTORE, FSTORE, DSTORE, ASTORE,
                 POP, DUP,
                 INEG, LNEG, FNEG, DNEG,
                 I2L, I2F, I2D, L2I, L2F, L2D, F2I, F2L, F2D, D2I, D2L, D2F, I2B, I2C, I2S,
                 IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE, IFNULL, IFNONNULL,
                 TABLESWITCH, LOOKUPSWITCH,
                 IRETURN, LRETURN, FRETURN, DRETURN, ARETURN, ATHROW,
                 PUTSTATIC, GETFIELD,
                 NEWARRAY, ANEWARRAY, ARRAYLENGTH, CHECKCAST, INSTANCEOF,
                 MONITORENTER, MONITOREXIT -> 1;
            case IALOAD, LALOAD, FALOAD, DALOAD, AALOAD, BALOAD, CALOAD, SALOAD,
                 DUP_X1, SWAP,
                 IADD, LADD, FADD, DADD, ISUB, LSUB, FSUB, DSUB,
                 IMUL, LMUL, FMUL, DMUL, IDIV, LDIV, FDIV, DDIV,
                 IREM, LREM, FREM, DREM,
                 ISHL, LSHL, ISHR, LSHR, IUSHR, LUSHR,
                 IAND, LAND, IOR, LOR, IXOR, LXOR,
                 LCMP, FCMPL, FCMPG, DCMPL, DCMPG,
                 IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE,
                 IF_ACMPEQ, IF_ACMPNE,
                 PUTFIELD -> 2;
            case IASTORE, LASTORE, FASTORE, DASTORE, AASTORE, BASTORE, CASTORE, SASTORE -> 3;
            case POP2, DUP2 -> topIsCategory2(frame, 1) ? 1 : 2;
            case DUP_X2 -> topIsCategory2(frame, 2) ? 2 : 3;
            case DUP2_X1 -> topIsCategory2(frame, 1) ? 2 : 3;
            case DUP2_X2 -> Math.min(4, frame.getStackSize());
            case INVOKEVIRTUAL, INVOKESPECIAL, INVOKEINTERFACE -> Type.getArgumentTypes(((MethodInsnNode) insn).desc).length + 1;
            case INVOKESTATIC -> Type.getArgumentTypes(((MethodInsnNode) insn).desc).length;
            case INVOKEDYNAMIC -> Type.getArgumentTypes(((InvokeDynamicInsnNode) insn).desc).length;
            case MULTIANEWARRAY -> ((MultiANewArrayInsnNode) insn).dims;
            default -> frame.getStackSize();
        };
    }

    private static boolean topIsCategory2(Frame<SourceValue> frame, int fromTop) {
        int idx = frame.getStackSize() - fromTop;
        return idx >= 0 && frame.getStack(idx).getSize() == 2;
    }

    private static boolean isOperationType(Type type) {
        return type != null && type.getSort() == Type.OBJECT
            && type.getInternalName().endsWith("/injector/wrapoperation/Operation");
    }

    private static MethodNode bridgeMethod(ClassNode node, InvokeDynamicInsnNode indy, Map<String, MethodNode> byKey) {
        if (indy.bsmArgs == null) return null;
        for (Object arg : indy.bsmArgs) {
            if (arg instanceof Handle handle && handle.getOwner().equals(node.name) && handle.getName().startsWith(BRIDGE_PREFIX)) {
                return byKey.get(handle.getName() + handle.getDesc());
            }
        }
        return null;
    }

    private MethodInsnNode extractBridgeInvoke(ClassNode node, MethodNode bridge, int expectedArgs, Type expectedReturn,
                                               Map<String, MethodNode> merged, Map<String, MethodNode> byKey, Set<String> seen) {
        if (!seen.add(bridge.name + bridge.desc)) return null;
        MethodInsnNode found = null;
        InvokeDynamicInsnNode nestedIndy = null;
        for (AbstractInsnNode insn : bridge.instructions) {
            if (insn instanceof InvokeDynamicInsnNode indy && "call".equals(indy.name) && isOperationType(Type.getReturnType(indy.desc))) {
                nestedIndy = indy;
                continue;
            }
            if (!(insn instanceof MethodInsnNode call)) continue;
            if (call.owner.endsWith("/WrapOperationRuntime") || (BOX_OWNERS.contains(call.owner) && ("valueOf".equals(call.name) || call.name.endsWith("Value")))) continue;
            if (found != null) return null;
            found = call;
        }
        if (found == null) return null;
        if (found.owner.equals(node.name)) {
            MethodNode nested = merged.get(found.name + found.desc);
            if (nested != null) {
                AnnotationNode mergedInfo = annotation(nested, MERGED);
                String mixin = (String) value(mergedInfo, "mixin");
                if (mixin != null) {
                    MethodInsnNode redirected = redirectTarget(mixin.replace('.', '/'), nested);
                    if (redirected != null) found = redirected;
                }
                if (found.owner.equals(node.name) && nestedIndy != null) {
                    MethodNode nextBridge = bridgeMethod(node, nestedIndy, byKey);
                    if (nextBridge != null) {
                        return extractBridgeInvoke(node, nextBridge, expectedArgs, expectedReturn, merged, byKey, seen);
                    }
                }
            }
        }
        int actualArgs = Type.getArgumentTypes(found.desc).length + (found.getOpcode() == INVOKESTATIC ? 0 : 1);
        if (actualArgs != expectedArgs) return null;
        if (Type.getReturnType(found.desc).getSort() != expectedReturn.getSort()) return null;
        return found;
    }

    private Site unredirect(MethodNode method, MethodInsnNode call, MethodNode handler, Frame<SourceValue>[] frames) {
        AnnotationNode mergedInfo = annotation(handler, MERGED);
        String mixin = (String) value(mergedInfo, "mixin");
        if (mixin == null) return null;
        MethodInsnNode original = redirectTarget(mixin.replace('.', '/'), handler);
        if (original == null) return null;
        Type[] handlerArgs = Type.getArgumentTypes(handler.desc);
        boolean handlerStatic = (handler.access & ACC_STATIC) != 0;
        if (handlerStatic != (call.getOpcode() == INVOKESTATIC)) return null;
        AbstractInsnNode receiver = null;
        if (!handlerStatic) {
            if (frames == null) return null;
            int callIndex = method.instructions.indexOf(call);
            if (callIndex < 0 || callIndex >= frames.length) return null;
            Frame<SourceValue> callFrame = frames[callIndex];
            int totalPopped = handlerArgs.length + 1;
            if (callFrame == null || callFrame.getStackSize() < totalPopped) return null;
            receiver = soleThisLoad(method, frames, callIndex, callFrame.getStackSize() - totalPopped);
            if (receiver == null) return null;
        }
        LabelNode marker = null;
        if (receiver != null) {
            marker = new LabelNode();
            method.instructions.set(receiver, marker);
        }
        method.instructions.set(call, original);
        return new Site(method, original, call, marker, mixin);
    }

    private MethodInsnNode redirectTarget(String mixin, MethodNode handler) {
        ClassNode source = headers.get(mixin);
        if (source == null) return null;
        Type[] handlerArgs = Type.getArgumentTypes(handler.desc);
        Type handlerReturn = Type.getReturnType(handler.desc);
        for (MethodNode candidate : source.methods) {
            if (!candidate.desc.equals(handler.desc)) continue;
            if (!handler.name.equals(candidate.name) && !handler.name.endsWith("$" + candidate.name)) continue;
            AnnotationNode redirect = annotation(candidate, REDIRECT);
            if (redirect == null) continue;
            Object atValue = value(redirect, "at");
            List<?> ats = atValue instanceof List<?> list ? list : atValue == null ? List.of() : List.of(atValue);
            for (Object entry : ats) {
                if (!(entry instanceof AnnotationNode at) || !"INVOKE".equals(value(at, "value"))) continue;
                if (!(value(at, "target") instanceof String text)) continue;
                MethodInsnNode original = resolve(text);
                if (original == null) continue;
                int expected = Type.getArgumentTypes(original.desc).length + (original.getOpcode() == INVOKESTATIC ? 0 : 1);
                if (expected == handlerArgs.length && Type.getReturnType(original.desc).getSort() == handlerReturn.getSort()) return original;
            }
        }
        return null;
    }

    private MethodInsnNode resolve(String reference) {
        int paren = reference.indexOf('(');
        if (paren < 0) return null;
        String head = reference.substring(0, paren);
        String desc = reference.substring(paren);
        String owner;
        String name;
        if (head.startsWith("L") && head.indexOf(';') > 0) {
            owner = head.substring(1, head.indexOf(';'));
            name = head.substring(head.indexOf(';') + 1);
        } else {
            int dot = head.lastIndexOf('.');
            if (dot < 0) return null;
            owner = head.substring(0, dot);
            name = head.substring(dot + 1);
        }
        owner = owner.replace('.', '/');
        if (name.isEmpty() || name.equals("<init>") || name.equals("<clinit>")) return null;
        try {
            Type.getMethodType(desc);
        } catch (RuntimeException malformed) {
            return null;
        }
        ClassNode ownerNode = headers.get(owner);
        if (ownerNode == null) return null;
        boolean itf = (ownerNode.access & ACC_INTERFACE) != 0;
        Boolean isStatic = findStatic(owner, name, desc, new HashSet<>());
        if (isStatic == null) return null;
        int opcode = isStatic ? INVOKESTATIC : itf ? INVOKEINTERFACE : INVOKEVIRTUAL;
        return new MethodInsnNode(opcode, owner, name, desc, itf);
    }

    private Boolean findStatic(String owner, String name, String desc, Set<String> seen) {
        if (owner == null || !seen.add(owner)) return null;
        ClassNode node = headers.get(owner);
        if (node == null) return null;
        for (MethodNode method : node.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) return (method.access & ACC_STATIC) != 0;
        }
        Boolean found = findStatic(node.superName, name, desc, seen);
        if (found != null) return found;
        if (node.interfaces != null) {
            for (String itf : node.interfaces) {
                found = findStatic(itf, name, desc, seen);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Override
    public void postApply(ITargetClassContext context) {
        List<Site> sites = pending.remove(context);
        if (sites == null) return;
        Map<String, Target> targets = targets(context);
        String owner = context.getClassNode().name;
        for (Site site : sites) {
            MethodNode method = site.method();
            if (!method.instructions.contains(site.original())) {
                if (site.receiver() != null && method.instructions.contains(site.receiver())) method.instructions.remove(site.receiver());
                log.accept("warn", "[weaver] " + site.mixin() + " redirected " + site.original().owner + "." + site.original().name
                    + " in " + owner + "." + method.name + ", but a hot reloaded injector replaced that call, so the redirect no longer applies");
                continue;
            }
            MethodInsnNode handler = (MethodInsnNode) site.handler().clone(Map.of());
            Target target = targets.get(method.name + method.desc);
            if (target != null) target.replaceNode(site.original(), handler);
            else method.instructions.set(site.original(), handler);
            if (site.receiver() != null && method.instructions.contains(site.receiver())) method.instructions.set(site.receiver(), new VarInsnNode(ALOAD, 0));
            if (target != null) {
                InjectionNode node = target.getInjectionNode(handler);
                if (node != null && node.isReplaced() && !node.hasDecoration("redirector")) node.decorate("redirector", site.mixin());
            }
            log.accept("debug", "[weaver] replayed " + site.mixin() + " redirect of " + site.original().name + " in " + owner + "." + method.name);
        }
    }

    void postLate(ITargetClassContext context) {
        ClassNode node = context.getClassNode();
        replayWrapOperations(context, node);
        restoreWrapMethods(context, node);
    }

    private void replayWrapOperations(ITargetClassContext context, ClassNode node) {
        List<WrapOpSite> sites = pendingWrapOps.remove(context);
        if (sites == null) return;
        String owner = node.name;
        for (WrapOpSite site : sites) {
            MethodNode method = currentBody(node, site.method(), site.original(), site.receiver());
            if (method.instructions.contains(site.original())) {
                if (site.receiver() != null && method.instructions.contains(site.receiver())) {
                    method.instructions.set(site.receiver(), new VarInsnNode(ALOAD, 0));
                }
                if (site.capturesThis()) method.instructions.insertBefore(site.original(), new VarInsnNode(ALOAD, 0));
                method.instructions.insertBefore(site.original(), site.operationIndy().clone(Map.of()));
                method.instructions.set(site.original(), site.handler().clone(Map.of()));
                log.accept("debug", "[weaver] replayed @WrapOperation " + site.mixin() + " in " + owner + "." + method.name);
                continue;
            }
            if (site.receiver() != null && method.instructions.contains(site.receiver())) {
                method.instructions.remove(site.receiver());
            }
            BridgeMatch match = findNewBridgeContaining(node, method, site);
            if (match == null) {
                log.accept("warn", "[weaver] " + site.mixin() + " wrapped " + site.original().owner + "." + site.original().name
                    + " in " + owner + "." + method.name + ", but a hot reloaded injector replaced that call without a bridge");
                continue;
            }
            chainWrapOperationIntoBridge(node, method, match.bridge(), match.targetCall(), site);
            log.accept("debug", "[weaver] chained @WrapOperation " + site.mixin() + " inside " + match.bridge().name + " for " + owner + "." + method.name);
        }
    }

    private static MethodNode currentBody(ClassNode node, MethodNode method, AbstractInsnNode original, AbstractInsnNode receiver) {
        if (method.instructions.contains(original)) return method;
        for (MethodNode candidate : node.methods) {
            if (!candidate.name.contains(WRAPPED_SUFFIX)) continue;
            if (candidate.instructions.contains(original) || receiver != null && candidate.instructions.contains(receiver)) return candidate;
        }
        return method;
    }

    private record BridgeMatch(MethodNode bridge, MethodInsnNode targetCall) {
    }

    private static BridgeMatch findNewBridgeContaining(ClassNode node, MethodNode callerMethod, WrapOpSite site) {
        Set<String> referencedByCaller = new HashSet<>();
        for (AbstractInsnNode insn : callerMethod.instructions) {
            if (insn instanceof InvokeDynamicInsnNode indy && indy.bsmArgs != null) {
                for (Object arg : indy.bsmArgs) {
                    if (arg instanceof Handle h && h.getOwner().equals(node.name) && h.getName().startsWith(BRIDGE_PREFIX)) {
                        referencedByCaller.add(h.getName() + h.getDesc());
                    }
                }
            }
        }
        MethodInsnNode orig = site.original();
        for (MethodNode candidate : node.methods) {
            String key = candidate.name + candidate.desc;
            if (!candidate.name.startsWith(BRIDGE_PREFIX) || site.existingBridges().contains(key)) continue;
            if (candidate.instructions.contains(orig)) return new BridgeMatch(candidate, orig);
        }
        for (MethodNode candidate : node.methods) {
            String key = candidate.name + candidate.desc;
            if (!candidate.name.startsWith(BRIDGE_PREFIX) || site.existingBridges().contains(key)) continue;
            if (!referencedByCaller.contains(key)) continue;
            for (AbstractInsnNode insn : candidate.instructions) {
                if (insn instanceof MethodInsnNode call
                    && call.getOpcode() == orig.getOpcode()
                    && call.owner.equals(orig.owner)
                    && call.name.equals(orig.name)
                    && call.desc.equals(orig.desc)
                    && call.itf == orig.itf) {
                    return new BridgeMatch(candidate, call);
                }
            }
        }
        return null;
    }

    private static void chainWrapOperationIntoBridge(ClassNode node, MethodNode callerMethod, MethodNode bridge,
                                                     MethodInsnNode targetCall, WrapOpSite site) {
        boolean needsThis = !site.handlerStatic() || site.capturesThis();
        if (needsThis && (bridge.access & ACC_STATIC) != 0) {
            convertBridgeToInstance(node, callerMethod, bridge);
        }
        if (!site.handlerStatic()) {
            AbstractInsnNode anchor = null;
            for (AbstractInsnNode insn : bridge.instructions) {
                if (insn instanceof MethodInsnNode m && m.owner.endsWith("/WrapOperationRuntime")) {
                    anchor = insn;
                    break;
                }
            }
            if (anchor != null) {
                bridge.instructions.insert(anchor, new VarInsnNode(ALOAD, 0));
            } else {
                AbstractInsnNode first = bridge.instructions.getFirst();
                while (first != null && (first instanceof LabelNode || first instanceof LineNumberNode || first instanceof FrameNode)) {
                    first = first.getNext();
                }
                if (first != null) bridge.instructions.insertBefore(first, new VarInsnNode(ALOAD, 0));
                else bridge.instructions.add(new VarInsnNode(ALOAD, 0));
            }
        }
        if (site.capturesThis()) bridge.instructions.insertBefore(targetCall, new VarInsnNode(ALOAD, 0));
        bridge.instructions.insertBefore(targetCall, site.operationIndy().clone(Map.of()));
        bridge.instructions.set(targetCall, site.handler().clone(Map.of()));
        bridge.maxStack = Math.max(bridge.maxStack + 4, 16);
    }

    private static void convertBridgeToInstance(ClassNode node, MethodNode callerMethod, MethodNode bridge) {
        bridge.access &= ~ACC_STATIC;
        for (AbstractInsnNode insn : bridge.instructions) {
            if (insn instanceof VarInsnNode var) var.var++;
            else if (insn instanceof IincInsnNode iinc) iinc.var++;
        }
        bridge.maxLocals = Math.max(bridge.maxLocals + 1, 2);

        String ownerDesc = Type.getObjectType(node.name).getDescriptor();
        for (AbstractInsnNode insn : callerMethod.instructions.toArray()) {
            if (!(insn instanceof InvokeDynamicInsnNode indy) || indy.bsmArgs == null) continue;
            boolean matched = false;
            Object[] updated = indy.bsmArgs.clone();
            for (int i = 0; i < updated.length; i++) {
                if (updated[i] instanceof Handle handle
                    && handle.getOwner().equals(node.name)
                    && handle.getName().equals(bridge.name)
                    && handle.getDesc().equals(bridge.desc)) {
                    updated[i] = new Handle(H_INVOKESPECIAL, handle.getOwner(), handle.getName(), handle.getDesc(), handle.isInterface());
                    matched = true;
                }
            }
            if (matched) {
                indy.bsmArgs = updated;
                indy.desc = "(" + ownerDesc + indy.desc.substring(1);
                callerMethod.instructions.insertBefore(indy, new VarInsnNode(ALOAD, 0));
                callerMethod.maxStack = Math.max(callerMethod.maxStack + 1, 16);
            }
        }
    }

    private void restoreWrapMethods(ITargetClassContext context, ClassNode node) {
        List<WrapMethodSite> sites = pendingWrapMethods.remove(context);
        if (sites == null) return;
        for (int i = sites.size() - 1; i >= 0; i--) {
            WrapMethodSite site = sites.get(i);
            swapBodies(site.entry(), site.wrapped());
            log.accept("debug", "[weaver] restored @WrapMethod " + node.name + "." + site.entry().name + " -> " + site.wrapped().name);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Target> targets(ITargetClassContext context) {
        try {
            Field field = context.getClass().getDeclaredField("targetMethods");
            field.setAccessible(true);
            return (Map<String, Target>) field.get(context);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return Map.of();
        }
    }

    @Override
    public void export(MixinEnvironment env, String name, boolean force, ClassNode classNode) {
    }

    private static AnnotationNode annotation(MethodNode method, String desc) {
        for (List<AnnotationNode> group : List.of(nullSafe(method.invisibleAnnotations), nullSafe(method.visibleAnnotations))) {
            for (AnnotationNode annotation : group) {
                if (annotation.desc.equals(desc)) return annotation;
            }
        }
        return null;
    }

    private static List<AnnotationNode> nullSafe(List<AnnotationNode> list) {
        return list == null ? List.of() : list;
    }

    private static Object value(AnnotationNode annotation, String key) {
        if (annotation == null || annotation.values == null) return null;
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if (key.equals(annotation.values.get(i))) {
                return annotation.values.get(i + 1);
            }
        }
        return null;
    }
}
