# Baritone AutoSell

A client-side Fabric addon for [Baritone](https://github.com/cabaletta/baritone). You pick which items
count as "sellable"; **when your inventory is completely full**, the addon pauses Baritone, sells those items
with your server's sell command, then resumes Baritone. Typical use: leave Baritone mining and never come
back to a full inventory.

**Targets:** Minecraft 1.21.4, Fabric, Baritone 1.13.1, Java 21.
Baritone is optional at runtime - without it the addon still sells, it just has nothing to pause.

> Note: the source has not been compiled yet (it was written without access to Minecraft's jars).
> If the build complains about a method name, the likeliest spots are listed under "If it doesn't compile".

## Build

1. Download `baritone-api-fabric-1.13.1.jar` from <https://github.com/cabaletta/baritone/releases/tag/v1.13.1>
   and put it in `libs/`.
2. Generate the Gradle wrapper once: `gradle wrapper --gradle-version 9.4.0` (or just import the folder
   into IntelliJ IDEA, which sets Gradle up for you).
3. `./gradlew build` - the mod jar is `build/libs/baritone-autosell-1.0.0.jar`.

## Install

Put these in your `mods` folder: Fabric API (0.119.4+1.21.4), Baritone (`baritone-standalone-fabric-1.13.1.jar`,
or a client that bundles it), and `baritone-autosell-1.0.0.jar`.

## Use

Everything is a client-side command, typed in chat (never sent to the server):

| Command | What it does |
|---|---|
| `/autosell add <item>` | Add an item (tab-completes), e.g. `/autosell add cobblestone` |
| `/autosell addheld` | Add the item in your hand |
| `/autosell remove <item>` / `clear` / `list` | Manage the selection |
| `/autosell toggle` | Turn automatic selling on/off |
| `/autosell now` / `stop` | Sell right now (manual override, works even if the inventory isn't full) / abort a running pass |
| `/autosell command <template>` | The sell command. Default `sell hand`. Placeholders: `{item}` `{id}` `{count}`, e.g. `sell {item} {count}` |
| `/autosell hotbar <1-9>` | Hotbar slot used for selling (default 9 - keep it free of important items) |
| `/autosell delay <ticks>` | Pause between actions (default 8 = 0.4 s). Raise it if the server kicks you for spam |
| `/autosell cooldown <seconds>` | Minimum gap between automatic passes (default 5) |
| `/autosell pausebaritone <true/false>` | Pause Baritone while selling (default true) |
| `/autosell held <true/false>` | Move the stack to the hotbar first. Turn off if your sell command doesn't use the held item |
| `/autosell mode <command/gui>` | `command` = the command sells directly. `gui` = the command opens a shop window and the click steps run (see below) |
| `/autosell steps add <left/right/shift> <target>` | Add a click for GUI mode. Target = item (`red_dye`), `{item}` (the item being sold), `name:text` or `slot:N` |
| `/autosell steps` / `remove <n>` / `clear` / `repeat <true/false>` | Show / remove / clear the steps; repeat the last click until the item is gone (default true) |
| `/autosell` | Show status |

## GUI shops (e.g. `/sklep` > red dye > quartz)

Some servers sell through a chest-style shop window instead of a command. Example setup for a shop where you
type `/sklep`, click the red dye (category) and then click quartz:

```
/autosell mode gui
/autosell command sklep
/autosell steps clear
/autosell steps add left red_dye
/autosell steps add left {item}
/autosell add quartz
```

On a pass, for each selected item type the addon: sends `/sklep` > waits for the window > left-clicks the red dye
> left-clicks the slot showing the item being sold (`{item}`, here quartz) > repeats that last click until the
item is gone from your inventory > closes the window. The last step is the one that sells.

Tips: if the shop's category icon has a custom name instead of showing the real item, use
`/autosell steps add left name:barwnik` (matches part of the item's displayed name, ignoring case). If a click
needs shift or right-click, use `shift` / `right`. Use `slot:N` as a last resort (slots count from 0, top-left).
If something doesn't click, run `/autosell steps` to check, and raise `/autosell delay` for slow servers.

Settings are saved in `config/baritone-autosell.json`.

## How a pass works

1. **Every one of the 36 inventory + hotbar slots is occupied** (armor and offhand don't count), at least one
   selected item is in there, and no GUI is open. (Or you ran `/autosell now`.)
2. If Baritone is busy (mining, farming, building, pathing...), it is paused.
3. For each selected stack: swap it into the sell hotbar slot, select it, send the sell command, wait, check
   it actually left your inventory, swap your hotbar item back. The pass sells *all* selected stacks, not
   just enough to free one slot.
4. Restore your original hotbar selection and resume Baritone.

Safeguards: nothing happens while a screen/chat is open; the command is only sent if the held item is still
the one picked; stacks the server refuses to buy are skipped for the rest of the pass; after 3 passes in a
row that sell nothing, automatic selling switches itself off.

"Full" means no empty slot. If every slot is taken but some stacks aren't at max size, it still counts as full.

## Limits

- It uses a **chat command** (`/sell hand` style). Selling through a shop GUI is not supported.
- If you had manually paused Baritone and a pass starts, it will be resumed at the end of the pass.
- Servers often rate-limit commands or ban automation - check the rules before leaving this running.

## If it doesn't compile

- `Inventory#selected` is a public field in 1.21.4 (newer versions use `getSelectedSlot()`/`setSelectedSlot()`)
- `MultiPlayerGameMode#handleInventoryMouseClick(...)` and `ClientPacketListener#sendCommand(String)`
- Baritone: `IBaritone#getCommandManager().execute("pause")` and the `get*Process().isActive()` calls in `BaritoneBridge`
