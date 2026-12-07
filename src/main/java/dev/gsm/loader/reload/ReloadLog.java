package dev.gsm.loader.reload;

import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;

final class ReloadLog {
    private static final LogCategory CATEGORY = LogCategory.createCustom("hotreload");

    private ReloadLog() {}

    static boolean debug() {
        return Boolean.getBoolean("hotreload.debug");
    }

    static void info(String format, Object... args) {
        Log.info(CATEGORY, format, args);
    }

    static void debug(String format, Object... args) {
        if (debug()) Log.info(CATEGORY, format, args);
        else Log.debug(CATEGORY, format, args);
    }

    static void warn(String format, Object... args) {
        Log.warn(CATEGORY, format, args);
    }

    static void warn(String message, Throwable error) {
        Log.warn(CATEGORY, message, error);
    }

    static void error(String format, Object... args) {
        Log.error(CATEGORY, format, args);
    }

    static void error(String message, Throwable error) {
        Log.error(CATEGORY, message, error);
    }
}
