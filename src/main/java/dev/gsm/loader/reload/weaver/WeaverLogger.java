package dev.gsm.loader.reload.weaver;

import java.util.function.BiConsumer;
import org.spongepowered.asm.logging.Level;
import org.spongepowered.asm.logging.LoggerAdapterAbstract;

final class WeaverLogger extends LoggerAdapterAbstract {
    private final BiConsumer<String, Object> sink;

    WeaverLogger(String id, BiConsumer<String, Object> sink) {
        super(id);
        this.sink = sink;
    }

    @Override
    public String getType() {
        return "HotReload";
    }

    @Override
    public void catching(Level level, Throwable t) {
        log(level, "Catching " + t, t);
    }

    @Override
    public void log(Level level, String message, Object... params) {
        if (!enabled(level)) return;
        FormattedMessage formatted = new FormattedMessage(message, params);
        emit(level, "[mixin/" + getId() + "] " + formatted.getMessage(), formatted.getThrowable());
    }

    @Override
    public void log(Level level, String message, Throwable t) {
        if (!enabled(level)) return;
        emit(level, "[mixin/" + getId() + "] " + message, t);
    }

    @Override
    public <T extends Throwable> T throwing(T t) {
        log(Level.WARN, "Throwing " + t, t);
        return t;
    }

    private boolean enabled(Level level) {
        return level != Level.DEBUG && level != Level.TRACE || Boolean.getBoolean("hotreload.debug");
    }

    private void emit(Level level, String message, Throwable t) {
        String tag = switch (level) {
            case FATAL, ERROR -> "error";
            case WARN -> "warn";
            default -> "info";
        };
        sink.accept(tag, t == null ? message : new Object[]{message, t});
    }
}
