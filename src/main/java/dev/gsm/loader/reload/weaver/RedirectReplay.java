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
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.injection.struct.InjectionNodes.InjectionNode;
import org.spongepowered.asm.mixin.injection.struct.Target;
import org.spongepowered.asm.mixin.transformer.ext.IExtension;
import org.spongepowered.asm.mixin.transformer.ext.IExtensionRegistry;
import org.spongepowered.asm.mixin.transformer.ext.ITargetClassContext;

final class RedirectReplay implements IExtension, Opcodes {
    private static final String MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";

    private record Site(MethodNode method, MethodInsnNode original, MethodInsnNode handler, LabelNode receiver, String mixin) {
    }

    private final ClassHeaders headers;
    private final BiConsumer<String, Object> log;
    private final Map<ITargetClassContext, List<Site>> pending = Collections.synchronizedMap(new IdentityHashMap<>());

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
        @SuppressWarnings("unchecked")
        List<IExtension> current = new ArrayList<>((List<IExtension>) active.get(registry));
        current.add(lateIndex(current), replay);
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
    }

    @Override
    public boolean checkActive(MixinEnvironment environment) {
        return true;
    }

    @Override
    public void preApply(ITargetClassContext context) {
        ClassNode node = context.getClassNode();
        Map<String, MethodNode> merged = new HashMap<>();
        for (MethodNode method : node.methods) {
            if (annotation(method, MERGED) != null) merged.put(method.name + method.desc, method);
        }
        if (merged.isEmpty()) return;
        List<Site> sites = new ArrayList<>();
        for (MethodNode method : node.methods) {
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(node.name)) continue;
                MethodNode handler = merged.get(call.name + call.desc);
                if (handler == null) continue;
                try {
                    Site site = unredirect(method, call, handler);
                    if (site != null) sites.add(site);
                } catch (RuntimeException failure) {
                    log.accept("debug", "[weaver] could not replay redirect " + call.name + " in " + node.name + "." + method.name + ": " + failure);
                }
            }
        }
        if (!sites.isEmpty()) pending.put(context, sites);
    }

    private Site unredirect(MethodNode method, MethodInsnNode call, MethodNode handler) {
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
            AbstractInsnNode cursor = call.getPrevious();
            for (int i = 0; i < handlerArgs.length; i++) {
                if (!(cursor instanceof VarInsnNode load) || load.getOpcode() < ILOAD || load.getOpcode() > ALOAD) return null;
                cursor = cursor.getPrevious();
            }
            if (!(cursor instanceof VarInsnNode self) || self.getOpcode() != ALOAD || self.var != 0) return null;
            receiver = cursor;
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
