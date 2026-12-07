package dev.gsm.loader.reload.weaver;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

final class ClassHeaders {
    private final Function<String, byte[]> bytes;
    private final Map<String, ClassNode> cache = new HashMap<>();

    ClassHeaders(Function<String, byte[]> bytes) {
        this.bytes = bytes;
    }

    ClassNode get(String internal) {
        if (cache.containsKey(internal)) return cache.get(internal);
        byte[] data = bytes.apply(internal);
        ClassNode node = null;
        if (data != null) {
            node = new ClassNode();
            new ClassReader(data).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        cache.put(internal, node);
        return node;
    }
}
