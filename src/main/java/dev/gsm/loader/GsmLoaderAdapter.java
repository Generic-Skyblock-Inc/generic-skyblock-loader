package dev.gsm.loader;

import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.ModContainer;

public final class GsmLoaderAdapter implements LanguageAdapter {
    public GsmLoaderAdapter() {
        GsmBootstrap.run();
    }

    @Override
    public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
        throw new LanguageAdapterException("gsm-loader adapter is for preboot only");
    }
}
