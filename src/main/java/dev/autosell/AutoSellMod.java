package dev.autosell;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AutoSellMod implements ClientModInitializer {
    public static final String ID = "baritone_autosell";
    public static final Logger LOG = LoggerFactory.getLogger("AutoSell");

    @Override
    public void onInitializeClient() {
        AutoSellConfig.load();

        ClientTickEvents.END_CLIENT_TICK.register(SellManager::tick);
        ClientCommandRegistrationCallback.EVENT.register(
                (dispatcher, registryAccess) -> AutoSellCommands.register(dispatcher));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> SellManager.reset());

        LOG.info("Baritone AutoSell loaded (Baritone integration: {})",
                SellManager.BARITONE_PRESENT ? "yes" : "not found");
    }
}
