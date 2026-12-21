package dev.gsm.loader.reload;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;

final class HotReloadCommand {
    private HotReloadCommand() {}

    @SuppressWarnings("unchecked")
    static void register(Object dispatcher) {
        LiteralArgumentBuilder<Object> root = LiteralArgumentBuilder.literal("hotreload");
        root.then(LiteralArgumentBuilder.literal("apply").then(RequiredArgumentBuilder.<Object, String>argument("mod", StringArgumentType.word()).executes(context -> {
            String modId = StringArgumentType.getString(context, "mod");
            HotReload.Offer offer = HotReload.offer(modId);
            if (offer == null) {
                ClientBridge.chat("no update for " + modId + " is waiting");
                return 0;
            }
            ClientBridge.chat(offer.brand(), List.of(HotReload.ChatPart.text("updating " + modId + " to " + offer.version() + "...")));
            HotReload.requestOffer(modId);
            return 1;
        })));
        root.then(LiteralArgumentBuilder.literal("check").executes(context -> {
            if (!HotReload.runUpdateCheck()) {
                ClientBridge.chat("no update checker is running");
                return 0;
            }
            ClientBridge.chat("checking for updates...");
            return 1;
        }));
        root.then(LiteralArgumentBuilder.literal("status").executes(context -> {
            for (String line : HotReload.status()) {
                ReloadLog.info("%s", line);
                ClientBridge.chat(line);
            }
            return 1;
        }));
        if (FabricLoader.getInstance().isDevelopmentEnvironment()) {
            root.executes(context -> {
                for (String modId : HotReload.reloadableMods()) reload(modId);
                return 1;
            });
            root.then(RequiredArgumentBuilder.<Object, String>argument("mod", StringArgumentType.word()).executes(context -> {
                String modId = StringArgumentType.getString(context, "mod");
                if (!HotReload.isReloadable(modId)) {
                    ClientBridge.chat(modId + " is not hot reloadable");
                    return 0;
                }
                reload(modId);
                return 1;
            }));
        }
        ((CommandDispatcher<Object>) dispatcher).register(root);
    }

    private static void reload(String modId) {
        ClientBridge.chat("reloading " + modId + "...");
        HotReload.request(modId);
    }
}
