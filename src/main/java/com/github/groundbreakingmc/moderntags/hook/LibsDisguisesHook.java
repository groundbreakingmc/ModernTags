package com.github.groundbreakingmc.moderntags.hook;

import me.libraryaddict.disguise.DisguiseAPI;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

/**
 * The questions ModernTags asks LibsDisguises. Create it only while LibsDisguises is enabled:
 * this class links against its API.
 *
 * <p>LibsDisguises cancels the native spawn of a disguised player and sends the disguise past
 * PacketEvents' listeners, under the player's entity ID. These calls run on EventLoops, as
 * LibsDisguises' own packet listeners do.
 */
public final class LibsDisguisesHook {

    /**
     * Returns whether the viewer sees the owner disguised.
     *
     * @param viewer the player who receives the owner's packets
     * @param owner  the player whose tag would be shown
     * @return true when LibsDisguises shows the viewer a disguise in the owner's place
     */
    public boolean seesDisguise(@NotNull Player viewer, @NotNull Player owner) {
        return DisguiseAPI.isDisguised(viewer, owner);
    }
}
