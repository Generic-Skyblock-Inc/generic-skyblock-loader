package dev.gsm.loader.reload;

import java.lang.reflect.Proxy;
import net.fabricmc.api.ClientModInitializer;

public final class HotReloadClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        Teardown.attempt("track client start", () -> {
            listen("net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents", "CLIENT_STARTED", args -> {
                HotReloadFramework.clientStarted = true;
                for (String line : HotReload.status()) ReloadLog.info("%s", line);
            });
            return null;
        });
        Teardown.attempt("register /hotreload", () -> {
            listen("net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback", "EVENT", args -> HotReloadCommand.register(args[0]));
            return null;
        });
    }

    private interface Handler {
        void handle(Object[] args) throws Throwable;
    }

    private static void listen(String owner, String field, Handler handler) throws ReflectiveOperationException {
        Object event = Teardown.event(owner, field);
        Class<?> type = ClientHooks.Reflect.get(event, "handlers").getClass().getComponentType();
        Object listener = Proxy.newProxyInstance(HotReloadClient.class.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> "hotreload-" + field;
                };
            }
            handler.handle(args);
            return null;
        });
        ClientBridge.type("net.fabricmc.fabric.api.event.Event").getMethod("register", Object.class).invoke(event, listener);
    }

}
