package dev.autosell;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;

/**
 * The ONLY class that touches Baritone's API. It is never loaded unless Baritone is present
 * (see SellManager.BARITONE_PRESENT), so the addon still works without Baritone installed.
 */
final class BaritoneBridge {
    private BaritoneBridge() {}

    /**
     * Pauses Baritone if it is currently doing something.
     *
     * @return true if we paused it (and therefore must resume it afterwards)
     */
    static boolean pauseIfActive() {
        try {
            IBaritone b = BaritoneAPI.getProvider().getPrimaryBaritone();
            boolean busy = b.getMineProcess().isActive()
                    || b.getFarmProcess().isActive()
                    || b.getBuilderProcess().isActive()
                    || b.getExploreProcess().isActive()
                    || b.getFollowProcess().isActive()
                    || b.getGetToBlockProcess().isActive()
                    || b.getCustomGoalProcess().isActive();
            if (!busy) return false;
            b.getCommandManager().execute("pause");
            return true;
        } catch (Throwable t) {
            AutoSellMod.LOG.warn("Could not pause Baritone", t);
            return false;
        }
    }

    static void resume() {
        try {
            BaritoneAPI.getProvider().getPrimaryBaritone().getCommandManager().execute("resume");
        } catch (Throwable t) {
            AutoSellMod.LOG.warn("Could not resume Baritone", t);
        }
    }
}
