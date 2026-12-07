package dev.gsm.loader.reload.weaver;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

final class Outliner implements Opcodes {
    static final String LINKER = "dev/gsm/loader/reload/rt/Linker";
    static final String MARKER = "\u0000hotreload\u0000";
    static final String CLINIT_MARKER = MARKER + "clinit";
    private static final String CLINIT = "<clinit>";
    private static final String STATICS = "$statics";
    private static final Type OBJECT = Type.getObjectType("java/lang/Object");
    private static final String LOOKUP = "Ljava/lang/invoke/MethodHandles$Lookup;";
    private static final String BSM_HEAD = "(" + LOOKUP + "Ljava/lang/String;Ljava/lang/invoke/MethodType;";
    private static final Handle BSM_OUTLINED = new Handle(H_INVOKESTATIC, LINKER, "outlined",
        BSM_HEAD + "Ljava/lang/String;Ljava/lang/String;)Ljava/lang/invoke/CallSite;", false);
    private static final Handle BSM_FIELD = new Handle(H_INVOKESTATIC, LINKER, "field",
        BSM_HEAD + "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)Ljava/lang/invoke/CallSite;", false);
    private static final Handle BSM_ACCESS = new Handle(H_INVOKESTATIC, LINKER, "access",
        BSM_HEAD + "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;II)Ljava/lang/invoke/CallSite;", false);
    private static final Handle BSM_LAMBDA = new Handle(H_INVOKESTATIC, LINKER, "lambda",
        BSM_HEAD + "[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;", false);

    record Result(ClassNode target, ClassNode holder, List<String> outlined, List<String> kept, List<String> sideFields) {
    }

    static final class OutlineException extends RuntimeException {
        OutlineException(String message) {
            super(message);
        }
    }

    private final String modId;
    private final String holderName;
    private final Predicate<String> modClass;
    private final ClassHeaders headers;

    private ClassNode woven;
    private String target;
    private final Map<String, MethodNode> outlined = new LinkedHashMap<>();
    private final Map<String, String[]> holderRefs = new HashMap<>();
    private final Map<String, FieldNode> addedFields = new HashMap<>();
    private final Set<String> addedKeys = new HashSet<>();

    Outliner(String modId, String holderName, Predicate<String> modClass, Function<String, byte[]> bytes) {
        this.modId = modId;
        this.holderName = holderName;
        this.modClass = modClass;
        this.headers = new ClassHeaders(bytes);
    }

    Result outline(ClassNode base, ClassNode woven) {
        this.woven = woven;
        this.target = woven.name;
        if ((woven.version & 0xFFFF) < V1_7) {
            throw new OutlineException("cannot hot reload mixins into " + target + ": class file version " + (woven.version & 0xFFFF) + " predates invokedynamic (Java 7)");
        }
        Set<String> baseMethods = new HashSet<>();
        for (MethodNode method : base.methods) baseMethods.add(method.name + method.desc);
        Set<String> baseFields = new HashSet<>();
        for (FieldNode field : base.fields) baseFields.add(field.name);

        for (FieldNode field : woven.fields) {
            if (!baseFields.contains(field.name)) addedFields.put(field.name, field);
        }

        List<MethodNode> added = new ArrayList<>();
        for (MethodNode method : woven.methods) {
            if (!baseMethods.contains(method.name + method.desc)) added.add(method);
        }
        for (MethodNode method : added) addedKeys.add(method.name + method.desc);

        List<MethodNode> pinnedDelegates = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        Set<String> holderNames = new HashSet<>();
        for (MethodNode method : added) {
            String key = method.name + method.desc;
            boolean isStatic = (method.access & ACC_STATIC) != 0;
            if (method.name.equals("<init>") || method.name.equals("<clinit>")) {
                kept.add(key);
                continue;
            }
            boolean pinned = !isStatic && (method.access & ACC_PRIVATE) == 0;
            if (pinned) {
                if (referencesModOrAdded(method)) pinnedDelegates.add(method);
                kept.add(key);
                continue;
            }
            if ((method.access & (ACC_SYNCHRONIZED | ACC_NATIVE | ACC_ABSTRACT)) != 0 || needsPackageAccess(method)) {
                kept.add(key);
                continue;
            }
            outlined.put(key, method);
        }
        for (MethodNode method : outlined.values()) {
            String name = uniqueName(holderNames, method.name, staticDesc(method));
            holderRefs.put(method.name + method.desc, new String[]{name, staticDesc(method)});
        }
        for (MethodNode method : pinnedDelegates) {
            String name = uniqueName(holderNames, method.name + "$pinned", staticDesc(method));
            holderRefs.put(method.name + method.desc, new String[]{name, staticDesc(method)});
        }

        ClassNode holder = new ClassNode();
        holder.visit(Math.max(woven.version, V1_8), ACC_PUBLIC | ACC_FINAL | ACC_SUPER | ACC_SYNTHETIC, holderName, null, "java/lang/Object", null);
        holder.sourceFile = woven.sourceFile;
        MethodNode lookup = new MethodNode(ACC_PUBLIC | ACC_STATIC, "$lookup", "()" + LOOKUP, null, null);
        lookup.instructions.add(new MethodInsnNode(INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup", "()" + LOOKUP, false));
        lookup.instructions.add(new InsnNode(ARETURN));
        holder.methods.add(lookup);

        for (MethodNode method : outlined.values()) {
            holder.methods.add(toHolder(method, holderRefs.get(method.name + method.desc)[0]));
        }
        for (MethodNode method : pinnedDelegates) {
            holder.methods.add(toHolder(method, holderRefs.get(method.name + method.desc)[0]));
        }
        MethodNode statics = extractStatics(base, kept);
        if (statics != null) holder.methods.add(statics);
        for (MethodNode method : holder.methods) {
            if (method != lookup) rewriteHolder(method);
        }

        woven.methods.removeIf(method -> outlined.containsKey(method.name + method.desc));
        for (MethodNode method : pinnedDelegates) delegate(method);
        for (MethodNode method : woven.methods) {
            if (!pinnedDelegates.contains(method)) rewriteTarget(method);
        }
        woven.fields.removeIf(field -> addedFields.containsKey(field.name));

        validateTarget();
        normalizeSessions(woven);

        List<String> outlinedNames = new ArrayList<>(outlined.keySet());
        for (MethodNode method : pinnedDelegates) outlinedNames.add(method.name + method.desc + " (pinned)");
        List<String> sideFields = new ArrayList<>();
        for (FieldNode field : addedFields.values()) sideFields.add(field.name + ":" + field.desc);
        boolean needsHolder = !outlined.isEmpty() || !pinnedDelegates.isEmpty() || statics != null;
        return new Result(woven, needsHolder ? holder : null, outlinedNames, kept, sideFields);
    }

    private void normalizeSessions(ClassNode node) {
        List<List<AnnotationNode>> groups = new ArrayList<>();
        for (MethodNode method : node.methods) {
            groups.add(method.invisibleAnnotations);
            groups.add(method.visibleAnnotations);
        }
        for (FieldNode field : node.fields) {
            groups.add(field.invisibleAnnotations);
            groups.add(field.visibleAnnotations);
        }
        for (List<AnnotationNode> group : groups) {
            if (group == null) continue;
            for (AnnotationNode annotation : group) {
                if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;") || annotation.values == null) continue;
                for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                    if ("sessionId".equals(annotation.values.get(i)) && !String.valueOf(annotation.values.get(i + 1)).startsWith("hotreload")) {
                        annotation.values.set(i + 1, "hotreload:" + modId);
                    }
                }
            }
        }
    }

    private String uniqueName(Set<String> taken, String name, String desc) {
        String candidate = name;
        int index = 1;
        while (!taken.add(candidate + desc) || candidate.equals("$lookup") || candidate.equals(STATICS)) candidate = name + "$" + index++;
        return candidate;
    }

    private String staticDesc(MethodNode method) {
        if ((method.access & ACC_STATIC) != 0) return method.desc;
        return "(L" + target + ";" + method.desc.substring(1);
    }

    private MethodNode toHolder(MethodNode source, String name) {
        int access = ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC | (source.access & (ACC_VARARGS | ACC_STRICT));
        MethodNode copy = new MethodNode(access, name, staticDesc(source), null, source.exceptions.toArray(new String[0]));
        source.accept(copy);
        copy.access = access;
        copy.name = name;
        copy.desc = staticDesc(source);
        copy.signature = null;
        copy.visibleAnnotations = null;
        copy.invisibleAnnotations = null;
        copy.visibleParameterAnnotations = null;
        copy.invisibleParameterAnnotations = null;
        copy.visibleAnnotableParameterCount = 0;
        copy.invisibleAnnotableParameterCount = 0;
        copy.visibleTypeAnnotations = null;
        copy.invisibleTypeAnnotations = null;
        copy.parameters = null;
        copy.annotationDefault = null;
        copy.visibleLocalVariableAnnotations = null;
        copy.invisibleLocalVariableAnnotations = null;
        stripFrames(copy);
        return copy;
    }

    private void delegate(MethodNode method) {
        InsnList body = new InsnList();
        body.add(new VarInsnNode(ALOAD, 0));
        int slot = 1;
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            body.add(new VarInsnNode(arg.getOpcode(ILOAD), slot));
            slot += arg.getSize();
        }
        String[] ref = holderRefs.get(method.name + method.desc);
        body.add(new InvokeDynamicInsnNode(ref[0], ref[1], BSM_OUTLINED, modId, target));
        body.add(new InsnNode(Type.getReturnType(method.desc).getOpcode(IRETURN)));
        method.instructions = body;
        method.tryCatchBlocks = new ArrayList<>();
        method.localVariables = null;
        method.visibleLocalVariableAnnotations = null;
        method.invisibleLocalVariableAnnotations = null;
        method.maxLocals = slot;
        method.maxStack = Math.max(slot, 2);
    }

    private void stripFrames(MethodNode method) {
        for (AbstractInsnNode insn : method.instructions.toArray()) {
            if (insn instanceof FrameNode) method.instructions.remove(insn);
        }
    }

    private boolean referencesModOrAdded(MethodNode method) {
        if (descMentionsMod(method.desc)) return true;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call) {
                if (call.owner.equals(target) && addedKeys.contains(call.name + call.desc)) return true;
                if (classMentionsMod(call.owner) || descMentionsMod(call.desc)) return true;
            } else if (insn instanceof FieldInsnNode field) {
                if (sideField(field)) return true;
                if (classMentionsMod(field.owner) || descMentionsMod(field.desc)) return true;
            } else if (insn instanceof TypeInsnNode type) {
                if (classMentionsMod(type.desc)) return true;
            } else if (insn instanceof LdcInsnNode ldc) {
                if (ldc.cst instanceof Type type && descMentionsMod(type.getDescriptor())) return true;
            } else if (insn instanceof InvokeDynamicInsnNode indy) {
                return true;
            }
        }
        return false;
    }

    private boolean needsPackageAccess(MethodNode method) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof TypeInsnNode type) {
                if (!classPublic(type.desc)) return true;
            } else if (insn instanceof LdcInsnNode ldc) {
                if (ldc.cst instanceof Type type && type.getSort() != Type.METHOD && !classPublic(type.getInternalName())) return true;
            } else if (insn instanceof MultiANewArrayInsnNode array) {
                if (!classPublic(array.desc)) return true;
            } else if (insn instanceof MethodInsnNode call && call.name.equals("<init>")) {
                if (!classPublic(call.owner) || !memberPublic(call.owner, call.name, call.desc, false)) return true;
            }
        }
        if (method.tryCatchBlocks != null) {
            for (TryCatchBlockNode block : method.tryCatchBlocks) {
                if (block.type != null && !classPublic(block.type)) return true;
            }
        }
        return false;
    }

    private boolean classPublic(String internal) {
        String name = internal;
        while (name.startsWith("[")) name = name.substring(1);
        if (name.length() == 1) return true;
        if (name.startsWith("L") && name.endsWith(";")) name = name.substring(1, name.length() - 1);
        if (modClass.test(name) || name.startsWith("java/")) return true;
        ClassNode header = header(name);
        return header != null && (header.access & ACC_PUBLIC) != 0;
    }

    private ClassNode header(String internal) {
        return internal.equals(target) ? woven : headers.get(internal);
    }

    private boolean memberPublic(String owner, String name, String desc, boolean field) {
        Set<String> seen = new HashSet<>();
        List<String> queue = new ArrayList<>();
        queue.add(owner);
        while (!queue.isEmpty()) {
            String current = queue.remove(0);
            if (!seen.add(current)) continue;
            ClassNode header = header(current);
            if (header == null) return false;
            if (field) {
                for (FieldNode node : header.fields) {
                    if (node.name.equals(name) && node.desc.equals(desc)) return (node.access & ACC_PUBLIC) != 0;
                }
            } else {
                for (MethodNode node : header.methods) {
                    if (node.name.equals(name) && node.desc.equals(desc)) return (node.access & ACC_PUBLIC) != 0;
                }
                if (name.equals("<init>")) return false;
            }
            if (header.superName != null) queue.add(header.superName);
            if (header.interfaces != null) queue.addAll(header.interfaces);
        }
        return false;
    }

    private boolean needsAccess(String owner, String name, String desc, boolean field) {
        if (owner.startsWith("[") || modClass.test(owner)) return false;
        return !classPublic(owner) || !memberPublic(owner, name, desc, field);
    }

    private boolean sideField(FieldInsnNode insn) {
        FieldNode added = addedFields.get(insn.name);
        if (added == null || !added.desc.equals(insn.desc)) return false;
        for (String current = insn.owner; current != null && !modClass.test(current); ) {
            if (current.equals(target)) return true;
            ClassNode header = headers.get(current);
            if (header == null) return false;
            for (FieldNode field : header.fields) {
                if (field.name.equals(insn.name) && field.desc.equals(insn.desc)) return false;
            }
            current = header.superName;
        }
        return false;
    }

    private MethodNode extractStatics(ClassNode base, List<String> kept) {
        MethodNode clinit = findMethod(woven, CLINIT);
        if (clinit == null) return null;
        boolean baseClinit = findMethod(base, CLINIT) != null;
        AbstractInsnNode start = baseClinit ? removeClinitMarker(clinit) : clinit.instructions.getFirst();
        List<AbstractInsnNode> chunk = new ArrayList<>();
        for (AbstractInsnNode insn = start; insn != null; insn = insn.getNext()) chunk.add(insn);
        while (!chunk.isEmpty() && chunk.get(chunk.size() - 1).getOpcode() != RETURN) chunk.remove(chunk.size() - 1);
        if (!chunk.isEmpty()) chunk.remove(chunk.size() - 1);
        MethodNode statics = chunk.stream().anyMatch(insn -> insn.getOpcode() >= 0) ? copyStatics(clinit, chunk) : null;
        if (statics != null && needsPackageAccess(statics)) {
            kept.add(CLINIT + " static initializer (needs package access, not rerun on reload)");
            statics = null;
        } else if (statics != null) {
            removeChunk(clinit, chunk);
        }
        for (AbstractInsnNode insn : clinit.instructions.toArray()) {
            if (insn.getOpcode() == RETURN) clinit.instructions.insertBefore(insn, staticsCall());
        }
        return statics;
    }

    private AbstractInsnNode removeClinitMarker(MethodNode clinit) {
        for (AbstractInsnNode insn : clinit.instructions.toArray()) {
            if (insn instanceof LdcInsnNode ldc && CLINIT_MARKER.equals(ldc.cst)) {
                AbstractInsnNode pop = insn.getNext();
                AbstractInsnNode next = pop.getNext();
                clinit.instructions.remove(insn);
                clinit.instructions.remove(pop);
                return next;
            }
        }
        return null;
    }

    private MethodNode copyStatics(MethodNode clinit, List<AbstractInsnNode> chunk) {
        Map<LabelNode, LabelNode> labels = new HashMap<>();
        for (AbstractInsnNode insn : clinit.instructions) {
            if (insn instanceof LabelNode label) labels.put(label, new LabelNode());
        }
        MethodNode statics = new MethodNode(ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC, STATICS, "()V", null, null);
        for (AbstractInsnNode insn : chunk) {
            if (!(insn instanceof LineNumberNode) && !(insn instanceof FrameNode)) statics.instructions.add(insn.clone(labels));
        }
        statics.instructions.add(new InsnNode(RETURN));
        for (TryCatchBlockNode block : clinit.tryCatchBlocks) {
            if (chunk.contains(block.start)) {
                statics.tryCatchBlocks.add(new TryCatchBlockNode(labels.get(block.start), labels.get(block.end), labels.get(block.handler), block.type));
            }
        }
        return statics;
    }

    private void removeChunk(MethodNode clinit, List<AbstractInsnNode> chunk) {
        clinit.tryCatchBlocks.removeIf(block -> chunk.contains(block.start));
        if (clinit.localVariables != null) clinit.localVariables.removeIf(local -> chunk.contains(local.start));
        for (AbstractInsnNode insn : chunk) {
            if (insn.getOpcode() >= 0) clinit.instructions.remove(insn);
        }
    }

    private InsnList staticsCall() {
        InsnList call = new InsnList();
        call.add(new LdcInsnNode(modId));
        call.add(new LdcInsnNode(target));
        call.add(new MethodInsnNode(INVOKESTATIC, LINKER, "statics", "(Ljava/lang/String;Ljava/lang/String;)V", false));
        return call;
    }

    private static MethodNode findMethod(ClassNode node, String name) {
        for (MethodNode method : node.methods) {
            if (method.name.equals(name) && method.desc.equals("()V")) return method;
        }
        return null;
    }

    private void rewriteHolder(MethodNode method) {
        ListIterator<AbstractInsnNode> it = method.instructions.iterator();
        while (it.hasNext()) {
            AbstractInsnNode insn = it.next();
            if (insn instanceof MethodInsnNode call) {
                String[] ref = call.owner.equals(target) ? holderRefs.get(call.name + call.desc) : null;
                if (ref != null && outlined.containsKey(call.name + call.desc)) {
                    it.set(new MethodInsnNode(INVOKESTATIC, holderName, ref[0], ref[1], false));
                } else if (call.name.equals("<init>")) {
                    continue;
                } else if (call.getOpcode() == INVOKESPECIAL || needsAccess(call.owner, call.name, call.desc, false)) {
                    InvokeDynamicInsnNode indy = accessIndy(call.getOpcode(), call.owner, call.name, call.desc, call.itf);
                    indy.desc = erase(indy.desc);
                    it.set(indy);
                }
            } else if (insn instanceof FieldInsnNode field) {
                if (sideField(field)) {
                    InvokeDynamicInsnNode indy = fieldIndy(field);
                    indy.desc = erase(indy.desc);
                    it.set(indy);
                } else if (needsAccess(field.owner, field.name, field.desc, true)) {
                    InvokeDynamicInsnNode indy = accessIndy(field.getOpcode(), field.owner, field.name, field.desc, false);
                    indy.desc = erase(indy.desc);
                    it.set(indy);
                }
            } else if (insn instanceof InvokeDynamicInsnNode indy) {
                rewriteHolderIndy(it, indy);
            } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Handle handle) {
                Handle mapped = holderHandle(handle);
                if (mapped != null) ldc.cst = mapped;
            }
        }
    }

    private void rewriteHolderIndy(ListIterator<AbstractInsnNode> it, InvokeDynamicInsnNode indy) {
        boolean targetPrivate = false;
        Object[] args = indy.bsmArgs.clone();
        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof Handle handle) {
                Handle mapped = holderHandle(handle);
                if (mapped != null) {
                    args[i] = mapped;
                } else if (handle.getOwner().equals(target) || needsAccess(handle.getOwner(), handle.getName(), handle.getDesc(), handle.getTag() <= H_PUTSTATIC)) {
                    args[i] = MARKER + "T" + "\u0000" + handle.getTag() + "\u0000" + handle.getOwner() + "\u0000" + handle.getName() + "\u0000" + handle.getDesc() + "\u0000" + (handle.isInterface() ? 1 : 0);
                    targetPrivate = true;
                }
            }
        }
        if (targetPrivate) {
            Object[] lambdaArgs = new Object[args.length + 3];
            lambdaArgs[0] = modId;
            lambdaArgs[1] = target;
            lambdaArgs[2] = indy.bsm;
            System.arraycopy(args, 0, lambdaArgs, 3, args.length);
            it.set(new InvokeDynamicInsnNode(indy.name, indy.desc, BSM_LAMBDA, lambdaArgs));
        } else {
            indy.bsmArgs = args;
        }
    }

    private Handle holderHandle(Handle handle) {
        if (!handle.getOwner().equals(target)) return null;
        String key = handle.getName() + handle.getDesc();
        if (!outlined.containsKey(key)) return null;
        String[] ref = holderRefs.get(key);
        return new Handle(H_INVOKESTATIC, holderName, ref[0], ref[1], false);
    }

    private void rewriteTarget(MethodNode method) {
        ListIterator<AbstractInsnNode> it = method.instructions.iterator();
        while (it.hasNext()) {
            AbstractInsnNode insn = it.next();
            if (insn instanceof MethodInsnNode call) {
                if (call.owner.equals(target) && outlined.containsKey(call.name + call.desc)) {
                    String[] ref = holderRefs.get(call.name + call.desc);
                    it.set(new InvokeDynamicInsnNode(ref[0], ref[1], BSM_OUTLINED, modId, target));
                }
            } else if (insn instanceof FieldInsnNode field) {
                if (sideField(field)) it.set(fieldIndy(field));
            } else if (insn instanceof InvokeDynamicInsnNode indy) {
                boolean touched = false;
                Object[] args = new Object[indy.bsmArgs.length + 3];
                args[0] = modId;
                args[1] = target;
                args[2] = indy.bsm;
                for (int i = 0; i < indy.bsmArgs.length; i++) {
                    Object arg = indy.bsmArgs[i];
                    if (arg instanceof Handle handle && handle.getOwner().equals(target) && outlined.containsKey(handle.getName() + handle.getDesc())) {
                        String[] ref = holderRefs.get(handle.getName() + handle.getDesc());
                        arg = MARKER + "H" + "\u0000" + ref[0] + "\u0000" + ref[1];
                        touched = true;
                    }
                    args[i + 3] = arg;
                }
                if (touched) it.set(new InvokeDynamicInsnNode(indy.name, indy.desc, BSM_LAMBDA, args));
            } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Handle handle) {
                if (handle.getOwner().equals(target) && outlined.containsKey(handle.getName() + handle.getDesc())) {
                    throw new OutlineException("method handle constant to outlined member " + handle.getName() + " in " + method.name);
                }
            }
        }
    }

    private InvokeDynamicInsnNode fieldIndy(FieldInsnNode field) {
        String desc = switch (field.getOpcode()) {
            case GETFIELD -> "(L" + target + ";)" + field.desc;
            case PUTFIELD -> "(L" + target + ";" + field.desc + ")V";
            case GETSTATIC -> "()" + field.desc;
            default -> "(" + field.desc + ")V";
        };
        return new InvokeDynamicInsnNode(field.name, desc, BSM_FIELD, modId, target, field.desc, field.getOpcode());
    }

    private String erase(String desc) {
        Type[] arguments = Type.getArgumentTypes(desc);
        for (int i = 0; i < arguments.length; i++) {
            if (!accessible(arguments[i])) arguments[i] = OBJECT;
        }
        Type result = Type.getReturnType(desc);
        return Type.getMethodDescriptor(accessible(result) ? result : accessibleSuper(result), arguments);
    }

    private boolean accessible(Type type) {
        return type.getSort() != Type.OBJECT && type.getSort() != Type.ARRAY || classPublic(type.getDescriptor());
    }

    private Type accessibleSuper(Type type) {
        if (type.getSort() != Type.OBJECT) return OBJECT;
        for (ClassNode header = header(type.getInternalName()); header != null && header.superName != null; header = header(header.superName)) {
            if (classPublic(header.superName)) return Type.getObjectType(header.superName);
        }
        return OBJECT;
    }

    private InvokeDynamicInsnNode accessIndy(int opcode, String owner, String name, String desc, boolean itf) {
        String indyDesc = switch (opcode) {
            case GETFIELD -> "(L" + owner + ";)" + desc;
            case PUTFIELD -> "(L" + owner + ";" + desc + ")V";
            case GETSTATIC -> "()" + desc;
            case PUTSTATIC -> "(" + desc + ")V";
            case INVOKESTATIC -> desc;
            default -> "(" + Type.getObjectType(owner).getDescriptor() + desc.substring(1);
        };
        return new InvokeDynamicInsnNode(name, indyDesc, BSM_ACCESS, target, owner, desc, opcode, itf ? 1 : 0);
    }

    private boolean classMentionsMod(String internal) {
        String name = internal;
        while (name.startsWith("[")) name = name.substring(1);
        if (name.startsWith("L") && name.endsWith(";")) name = name.substring(1, name.length() - 1);
        return modClass.test(name);
    }

    private boolean descMentionsMod(String desc) {
        int index = 0;
        while ((index = desc.indexOf('L', index)) >= 0) {
            int end = desc.indexOf(';', index);
            if (end < 0) return false;
            if (modClass.test(desc.substring(index + 1, end))) return true;
            index = end + 1;
        }
        return false;
    }

    private void validateTarget() {
        List<String> problems = new ArrayList<>();
        for (String itf : woven.interfaces) {
            if (modClass.test(itf)) problems.add("implements reloadable mod interface " + itf + " (only mixin interfaces can be added to targets)");
        }
        for (FieldNode field : woven.fields) {
            if (descMentionsMod(field.desc)) problems.add("field " + field.name + " has mod type " + field.desc);
        }
        for (MethodNode method : woven.methods) {
            if (descMentionsMod(method.desc)) problems.add("method " + method.name + method.desc + " has mod types in its descriptor");
            for (AbstractInsnNode insn : method.instructions) {
                String ref = null;
                if (insn instanceof MethodInsnNode call) {
                    if (classMentionsMod(call.owner) || descMentionsMod(call.desc)) ref = call.owner + "." + call.name + call.desc;
                    else if (call.owner.equals(target) && outlined.containsKey(call.name + call.desc)) ref = "outlined " + call.name;
                } else if (insn instanceof FieldInsnNode field) {
                    if (classMentionsMod(field.owner) || descMentionsMod(field.desc)) ref = field.owner + "." + field.name;
                } else if (insn instanceof TypeInsnNode type) {
                    if (classMentionsMod(type.desc)) ref = type.desc;
                } else if (insn instanceof LdcInsnNode ldc) {
                    if (ldc.cst instanceof Type type && descMentionsMod(type.getDescriptor())) ref = type.getDescriptor();
                } else if (insn instanceof InvokeDynamicInsnNode indy) {
                    if (descMentionsMod(indy.desc)) ref = "indy " + indy.name + indy.desc;
                    for (Object arg : indy.bsmArgs) {
                        if (arg instanceof Type type && descMentionsMod(type.getDescriptor())) ref = "indy arg " + type;
                        if (arg instanceof Handle handle && (classMentionsMod(handle.getOwner()) || descMentionsMod(handle.getDesc()))) ref = "indy handle " + handle;
                    }
                } else if (insn instanceof MultiANewArrayInsnNode array) {
                    if (classMentionsMod(array.desc)) ref = array.desc;
                }
                if (ref != null) problems.add(method.name + method.desc + " references " + ref);
            }
            if (method.tryCatchBlocks != null) {
                for (TryCatchBlockNode block : method.tryCatchBlocks) {
                    if (block.type != null && classMentionsMod(block.type)) problems.add(method.name + " catches mod type " + block.type);
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new OutlineException("cannot outline " + target + ":\n  " + String.join("\n  ", problems));
        }
    }
}
