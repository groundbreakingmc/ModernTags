package com.github.groundbreakingmc.moderntags.hook;

import org.bukkit.Bukkit;
import org.jetbrains.annotations.NotNull;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Asks the TAB plugin to send its teams again.
 *
 * <p>TAB sends a player's team once, when the player joins. A copy of ModernTags loaded while
 * players are online has not seen those packets, so its teams cannot carry TAB's team names, by
 * which the client sorts the tab list. Pausing and resuming TAB's team handling for a player makes
 * TAB remove the team and create it again, and the new packets pass through ModernTags.
 *
 * <p>The TAB API is called through reflection: its Maven repository is not reachable, and these
 * methods have been stable since TAB 3.
 */
public final class TabHook {

    private TabHook() {
    }

    /**
     * Makes TAB send the team of every online player again. Does nothing without TAB or when its
     * team feature is off. Server thread.
     *
     * @param logger where a failure of the TAB API is reported
     */
    public static void resendTeams(@NotNull Logger logger) {
        if (!Bukkit.getPluginManager().isPluginEnabled("TAB")) return;
        try {
            final var apiClass = Class.forName("me.neznamy.tab.api.TabAPI");
            final var playerClass = Class.forName("me.neznamy.tab.api.TabPlayer");
            final var api = apiClass.getMethod("getInstance").invoke(null);
            final var nameTags = apiClass.getMethod("getNameTagManager").invoke(api);
            // Null when the scoreboard-teams feature is disabled: TAB then sends no teams.
            if (nameTags == null) return;
            final var managerClass = Class.forName("me.neznamy.tab.api.nametag.NameTagManager");
            final var paused = managerClass.getMethod("hasTeamHandlingPaused", playerClass);
            final var pause = managerClass.getMethod("pauseTeamHandling", playerClass);
            final var resume = managerClass.getMethod("resumeTeamHandling", playerClass);
            for (final var player : (Object[]) apiClass.getMethod("getOnlinePlayers").invoke(api)) {
                // Another plugin paused it and owns the team meanwhile.
                if ((boolean) paused.invoke(nameTags, player)) continue;
                pause.invoke(nameTags, player);
                resume.invoke(nameTags, player);
            }
        } catch (ReflectiveOperationException | RuntimeException failure) {
            logger.log(Level.WARNING, "Could not ask TAB to send its teams again; the tab list order "
                    + "is restored by /tab reload or when players rejoin", failure);
        }
    }
}
