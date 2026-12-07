package dev.gsm.loader.reload;

import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.LanguageAdapterException;
import net.fabricmc.loader.api.ModContainer;

public final class HotReloadAdapter implements LanguageAdapter {
    @Override
    public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
        ReloadableMod reloadable = HotReloadFramework.MODS.get(mod.getMetadata().getId());
        if (reloadable == null) throw new LanguageAdapterException(mod.getMetadata().getId() + " is not a hot reload mod");
        try {
            return reloadable.createEntrypoint(value, type);
        } catch (Exception | LinkageError e) {
            throw new LanguageAdapterException("could not create entrypoint " + value + " for " + mod.getMetadata().getId(), e);
        }
    }
}
