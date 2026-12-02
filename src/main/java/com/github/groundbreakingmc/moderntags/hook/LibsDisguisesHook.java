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

    /**
     * Returns whether the player sees their own disguise.
     *
     * @param player the disguised player
     * @return true when LibsDisguises shows the player their disguise under {@link #selfDisguiseId}
     */
    public boolean seesSelfDisguise(@NotNull Player player) {
        return DisguiseAPI.isSelfDisguised(player);
    }

    /**
     * Returns the entity ID under which every player sees their own disguise. Call it only
     * after {@link #seesSelfDisguise} confirmed one: LibsDisguises assigns the ID lazily and
     * without synchronization, so the first call must come from LibsDisguises itself.
     *
     * @return the entity ID of the own disguise
     */
    public int selfDisguiseId() {
        return DisguiseAPI.getSelfDisguiseId();
    }
}
