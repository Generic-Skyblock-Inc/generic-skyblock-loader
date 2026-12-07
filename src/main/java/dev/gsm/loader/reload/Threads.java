package dev.gsm.loader.reload;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class Threads {
    private static final long GRACE_MILLIS = Long.getLong("hotreload.threadGraceMillis", 300);
    private static final long INTERRUPT_MILLIS = Long.getLong("hotreload.threadInterruptMillis", 1000);

    private Threads() {}

    static HotReload.ThreadSweep sweep(ClassLoader loader) throws InterruptedException {
        String name = loader.getName();
        List<Thread> found = attributed(loader);
        if (found.isEmpty()) return new HotReload.ThreadSweep(name, 0, 0, 0, List.of());
        List<Thread> live = await(found, loader, GRACE_MILLIS);
        int interrupted = 0;
        for (Thread thread : live) {
            if (!owns(thread, loader)) continue;
            ReloadLog.debug("hot reload: interrupting %s left behind by %s", thread.getName(), name);
            thread.interrupt();
            interrupted++;
        }
        List<Thread> survivors = await(live, loader, INTERRUPT_MILLIS);
        List<String> names = new ArrayList<>();
        for (Thread thread : survivors) {
            names.add(thread.getName());
            ReloadLog.warn("hot reload: thread '%s' (%s) of retired %s is still running: %s", thread.getName(), thread.getState(), name, top(thread.getStackTrace()));
        }
        HotReload.ThreadSweep sweep = new HotReload.ThreadSweep(name, found.size(), found.size() - live.size(), interrupted, List.copyOf(names));
        ReloadLog.info("hot reload: %s %s", name, sweep.summary());
        return sweep;
    }

    private static List<Thread> await(List<Thread> threads, ClassLoader loader, long millis) throws InterruptedException {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        List<Thread> live = threads;
        while (true) {
            List<Thread> next = new ArrayList<>();
            for (Thread thread : live) if (thread.isAlive() && (owns(thread, loader) || runs(thread.getStackTrace(), loader))) next.add(thread);
            live = next;
            if (live.isEmpty() || System.nanoTime() >= deadline) return live;
            Thread.sleep(20);
        }
    }

    static List<Thread> attributed(ClassLoader loader) {
        List<Thread> out = new ArrayList<>();
        for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
            Thread thread = entry.getKey();
            if (thread != Thread.currentThread() && thread.isAlive() && (owns(thread, loader) || runs(entry.getValue(), loader))) out.add(thread);
        }
        return out;
    }

    private static boolean owns(Thread thread, ClassLoader loader) {
        return thread.getContextClassLoader() == loader || Teardown.owned(thread, loader);
    }

    private static boolean runs(StackTraceElement[] stack, ClassLoader loader) {
        String name = loader.getName();
        for (StackTraceElement frame : stack) {
            if (name.equals(frame.getClassLoaderName())) return true;
        }
        return false;
    }

    private static String top(StackTraceElement[] stack) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(4, stack.length); i++) out.append(i == 0 ? "" : " <- ").append(stack[i]);
        return out.toString();
    }
}
