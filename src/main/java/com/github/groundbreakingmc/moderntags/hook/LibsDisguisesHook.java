package com.github.groundbreakingmc.moderntags.hook;

import me.libraryaddict.disguise.DisguiseAPI;
import me.libraryaddict.disguise.disguisetypes.PlayerDisguise;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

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
     * Returns the player a disguise makes its wearer look like, or null when the viewer sees no
     * player disguise on the owner.
     *
     * @param viewer the player who receives the owner's packets; the owner for the own disguise
     * @param owner  the disguised player
     * @return the disguise's name without colors
     */
    public @Nullable PlayerLook playerLook(@NotNull Player viewer, @NotNull Player owner) {
        final var disguise = viewer == owner ? DisguiseAPI.getDisguise(owner) : DisguiseAPI.getDisguise(viewer, owner);
        if (!(disguise instanceof PlayerDisguise player)) return null;
        return new PlayerLook(ChatColor.stripColor(player.getName()));
    }

    /**
     * The look of a player disguise.
     *
     * @param name the disguise's name without colors: the player whose look it shows
     */
    public record PlayerLook(@NotNull String name) {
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
