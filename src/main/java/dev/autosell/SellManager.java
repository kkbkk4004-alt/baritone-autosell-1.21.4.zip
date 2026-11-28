package dev.autosell;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;

import java.util.HashSet;
import java.util.Set;

/**
 * The selling state machine. One "pass" looks like this:
 *
 *   IDLE -> (inventory completely full, or /autosell now) -> pause Baritone
 *        -> PREPARE: judge the previous sale, find the next selected stack, move it to the sell hotbar slot
 *        -> SEND:    send the sell command
 *        -> PREPARE ... until no selected stack is left -> resume Baritone -> IDLE (cooldown)
 *
 * Safety rules:
 *  - nothing happens while any GUI/chat screen is open
 *  - the command is only sent if the held item is still the one we picked
 *  - an item the server refuses to buy (stack unchanged after the command) is skipped for the rest of the pass
 *  - after 3 passes in a row that sold nothing, auto-selling switches itself off
 */
public final class SellManager {
    public static final boolean BARITONE_PRESENT = detectBaritone();

    private static final int MAX_COMMANDS_PER_PASS = 60;
    private static final int MAX_FAILED_PASSES = 3;

    private enum Phase { IDLE, PREPARE, SEND }

    private static Phase phase = Phase.IDLE;
    private static int wait;
    private static int cooldown;
    private static boolean manualRequested;
    private static boolean baritonePausedByUs;
    private static int noProgressPasses;

    // per-pass state
    private static int originalSlot = -1;
    private static int hotbarIdx;
    private static int swappedFrom = -1;   // main-inventory slot we swapped into the hotbar, or -1
    private static int lastSlot = -1;      // slot currently holding the stack we just tried to sell
    private static String lastItem = "";
    private static int lastCount;
    private static int sent;
    private static int sold;
    private static final Set<String> failedItems = new HashSet<>();

    private SellManager() {}

    // ------------------------------------------------------------------ public API

    public static boolean isRunning() {
        return phase != Phase.IDLE;
    }

    /** Called by "/autosell now". */
    public static void requestNow() {
        manualRequested = true;
        noProgressPasses = 0;
    }

    /** Called by "/autosell stop". */
    public static void stop() {
        manualRequested = false;
        Minecraft mc = Minecraft.getInstance();
        if (phase != Phase.IDLE && mc.player != null) {
            cleanup(mc, mc.player);
            info(mc, "Stopped.");
        }
    }

    /** Called on disconnect / when the world goes away. */
    public static void reset() {
        phase = Phase.IDLE;
        manualRequested = false;
        baritonePausedByUs = false; // Baritone is gone with the world anyway
        swappedFrom = -1;
        lastSlot = -1;
        cooldown = 0;
        noProgressPasses = 0;
    }

    public static int freeSlots(LocalPlayer player) {
        Inventory inv = player.getInventory();
        int free = 0;
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) free++;
        }
        return free;
    }

    // ------------------------------------------------------------------ tick

    public static void tick(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) {
            reset();
            return;
        }
        if (mc.screen != null) return; // never act while a GUI or chat is open

        AutoSellConfig cfg = AutoSellConfig.get();

        switch (phase) {
            case IDLE -> idle(mc, player, cfg);
            case PREPARE -> prepare(mc, player, cfg);
            case SEND -> send(mc, player, cfg);
        }
    }

    private static void idle(Minecraft mc, LocalPlayer player, AutoSellConfig cfg) {
        if (cooldown > 0) cooldown--;

        // Only when the inventory is completely full (no empty slot among the 36 main+hotbar slots).
        boolean auto = cfg.enabled && cooldown <= 0 && !cfg.items.isEmpty()
                && freeSlots(player) == 0;
        if (!manualRequested && !auto) return;

        boolean manual = manualRequested;
        manualRequested = false;

        if (findNext(player.getInventory(), cfg) < 0) {
            if (manual) info(mc, "Nothing to sell - add items with /autosell add <item>.");
            cooldown = 40; // don't re-scan every tick while the inventory is full of unselected items
            return;
        }

        // start a pass
        failedItems.clear();
        sent = 0;
        sold = 0;
        lastSlot = -1;
        swappedFrom = -1;
        originalSlot = player.getInventory().selected; // 1.21.4: public field
        hotbarIdx = Math.max(1, Math.min(9, cfg.hotbarSlot)) - 1;
        if (cfg.pauseBaritone && BARITONE_PRESENT) {
            baritonePausedByUs = BaritoneBridge.pauseIfActive();
        }
        phase = Phase.PREPARE;
        wait = 3; // let the player settle for a moment
    }

    private static void prepare(Minecraft mc, LocalPlayer player, AutoSellConfig cfg) {
        if (--wait > 0) return;
        Inventory inv = player.getInventory();

        // 1) Judge the previous command, then undo the hotbar swap.
        if (lastSlot >= 0) {
            ItemStack now = inv.getItem(lastSlot);
            boolean gone = now.isEmpty() || !idOf(now).equals(lastItem) || now.getCount() < lastCount;
            if (gone) {
                sold++;
            } else {
                failedItems.add(lastItem); // server did not buy it - don't loop on it
            }
            lastSlot = -1;
            if (swappedFrom >= 0) {
                swap(mc, player, swappedFrom, hotbarIdx);
                swappedFrom = -1;
            }
        }

        // 2) Next stack to sell.
        int idx = findNext(inv, cfg);
        if (idx < 0 || sent >= MAX_COMMANDS_PER_PASS) {
            finish(mc, player, cfg);
            return;
        }

        ItemStack stack = inv.getItem(idx);
        lastItem = idOf(stack);
        lastCount = stack.getCount();
        int slot = idx;
        if (cfg.useHeldItem) {
            if (idx >= 9) {
                swap(mc, player, idx, hotbarIdx);
                swappedFrom = idx;
                slot = hotbarIdx;
            }
            selectHotbar(player, slot);
        }
        lastSlot = slot;
        phase = Phase.SEND;
        wait = cfg.delayTicks;
    }

    private static void send(Minecraft mc, LocalPlayer player, AutoSellConfig cfg) {
        if (--wait > 0) return;

        // Safety: make sure the command will act on the stack we chose.
        if (cfg.useHeldItem) {
            ItemStack held = player.getMainHandItem();
            if (held.isEmpty() || !idOf(held).equals(lastItem)) {
                info(mc, "Held item changed - aborting this pass.");
                cleanup(mc, player);
                return;
            }
        }

        player.connection.sendCommand(format(cfg.sellCommand, lastItem, lastCount));
        sent++;
        phase = Phase.PREPARE;
        wait = cfg.delayTicks; // give the server time to answer before we judge the result
    }

    // ------------------------------------------------------------------ pass end

    private static void finish(Minecraft mc, LocalPlayer player, AutoSellConfig cfg) {
        int soldNow = sold;
        int sentNow = sent;
        cleanup(mc, player);

        if (sentNow > 0 && soldNow == 0) {
            noProgressPasses++;
            if (noProgressPasses >= MAX_FAILED_PASSES) {
                cfg.enabled = false;
                AutoSellConfig.save();
                info(mc, "Selling didn't seem to work " + MAX_FAILED_PASSES
                        + " times in a row, so auto-sell was turned off. Check the command with"
                        + " /autosell status, then /autosell toggle.");
            }
        } else if (soldNow > 0) {
            noProgressPasses = 0;
            player.displayClientMessage(
                    Component.literal("[AutoSell] Sold " + soldNow + " stack(s)").withStyle(ChatFormatting.GREEN),
                    true);
        }
    }

    /** Restores hotbar/selection, resumes Baritone and returns to IDLE. Safe to call from anywhere. */
    private static void cleanup(Minecraft mc, LocalPlayer player) {
        if (swappedFrom >= 0) {
            swap(mc, player, swappedFrom, hotbarIdx);
            swappedFrom = -1;
        }
        lastSlot = -1;
        if (originalSlot >= 0) {
            selectHotbar(player, originalSlot);
            originalSlot = -1;
        }
        if (baritonePausedByUs) {
            BaritoneBridge.resume();
            baritonePausedByUs = false;
        }
        cooldown = AutoSellConfig.get().cooldownTicks;
        phase = Phase.IDLE;
    }

    // ------------------------------------------------------------------ helpers

    /** Inventory index (0-8 hotbar, 9-35 main) of the next stack to sell, or -1. Main inventory first. */
    private static int findNext(Inventory inv, AutoSellConfig cfg) {
        if (cfg.items.isEmpty()) return -1;
        for (int i = 9; i < 36; i++) {
            if (sellable(inv.getItem(i), cfg)) return i;
        }
        for (int i = 0; i < 9; i++) {
            if (sellable(inv.getItem(i), cfg)) return i;
        }
        return -1;
    }

    private static boolean sellable(ItemStack stack, AutoSellConfig cfg) {
        if (stack.isEmpty()) return false;
        String id = idOf(stack);
        return cfg.items.contains(id) && !failedItems.contains(id);
    }

    static String idOf(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    private static String format(String template, String id, int count) {
        String cmd = template.trim();
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        String path = id.substring(id.indexOf(':') + 1);
        return cmd.replace("{item}", path).replace("{id}", id).replace("{count}", Integer.toString(count));
    }

    /** Swaps inventory slot {@code invIdx} with hotbar slot {@code hotbar} (0-8) like pressing the number key. */
    private static void swap(Minecraft mc, LocalPlayer player, int invIdx, int hotbar) {
        int menuSlot = invIdx < 9 ? 36 + invIdx : invIdx; // player inventory menu layout
        mc.gameMode.handleInventoryMouseClick(
                player.inventoryMenu.containerId, menuSlot, hotbar, ClickType.SWAP, player);
    }

    private static void selectHotbar(LocalPlayer player, int slot) {
        player.getInventory().selected = slot; // 1.21.4: public field
        player.connection.send(new ServerboundSetCarriedItemPacket(slot));
    }

    static void info(Minecraft mc, String text) {
        if (mc.player == null) return;
        mc.player.displayClientMessage(
                Component.literal("[AutoSell] ").withStyle(ChatFormatting.GOLD)
                        .append(Component.literal(text).withStyle(ChatFormatting.WHITE)),
                false);
    }

    private static boolean detectBaritone() {
        try {
            Class.forName("baritone.api.BaritoneAPI", false, SellManager.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
