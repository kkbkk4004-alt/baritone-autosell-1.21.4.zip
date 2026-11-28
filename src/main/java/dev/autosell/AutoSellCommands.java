package dev.autosell;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/** Client-side "/autosell ..." commands (handled locally, never sent to the server). */
final class AutoSellCommands {
    private AutoSellCommands() {}

    /** Suggests every item (without "minecraft:") that matches what has been typed so far. */
    private static final SuggestionProvider<FabricClientCommandSource> ALL_ITEMS = (ctx, builder) -> {
        String rem = builder.getRemainingLowerCase();
        for (ResourceLocation id : BuiltInRegistries.ITEM.keySet()) {
            suggestIfMatches(builder, rem, shortId(id.toString()));
        }
        return builder.buildFuture();
    };

    /** Suggests only items that are currently selected. */
    private static final SuggestionProvider<FabricClientCommandSource> SELECTED_ITEMS = (ctx, builder) -> {
        String rem = builder.getRemainingLowerCase();
        for (String id : AutoSellConfig.get().items) {
            suggestIfMatches(builder, rem, shortId(id));
        }
        return builder.buildFuture();
    };

    private static void suggestIfMatches(SuggestionsBuilder builder, String remaining, String candidate) {
        if (candidate.startsWith(remaining)) builder.suggest(candidate);
    }

    private static String shortId(String id) {
        return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
    }

    static void register(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(literal("autosell")
                .executes(ctx -> status(ctx.getSource()))

                .then(literal("add").then(argument("item", StringArgumentType.greedyString())
                        .suggests(ALL_ITEMS)
                        .executes(ctx -> add(ctx.getSource(), StringArgumentType.getString(ctx, "item")))))

                .then(literal("addheld").executes(ctx -> addHeld(ctx.getSource())))

                .then(literal("remove").then(argument("item", StringArgumentType.greedyString())
                        .suggests(SELECTED_ITEMS)
                        .executes(ctx -> remove(ctx.getSource(), StringArgumentType.getString(ctx, "item")))))

                .then(literal("list").executes(ctx -> list(ctx.getSource())))

                .then(literal("clear").executes(ctx -> {
                    AutoSellConfig.get().items.clear();
                    AutoSellConfig.save();
                    return msg(ctx.getSource(), "Selection cleared.");
                }))

                .then(literal("now").executes(ctx -> {
                    SellManager.requestNow();
                    return msg(ctx.getSource(), "Selling now...");
                }))

                .then(literal("stop").executes(ctx -> {
                    SellManager.stop();
                    return Command.SINGLE_SUCCESS;
                }))

                .then(literal("toggle").executes(ctx -> {
                    AutoSellConfig c = AutoSellConfig.get();
                    c.enabled = !c.enabled;
                    AutoSellConfig.save();
                    return msg(ctx.getSource(), "Automatic selling is now " + (c.enabled ? "ON" : "OFF") + ".");
                }))

                .then(literal("command").then(argument("template", StringArgumentType.greedyString())
                        .executes(ctx -> {
                            AutoSellConfig c = AutoSellConfig.get();
                            c.sellCommand = StringArgumentType.getString(ctx, "template");
                            AutoSellConfig.save();
                            return msg(ctx.getSource(), "Sell command: /" + c.sellCommand.replaceFirst("^/", ""));
                        })))

                .then(literal("hotbar").then(argument("slot", IntegerArgumentType.integer(1, 9))
                        .executes(ctx -> {
                            AutoSellConfig.get().hotbarSlot = IntegerArgumentType.getInteger(ctx, "slot");
                            AutoSellConfig.save();
                            return msg(ctx.getSource(), "Selling hotbar slot: " + AutoSellConfig.get().hotbarSlot);
                        })))

                .then(literal("delay").then(argument("ticks", IntegerArgumentType.integer(4, 200))
                        .executes(ctx -> {
                            AutoSellConfig.get().delayTicks = IntegerArgumentType.getInteger(ctx, "ticks");
                            AutoSellConfig.save();
                            return msg(ctx.getSource(), "Delay between actions: "
                                    + AutoSellConfig.get().delayTicks + " ticks.");
                        })))

                .then(literal("cooldown").then(argument("seconds", IntegerArgumentType.integer(1, 600))
                        .executes(ctx -> {
                            AutoSellConfig.get().cooldownTicks = IntegerArgumentType.getInteger(ctx, "seconds") * 20;
                            AutoSellConfig.save();
                            return msg(ctx.getSource(), "Cooldown between passes: "
                                    + IntegerArgumentType.getInteger(ctx, "seconds") + "s.");
                        })))

                .then(literal("pausebaritone").then(argument("value", BoolArgumentType.bool())
                        .executes(ctx -> {
                            AutoSellConfig.get().pauseBaritone = BoolArgumentType.getBool(ctx, "value");
                            AutoSellConfig.save();
                            return msg(ctx.getSource(), "Pause Baritone while selling: "
                                    + AutoSellConfig.get().pauseBaritone);
                        })))

                .then(literal("held").then(argument("value", BoolArgumentType.bool())
                        .executes(ctx -> {
                            AutoSellConfig.get().useHeldItem = BoolArgumentType.getBool(ctx, "value");
                            AutoSellConfig.save();
                            return msg(ctx.getSource(), "Move stack to hotbar before selling: "
                                    + AutoSellConfig.get().useHeldItem);
                        })))

                .then(literal("mode")
                        .then(literal("command").executes(ctx -> setMode(ctx.getSource(), false)))
                        .then(literal("gui").executes(ctx -> setMode(ctx.getSource(), true))))

                .then(literal("steps")
                        .executes(ctx -> listSteps(ctx.getSource()))
                        .then(literal("list").executes(ctx -> listSteps(ctx.getSource())))
                        .then(literal("clear").executes(ctx -> {
                            AutoSellConfig.get().guiSteps.clear();
                            AutoSellConfig.save();
                            return msg(ctx.getSource(), "All click steps removed.");
                        }))
                        .then(literal("add").then(argument("click", StringArgumentType.word())
                                .suggests(CLICK_TYPES)
                                .then(argument("target", StringArgumentType.greedyString())
                                        .suggests(ALL_ITEMS)
                                        .executes(ctx -> addStep(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "click"),
                                                StringArgumentType.getString(ctx, "target"))))))
                        .then(literal("remove").then(argument("number", IntegerArgumentType.integer(1, 50))
                                .executes(ctx -> removeStep(ctx.getSource(),
                                        IntegerArgumentType.getInteger(ctx, "number")))))
                        .then(literal("repeat").then(argument("value", BoolArgumentType.bool())
                                .executes(ctx -> {
                                    AutoSellConfig.get().guiRepeatLastClick = BoolArgumentType.getBool(ctx, "value");
                                    AutoSellConfig.save();
                                    return msg(ctx.getSource(), "Repeat the last click until the item is gone: "
                                            + AutoSellConfig.get().guiRepeatLastClick);
                                }))))
        );
    }

    // ------------------------------------------------------------------ GUI-mode handlers

    private static final SuggestionProvider<FabricClientCommandSource> CLICK_TYPES = (ctx, builder) -> {
        String rem = builder.getRemainingLowerCase();
        for (String s : new String[] {"left", "right", "shift"}) {
            suggestIfMatches(builder, rem, s);
        }
        return builder.buildFuture();
    };

    private static int setMode(FabricClientCommandSource src, boolean gui) {
        AutoSellConfig c = AutoSellConfig.get();
        c.guiMode = gui;
        AutoSellConfig.save();
        if (!gui) return msg(src, "Mode: command. /" + c.sellCommand.replaceFirst("^/", "") + " sells directly.");
        msg(src, "Mode: GUI. /" + c.sellCommand.replaceFirst("^/", "") + " opens the shop, then the click steps run.");
        if (c.guiSteps.isEmpty()) msg(src, "Now add the clicks, e.g. /autosell steps add left red_dye");
        return Command.SINGLE_SUCCESS;
    }

    private static int addStep(FabricClientCommandSource src, String click, String target) {
        String kind = click.toLowerCase(java.util.Locale.ROOT);
        if (!kind.equals("left") && !kind.equals("right") && !kind.equals("shift")) {
            return err(src, "Click must be left, right or shift (not \"" + click + "\").");
        }
        String t = target.trim();
        String lower = t.toLowerCase(java.util.Locale.ROOT);
        boolean special = lower.equals("{item}") || lower.startsWith("name:") || lower.startsWith("slot:");
        if (!special) {
            String id = AutoSellConfig.normalize(t);
            if (id == null) return err(src, "Unknown item: " + t + " (or use {item}, name:text, slot:N)");
            t = shortId(id);
        }
        AutoSellConfig.Step s = new AutoSellConfig.Step();
        s.click = kind;
        s.target = t;
        AutoSellConfig c = AutoSellConfig.get();
        c.guiSteps.add(s);
        AutoSellConfig.save();
        return msg(src, "Step " + c.guiSteps.size() + ": " + kind + "-click " + t);
    }

    private static int removeStep(FabricClientCommandSource src, int number) {
        AutoSellConfig c = AutoSellConfig.get();
        if (number > c.guiSteps.size()) return err(src, "There is no step " + number + ".");
        c.guiSteps.remove(number - 1);
        AutoSellConfig.save();
        return msg(src, "Removed step " + number + ".");
    }

    private static int listSteps(FabricClientCommandSource src) {
        AutoSellConfig c = AutoSellConfig.get();
        if (c.guiSteps.isEmpty()) {
            return msg(src, "No click steps yet. Example: /autosell steps add left red_dye");
        }
        msg(src, "Click steps (the last one sells):");
        int i = 1;
        for (AutoSellConfig.Step s : c.guiSteps) {
            msg(src, "  " + i++ + ". " + s.click + "-click " + s.target);
        }
        return Command.SINGLE_SUCCESS;
    }

    // ------------------------------------------------------------------ handlers

    private static int add(FabricClientCommandSource src, String input) {
        String id = AutoSellConfig.normalize(input);
        if (id == null) return err(src, "Unknown item: " + input);
        AutoSellConfig c = AutoSellConfig.get();
        if (c.items.contains(id)) return msg(src, id + " is already selected.");
        c.items.add(id);
        AutoSellConfig.save();
        return msg(src, "Added " + id + " (" + c.items.size() + " selected).");
    }

    private static int addHeld(FabricClientCommandSource src) {
        ItemStack held = src.getPlayer().getMainHandItem();
        if (held.isEmpty()) return err(src, "You're not holding anything.");
        return add(src, SellManager.idOf(held));
    }

    private static int remove(FabricClientCommandSource src, String input) {
        String id = AutoSellConfig.normalize(input);
        AutoSellConfig c = AutoSellConfig.get();
        if (id == null || !c.items.remove(id)) return err(src, input + " is not in the selection.");
        AutoSellConfig.save();
        return msg(src, "Removed " + id + ".");
    }

    private static int list(FabricClientCommandSource src) {
        AutoSellConfig c = AutoSellConfig.get();
        if (c.items.isEmpty()) return msg(src, "Nothing selected. Use /autosell add <item> or hold something and use /autosell addheld.");
        return msg(src, "Selected (" + c.items.size() + "): " + String.join(", ", c.items.stream().map(AutoSellCommands::shortId).toList()));
    }

    private static int status(FabricClientCommandSource src) {
        AutoSellConfig c = AutoSellConfig.get();
        msg(src, "Auto-sell: " + (c.enabled ? "ON" : "OFF") + (SellManager.isRunning() ? " (selling right now)" : ""));
        if (c.guiMode) {
            msg(src, "Mode: GUI   opens shop with: /" + c.sellCommand.replaceFirst("^/", "")
                    + "   click steps: " + c.guiSteps.size() + "   repeat last click: " + c.guiRepeatLastClick);
        } else {
            msg(src, "Mode: command   sells with: /" + c.sellCommand.replaceFirst("^/", "")
                    + "   held-item mode: " + c.useHeldItem + "   hotbar slot: " + c.hotbarSlot);
        }
        msg(src, "Trigger: inventory completely full (free slots now: " + SellManager.freeSlots(src.getPlayer())
                + ")   delay: " + c.delayTicks + "t   cooldown: " + (c.cooldownTicks / 20) + "s");
        msg(src, "Baritone: " + (SellManager.BARITONE_PRESENT ? "found" : "not found")
                + (c.pauseBaritone ? ", paused while selling" : ", not paused"));
        msg(src, "Selected items: " + c.items.size() + " (use /autosell list)");
        return Command.SINGLE_SUCCESS;
    }

    private static int msg(FabricClientCommandSource src, String text) {
        src.sendFeedback(Component.literal("[AutoSell] " + text));
        return Command.SINGLE_SUCCESS;
    }

    private static int err(FabricClientCommandSource src, String text) {
        src.sendError(Component.literal("[AutoSell] " + text));
        return 0;
    }
}
