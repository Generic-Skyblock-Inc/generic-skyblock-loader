package dev.gsm.loader.reload.rt;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

public final class FieldSlots {
    private static final Map<String, Slot> SLOTS = new ConcurrentHashMap<>();
    private static final MethodHandle GET;
    private static final MethodHandle SET;
    private static final MethodHandle GET_STATIC;
    private static final MethodHandle SET_STATIC;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            GET = lookup.findVirtual(Slot.class, "get", MethodType.methodType(Object.class, Object.class));
            SET = lookup.findVirtual(Slot.class, "set", MethodType.methodType(void.class, Object.class, Object.class));
            GET_STATIC = lookup.findVirtual(Slot.class, "getStatic", MethodType.methodType(Object.class));
            SET_STATIC = lookup.findVirtual(Slot.class, "setStatic", MethodType.methodType(void.class, Object.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private FieldSlots() {}

    static Slot slot(String modId, String target, String name, String desc) {
        return SLOTS.computeIfAbsent(modId + "|" + target + "|" + name + "|" + desc, key -> new Slot(modId, desc));
    }

    public static int reset(String modId) {
        int cleared = 0;
        for (Slot slot : SLOTS.values()) {
            if (slot.modId.equals(modId)) {
                slot.clear();
                cleared++;
            }
        }
        return cleared;
    }

    public static final class Slot {
        private final String modId;
        private final Object defaultValue;
        private final ReferenceQueue<Object> queue = new ReferenceQueue<>();
        private volatile AtomicReferenceArray<Entry> table = new AtomicReferenceArray<>(16);
        private int size;
        private volatile Object staticValue;

        Slot(String modId, String desc) {
            this.modId = modId;
            this.defaultValue = switch (desc) {
                case "Z" -> Boolean.FALSE;
                case "B" -> (byte) 0;
                case "C" -> (char) 0;
                case "S" -> (short) 0;
                case "I" -> 0;
                case "J" -> 0L;
                case "F" -> 0f;
                case "D" -> 0d;
                default -> null;
            };
            this.staticValue = defaultValue;
        }

        MethodHandle getter() {
            return GET.bindTo(this);
        }

        MethodHandle setter() {
            return SET.bindTo(this);
        }

        MethodHandle staticGetter() {
            return GET_STATIC.bindTo(this);
        }

        MethodHandle staticSetter() {
            return SET_STATIC.bindTo(this);
        }

        public Object get(Object owner) {
            Objects.requireNonNull(owner);
            AtomicReferenceArray<Entry> tab = table;
            for (Entry entry = tab.get(index(owner, tab.length())); entry != null; entry = entry.next) {
                if (entry.get() == owner) return entry.value;
            }
            return defaultValue;
        }

        public synchronized void set(Object owner, Object value) {
            Objects.requireNonNull(owner);
            expunge();
            AtomicReferenceArray<Entry> tab = table;
            int index = index(owner, tab.length());
            for (Entry entry = tab.get(index); entry != null; entry = entry.next) {
                if (entry.get() == owner) {
                    entry.value = value == null ? defaultValue : value;
                    return;
                }
            }
            if (value == null || value.equals(defaultValue)) return;
            if (size + 1 > tab.length() * 3 / 4) {
                tab = resize(tab);
                index = index(owner, tab.length());
            }
            tab.set(index, new Entry(owner, value, System.identityHashCode(owner), tab.get(index), queue));
            size++;
        }

        public Object getStatic() {
            return staticValue;
        }

        public void setStatic(Object value) {
            staticValue = value == null ? defaultValue : value;
        }

        synchronized void clear() {
            table = new AtomicReferenceArray<>(16);
            size = 0;
            staticValue = defaultValue;
        }

        private AtomicReferenceArray<Entry> resize(AtomicReferenceArray<Entry> old) {
            AtomicReferenceArray<Entry> grown = new AtomicReferenceArray<>(old.length() * 2);
            size = 0;
            for (int i = 0; i < old.length(); i++) {
                for (Entry entry = old.get(i); entry != null; entry = entry.next) {
                    Object owner = entry.get();
                    if (owner == null) continue;
                    int index = index(owner, grown.length());
                    grown.set(index, new Entry(owner, entry.value, entry.hash, grown.get(index), queue));
                    size++;
                }
            }
            table = grown;
            return grown;
        }

        private void expunge() {
            AtomicReferenceArray<Entry> tab = table;
            Object stale;
            while ((stale = queue.poll()) != null) {
                Entry dead = (Entry) stale;
                int index = dead.hash & (tab.length() - 1);
                Entry previous = null;
                for (Entry entry = tab.get(index); entry != null; previous = entry, entry = entry.next) {
                    if (entry != dead) continue;
                    if (previous == null) tab.set(index, entry.next);
                    else previous.next = entry.next;
                    size--;
                    break;
                }
            }
        }

        private static int index(Object owner, int length) {
            return System.identityHashCode(owner) & (length - 1);
        }
    }

    private static final class Entry extends WeakReference<Object> {
        private final int hash;
        private volatile Entry next;
        private volatile Object value;

        Entry(Object owner, Object value, int hash, Entry next, ReferenceQueue<Object> queue) {
            super(owner, queue);
            this.hash = hash;
            this.value = value;
            this.next = next;
        }
    }
}
