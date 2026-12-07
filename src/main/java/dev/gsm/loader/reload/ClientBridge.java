package dev.gsm.loader.reload;

import dev.gsm.loader.reload.ClientHooks.Reflect;
import java.lang.reflect.Method;
import java.util.List;
import java.util.function.UnaryOperator;

final class ClientBridge {
    private static final String MINECRAFT = "net.minecraft.client.Minecraft";

    private ClientBridge() {}

    static ClassLoader gameLoader() {
        return ClientBridge.class.getClassLoader();
    }

    static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, gameLoader());
    }

    static Object minecraft() throws ReflectiveOperationException {
        return type(MINECRAFT).getMethod("getInstance").invoke(null);
    }

    static boolean onClientThread() {
        try {
            return (boolean) Reflect.call(minecraft(), "isSameThread");
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    static void execute(Runnable task) throws ReflectiveOperationException {
        Object client = minecraft();
        Method execute = Reflect.method(client.getClass(), "execute", Runnable.class);
        execute.invoke(client, task);
    }

    static Object screen() throws ReflectiveOperationException {
        Object gui = Reflect.get(minecraft(), "gui");
        return Reflect.call(gui, "screen");
    }

    static void setScreen(Object screen) throws ReflectiveOperationException {
        Object gui = Reflect.get(minecraft(), "gui");
        Method set = Reflect.method(gui.getClass(), "setScreen", type("net.minecraft.client.gui.screens.Screen"));
        set.invoke(gui, screen);
    }

    static Object connection() throws ReflectiveOperationException {
        return Reflect.call(minecraft(), "getConnection");
    }

    private static final int BRACKET = 0x555555;
    private static final int ACCENT = 0x4A8CF7;
    private static final int BODY = 0xFFFFFF;
    private static final int LINK = 0x55FFFF;

    static void chat(String text) {
        chat(null, List.of(HotReload.ChatPart.text(text)));
    }

    static void chat(String brand, List<HotReload.ChatPart> parts) {
        String label = brand == null ? "hotreload" : brand;
        try {
            Object message = styled("[", BRACKET, null, null, null);
            append(message, styled(label, ACCENT, null, null, null));
            append(message, styled("] ", BRACKET, null, null, null));
            for (HotReload.ChatPart part : parts) {
                boolean clickable = part.command() != null || part.url() != null;
                append(message, styled(part.text(), part.color() >= 0 ? part.color() : clickable ? LINK : BODY, part.command(), part.url(), part.hover()));
            }
            Object chat = Reflect.call(Reflect.get(Reflect.get(minecraft(), "gui"), "hud"), "getChat");
            Reflect.method(chat.getClass(), "addClientSystemMessage", type("net.minecraft.network.chat.Component")).invoke(chat, message);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            StringBuilder plain = new StringBuilder("[" + label + "] ");
            for (HotReload.ChatPart part : parts) plain.append(part.text());
            ReloadLog.info("%s", plain);
        }
    }

    private static void append(Object message, Object child) throws ReflectiveOperationException {
        message.getClass().getMethod("append", type("net.minecraft.network.chat.Component")).invoke(message, child);
    }

    private static Object styled(String text, int color, String command, java.net.URI url, String hover) throws ReflectiveOperationException {
        Class<?> componentType = type("net.minecraft.network.chat.Component");
        Object component = componentType.getMethod("literal", String.class).invoke(null, text);
        Class<?> styleType = type("net.minecraft.network.chat.Style");
        Class<?> clickType = type("net.minecraft.network.chat.ClickEvent");
        Object click = command != null ? type("net.minecraft.network.chat.ClickEvent$RunCommand").getConstructor(String.class).newInstance(command)
            : url != null ? type("net.minecraft.network.chat.ClickEvent$OpenUrl").getConstructor(java.net.URI.class).newInstance(url) : null;
        Object hoverEvent = hover == null ? null : type("net.minecraft.network.chat.HoverEvent$ShowText").getConstructor(componentType)
            .newInstance(componentType.getMethod("literal", String.class).invoke(null, hover));
        Method withColor = Reflect.method(styleType, "withColor", int.class);
        Method withUnderlined = Reflect.method(styleType, "withUnderlined", Boolean.class);
        Method withClick = Reflect.method(styleType, "withClickEvent", clickType);
        Method withHover = Reflect.method(styleType, "withHoverEvent", type("net.minecraft.network.chat.HoverEvent"));
        UnaryOperator<Object> operator = style -> {
            try {
                Object out = withColor.invoke(style, color);
                if (click != null) out = withClick.invoke(withUnderlined.invoke(out, Boolean.TRUE), click);
                if (hoverEvent != null) out = withHover.invoke(out, hoverEvent);
                return out;
            } catch (ReflectiveOperationException e) {
                return style;
            }
        };
        return component.getClass().getMethod("withStyle", UnaryOperator.class).invoke(component, operator);
    }

    static boolean inWorld() {
        try {
            return Reflect.get(minecraft(), "player") != null;
        } catch (ReflectiveOperationException | LinkageError e) {
            return false;
        }
    }
}
