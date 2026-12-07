package dev.gsm.loader.reload.weaver;

import org.spongepowered.asm.service.IMixinServiceBootstrap;

public final class WeaverBootstrap implements IMixinServiceBootstrap {
    @Override
    public String getName() {
        return "HotReload";
    }

    @Override
    public String getServiceClassName() {
        return WeaverService.class.getName();
    }

    @Override
    public void bootstrap() {
    }
}
