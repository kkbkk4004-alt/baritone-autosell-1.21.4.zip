package dev.autosell;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Persistent settings, stored in config/baritone-autosell.json. */
public final class AutoSellConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE =
            FabricLoader.getInstance().getConfigDir().resolve("baritone-autosell.json");
    private static AutoSellConfig instance = new AutoSellConfig();

    /** Master switch for AUTOMATIC selling. "/autosell now" always works. */
    public boolean enabled = true;

    /**
     * The command that sells. Placeholders: {item} (e.g. "diamond"), {id} (e.g. "minecraft:diamond"),
     * {count}. Leading slash is optional. Examples: "sell hand", "sell {item} {count}", "shop sell".
     */
    public String sellCommand = "sell hand";

    /** If true, the stack is moved to a hotbar slot and selected before the command is sent. */
    public boolean useHeldItem = true;

    /** 1-9. Hotbar slot used for selling. Pick one where you do not keep anything important. */
    public int hotbarSlot = 9;

    /** Ticks (20 = 1 second) between actions. Raise this if the server kicks you for command spam. */
    public int delayTicks = 8;

    /** Ticks to wait after a selling pass before another automatic pass may start. */
    public int cooldownTicks = 100;

    /** Pause Baritone while selling, and resume it afterwards. */
    public boolean pauseBaritone = true;

    /** Selected item ids, always stored as "namespace:path". */
    public List<String> items = new ArrayList<>();

    public static AutoSellConfig get() {
        return instance;
    }

    public static void load() {
        if (!Files.exists(FILE)) {
            save();
            return;
        }
        try (Reader r = Files.newBufferedReader(FILE)) {
            AutoSellConfig loaded = GSON.fromJson(r, AutoSellConfig.class);
            if (loaded != null) {
                instance = loaded;
                instance.sanitize();
            }
        } catch (Exception e) {
            AutoSellMod.LOG.error("Could not read config, using defaults", e);
        }
    }

    public static void save() {
        instance.sanitize();
        try {
            Files.createDirectories(FILE.getParent());
            try (Writer w = Files.newBufferedWriter(FILE)) {
                GSON.toJson(instance, w);
            }
        } catch (IOException e) {
            AutoSellMod.LOG.error("Could not save config", e);
        }
    }

    private void sanitize() {
        if (items == null) items = new ArrayList<>();
        if (sellCommand == null || sellCommand.isBlank()) sellCommand = "sell hand";
        hotbarSlot = Math.max(1, Math.min(9, hotbarSlot));
        delayTicks = Math.max(4, delayTicks);
        cooldownTicks = Math.max(20, cooldownTicks);
    }

    /** "diamond" -> "minecraft:diamond"; returns null if no such item exists. */
    public static String normalize(String input) {
        String s = input.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return null;
        if (!s.contains(":")) s = "minecraft:" + s;
        ResourceLocation id = ResourceLocation.tryParse(s);
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return null;
        return id.toString();
    }
}
