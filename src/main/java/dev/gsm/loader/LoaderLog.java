package dev.gsm.loader;

import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;

final class LoaderLog {
    private static final LogCategory CATEGORY = LogCategory.createCustom("gsm-loader");

    private LoaderLog() {}

    static void info(String format, Object... args) {
        Log.info(CATEGORY, format, args);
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
