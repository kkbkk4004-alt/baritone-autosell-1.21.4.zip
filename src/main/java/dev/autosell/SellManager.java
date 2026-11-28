package dev.autosell;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The selling state machine. A "pass" starts when the inventory is completely full (or /autosell now),
 * pauses Baritone, sells everything selected, then resumes Baritone. Two ways of selling:
 *
 * COMMAND mode (guiMode = false):
 *   PREPARE: judge the previous sale, find the next selected stack, move it to the sell hotbar slot
 *   SEND:    send the sell command (e.g. "sell hand")
 *
 * GUI mode (guiMode = true), for servers whose shop is a chest window (e.g. /sklep):
 *   GUI_NEXT:   take the next selected item type, send the command that opens the shop
 *   GUI_WAIT:   wait for the shop window
 *   GUI_STEPS:  click the configured steps (e.g. red dye category, then the item)
 *   GUI_REPEAT: keep clicking the last step until the item is gone, then close the window
 *
 * Safety rules:
 *  - in command mode nothing happens while any GUI/chat screen is open
 *  - the command is only sent if the held item is still the one we picked
 *  - an item the server refuses to buy (nothing leaves the inventory) is skipped for the rest of the pass
 *  - after 3 passes in a row that sold nothing, auto-selling switches itself off
 */
public final class SellManager {
    public static final boolean BARITONE_PRESENT = detectBaritone();

    private static final int MAX_COMMANDS_PER_PASS = 60;
    private static final int MAX_FAILED_PASSES = 3;
    private static final int MAX_REPEAT_CLICKS = 64;
    private static final int SHOP_OPEN_TIMEOUT_TICKS = 80;
    private static final int FIND_RETRIES = 10;

    private enum Phase { IDLE, PREPARE, SEND, GUI_NEXT, GUI_WAIT, GUI_STEPS, GUI_REPEAT }

    private static Phase phase = Phase.IDLE;
    private static int wait;
    private static int cooldown;
    private static boolean manualRequested;
    private static boolean baritonePausedByUs;
    private static int noProgressPasses;

    // per-pass state (command mode)
    private static int originalSlot = -1;
    private static int hotbarIdx;
    private static int swappedFrom = -1;   // main-inventory slot we swapped into the hotbar, or -1
    private static int lastSlot = -1;      // slot currently holding the stack we just tried to sell
    private static String lastItem = "";
    private static int lastCount;
    private static int sent;
    private static int sold;
    private static final Set<String> failedItems = new HashSet<>();

    // per-pass state (GUI mode)
    private static final Deque<String> guiQueue = new ArrayDeque<>();
    private static String guiItem = "";
    private static int guiStep;
    private static int guiStartCount;
    private static int guiTimeout;
    private static int guiFindRetries;
    private static int guiRepeats;
    private static int guiLastSeen;
    private static int guiStall;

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
        guiQueue.clear();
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
        // Never act while some other GUI or chat is open - except the shop window we opened ourselves.
        if (mc.screen != null && !isGuiPhase()) return;

        AutoSellConfig cfg = AutoSellConfig.get();

        switch (phase) {
            case IDLE -> idle(mc, player, cfg);
            case PREPARE -> prepare(mc, player, cfg);
            case SEND -> send(mc, player, cfg);
            case GUI_NEXT -> guiNext(mc, player, cfg);
            case GUI_WAIT -> guiWait(mc, player, cfg);
            case GUI_STEPS -> guiSteps(mc, player, cfg);
            case GUI_REPEAT -> guiRepeat(mc, player, cfg);
        }
    }

    private static boolean isGuiPhase() {
        return phase == Phase.GUI_NEXT || phase == Phase.GUI_WAIT
                || phase == Phase.GUI_STEPS || phase == Phase.GUI_REPEAT;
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

        if (cfg.guiMode && cfg.guiSteps.isEmpty()) {
            info(mc, "GUI mode needs at least one click step - use /autosell steps add left <item>."
                    + " (Auto-sell paused.)");
            if (!manual) {
                cfg.enabled = false;
                AutoSellConfig.save();
            }
            return;
        }

        // start a pass
        failedItems.clear();
        sent = 0;
        sold = 0;
        lastSlot = -1;
        swappedFrom = -1;
        originalSlot = cfg.guiMode ? -1 : player.getInventory().selected; // 1.21.4: public field
        hotbarIdx = Math.max(1, Math.min(9, cfg.hotbarSlot)) - 1;
        if (cfg.pauseBaritone && BARITONE_PRESENT) {
            baritonePausedByUs = BaritoneBridge.pauseIfActive();
        }
        wait = 3; // let the player settle for a moment
        if (cfg.guiMode) {
            guiQueue.clear();
            for (String id : cfg.items) {
                if (countOf(player.getInventory(), id) > 0) guiQueue.add(id);
            }
            phase = Phase.GUI_NEXT;
        } else {
            phase = Phase.PREPARE;
        }
    }

    // ------------------------------------------------------------------ command mode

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

    // ------------------------------------------------------------------ GUI mode

    /** Take the next selected item type and open the shop for it. */
    private static void guiNext(Minecraft mc, LocalPlayer player, AutoSellConfig cfg) {
        if (--wait > 0) return;

        String id;
        do {
            id = guiQueue.pollFirst();
        } while (id != null && (failedItems.contains(id) || countOf(player.getInventory(), id) == 0));

        if (id == null || sent >= MAX_COMMANDS_PER_PASS) {
            finish(mc, player, cfg);
            return;
        }

        guiItem = id;
        guiStep = 0;
        guiStartCount = countOf(player.getInventory(), id);
        player.connection.sendCommand(format(cfg.sellCommand, id, guiStartCount));
        sent++;
        phase = Phase.GUI_WAIT;
        guiTimeout = SHOP_OPEN_TIMEOUT_TICKS;
    }

    /** Wait until the shop window shows up. */
    private static void guiWait(Minecraft mc, LocalPlayer player, AutoSellConfig cfg) {
        if (isShopOpen(mc, player)) {
            phase = Phase.GUI_STEPS;
            wait = cfg.delayTicks;
            guiFindRetries = FIND_RETRIES;
            return;
        }
        if (--guiTimeout <= 0) {
            guiFail(mc, player, cfg, "the shop window did not open after /"
                    + cfg.sellCommand.replaceFirst("^/", ""));
        }
    }

    /** Click the configured steps one by one. */
    private static void guiSteps(Minecraft mc, LocalPlayer player, AutoSellConfig cfg) {
        if (--wait > 0) return;

        if (!isShopOpen(mc, player)) {
            guiFail(mc, player, cfg, "the shop window closed unexpectedly");
            return;
        }

        AutoSellConfig.Step step = cfg.guiSteps.get(guiStep);
        int slot = findShopSlot(player.containerMenu, step.target, guiItem);
        if (slot < 0) {
            // The window may still be filling in (or switching to the next page) - try again shortly.
            if (--guiFindRetries > 0) {
                wait = 3;
                return;
            }
            guiFail(mc, player, cfg, "couldn't find \"" + step.target + "\" in the shop window");
            return;
        }

        clickSlot(mc, player, slot, step.click);
        guiFindRetries = FIND_RETRIES;
        wait = cfg.delayTicks;

        if (guiStep >= cfg.guiSteps.size() - 1) {
            phase = Phase.GUI_REPEAT;
            guiRepeats = 0;
            guiStall = 0;
            guiLastSeen = countOf(player.getInventory(), guiItem);
        } else {
            guiStep++;
        }
    }

    /** After the selling click: repeat it while the item keeps disappearing, then close the shop. */
    private static void guiRepeat(Minecraft mc, LocalPlayer player, AutoSellConfig cfg) {
        if (--wait > 0) return;

        int cur = countOf(player.getInventory(), guiItem);
        if (cur == 0 || !cfg.guiRepeatLastClick) {
            guiDone(mc, player, cfg, cur);
            return;
        }

        if (cur >= guiLastSeen) guiStall++; else guiStall = 0;
        if (guiStall >= 2 || guiRepeats >= MAX_REPEAT_CLICKS || !isShopOpen(mc, player)) {
            guiDone(mc, player, cfg, cur);
            return;
        }

        AutoSellConfig.Step last = cfg.guiSteps.get(cfg.guiSteps.size() - 1);
        int slot = findShopSlot(player.containerMenu, last.target, guiItem);
        if (slot < 0) {
            guiDone(mc, player, cfg, cur);
            return;
        }
        clickSlot(mc, player, slot, last.click);
        guiRepeats++;
        guiLastSeen = cur;
        wait = cfg.delayTicks;
    }

    private static void guiDone(Minecraft mc, LocalPlayer player, AutoSellConfig cfg, int countNow) {
        if (countNow < guiStartCount) {
            sold++;
        } else {
            failedItems.add(guiItem); // nothing left the inventory - don't try this item again this pass
        }
        closeShop(mc, player);
        phase = Phase.GUI_NEXT;
        wait = cfg.delayTicks;
    }

    private static void guiFail(Minecraft mc, LocalPlayer player, AutoSellConfig cfg, String reason) {
        info(mc, "Skipped " + shortId(guiItem) + ": " + reason + ".");
        failedItems.add(guiItem);
        closeShop(mc, player);
        phase = Phase.GUI_NEXT;
        wait = cfg.delayTicks;
    }

    private static boolean isShopOpen(Minecraft mc, LocalPlayer player) {
        return mc.screen instanceof AbstractContainerScreen<?> && player.containerMenu != player.inventoryMenu;
    }

    private static void closeShop(Minecraft mc, LocalPlayer player) {
        if (mc.screen instanceof AbstractContainerScreen<?>) {
            player.closeContainer();
        }
    }

    /**
     * Slot number (in the open window) matching {@code rawTarget}, or -1. Only the shop's own slots are
     * considered, never the player's inventory part of the window.
     */
    private static int findShopSlot(AbstractContainerMenu menu, String rawTarget, String currentItem) {
        String target = rawTarget.trim().replace("{item}", currentItem);
        String lower = target.toLowerCase(Locale.ROOT);

        if (lower.startsWith("slot:")) {
            try {
                int n = Integer.parseInt(lower.substring(5).trim());
                return n >= 0 && n < menu.slots.size() ? n : -1;
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        boolean byName = lower.startsWith("name:");
        String needle = byName ? lower.substring(5).trim() : "";
        String wantedId = byName ? null : AutoSellConfig.normalize(target);
        if (!byName && wantedId == null) return -1;

        for (Slot s : menu.slots) {
            if (s.container instanceof Inventory) continue; // the player's own inventory
            ItemStack st = s.getItem();
            if (st.isEmpty()) continue;
            if (byName) {
                if (st.getHoverName().getString().toLowerCase(Locale.ROOT).contains(needle)) return s.index;
            } else if (idOf(st).equals(wantedId)) {
                return s.index;
            }
        }
        return -1;
    }

    private static void clickSlot(Minecraft mc, LocalPlayer player, int slotIndex, String click) {
        int button = 0;
        ClickType type = ClickType.PICKUP;
        if ("right".equals(click)) {
            button = 1;
        } else if ("shift".equals(click)) {
            type = ClickType.QUICK_MOVE;
        }
        mc.gameMode.handleInventoryMouseClick(player.containerMenu.containerId, slotIndex, button, type, player);
    }

    private static int countOf(Inventory inv, String id) {
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && idOf(st).equals(id)) n += st.getCount();
        }
        return n;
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
                        + " times in a row, so auto-sell was turned off. Check the settings with"
                        + " /autosell status, then /autosell toggle.");
            }
        } else if (soldNow > 0) {
            noProgressPasses = 0;
            player.displayClientMessage(
                    Component.literal("[AutoSell] Sold " + soldNow + (cfg.guiMode ? " item type(s)" : " stack(s)"))
                            .withStyle(ChatFormatting.GREEN),
                    true);
        }
    }

    /** Restores hotbar/selection, closes our shop window, resumes Baritone and returns to IDLE. Safe anywhere. */
    private static void cleanup(Minecraft mc, LocalPlayer player) {
        if (isGuiPhase()) {
            closeShop(mc, player);
            guiQueue.clear();
        }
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

    private static String shortId(String id) {
        return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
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
