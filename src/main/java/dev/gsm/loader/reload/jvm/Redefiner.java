package dev.gsm.loader.reload.jvm;

import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import java.util.function.Consumer;

public interface Redefiner {
    String name();

    boolean canRedefine();

    void redefine(Map<Class<?>, byte[]> definitions) throws Exception;

    Redefiner NONE = new Redefiner() {
        @Override
        public String name() {
            return "none";
        }

        @Override
        public boolean canRedefine() {
            return false;
        }

        @Override
        public void redefine(Map<Class<?>, byte[]> definitions) {
            throw new UnsupportedOperationException("class redefinition is unavailable");
        }
    };

    static Redefiner lazy(Consumer<String> unavailable) {
        return new Redefiner() {
            private Redefiner delegate;

            private synchronized Redefiner delegate() {
                if (delegate == null) delegate = load(unavailable);
                return delegate;
            }

            @Override
            public String name() {
                return delegate().name();
            }

            @Override
            public boolean canRedefine() {
                return delegate().canRedefine();
            }

            @Override
            public void redefine(Map<Class<?>, byte[]> definitions) throws Exception {
                delegate().redefine(definitions);
            }
        };
    }

    private static Redefiner load(Consumer<String> unavailable) {
        int feature = Runtime.version().feature();
        if (feature < 22) {
            unavailable.accept("java " + feature + " has no ffm");
            return NONE;
        }
        try {
            return (Redefiner) Class.forName("dev.gsm.loader.reload.jvm.FfmJvmti", true, Redefiner.class.getClassLoader()).getMethod("create").invoke(null);
        } catch (Throwable failure) {
            unavailable.accept((failure instanceof InvocationTargetException wrapped && wrapped.getCause() != null ? wrapped.getCause() : failure).toString());
            return NONE;
        }
    }
}
