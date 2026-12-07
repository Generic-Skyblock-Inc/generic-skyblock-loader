package dev.gsm.loader;

import dev.gsm.loader.reload.HotReloadFramework;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.FabricLoaderImpl;

public final class GsmLoaderAdapter implements LanguageAdapter {
    public GsmLoaderAdapter() {
        try {
            GsmBootstrap.run();
        } finally {
            try {
                HotReloadFramework.boot(FabricLoaderImpl.INSTANCE);
            } catch (Throwable failure) {
                LoaderLog.error("hot reload framework failed to boot, mods load normally", failure);
            }
            try {
                LiveUpdates.start(FabricLoaderImpl.INSTANCE);
            } catch (Throwable failure) {
                LoaderLog.error("live gsm updates failed to start", failure);
            }
        }
    }

    @Override
    public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
        throw new LanguageAdapterException("gsm-loader adapter is for preboot only");
    }
}
