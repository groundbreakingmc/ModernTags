package com.github.groundbreakingmc.moderntags.hook;

import com.github.retrooper.packetevents.PacketEvents;
import it.unimi.dsi.fastutil.ints.IntList;
import me.libraryaddict.disguise.DisguiseAPI;
import me.libraryaddict.disguise.disguisetypes.PlayerDisguise;
import me.libraryaddict.disguise.utilities.DisguiseUtilities;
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
     * Returns how a player disguise names its wearer for the viewer, or null when the viewer
     * sees no player disguise on the owner.
     *
     * @param viewer the player who receives the owner's packets; the owner for the own disguise
     * @param owner  the disguised player
     * @return the disguise's name and where LibsDisguises keeps the name it shows
     */
    @SuppressWarnings("deprecation") // getScoreboardName is the only way to the name's team.
    public @Nullable PlayerLook playerLook(@NotNull Player viewer, @NotNull Player owner) {
        final var disguise = viewer == owner ? DisguiseAPI.getDisguise(owner) : DisguiseAPI.getDisguise(viewer, owner);
        if (!(disguise instanceof PlayerDisguise player)) return null;
        final var name = ChatColor.stripColor(player.getName());
        // PlayerNames ARMORSTANDS and TEXT_DISPLAY show the name with entities of their own, one per line.
        final int lines = player.getMultiNameLength();
        final int[] ids = player.getArmorstandIds();
        final var entities = new int[Math.min(lines, ids.length)];
        System.arraycopy(ids, 0, entities, 0, entities.length);
        if (player.hasScoreboardName()) {
            return new PlayerLook(name, player.getScoreboardName().getTeamName(), null, IntList.of(entities));
        }
        // Without a scoreboard name the profile name is the shown name itself.
        return new PlayerLook(name, null, player.getProfileName(), IntList.of(entities));
    }

    /**
     * Sends the viewer the entities that show the name of the owner's player disguise again,
     * after they were removed for this viewer.
     *
     * @param viewer the player who receives the owner's packets; the owner for the own disguise
     * @param owner  the disguised player
     */
    public void resendNames(@NotNull Player viewer, @NotNull Player owner) {
        final var disguise = viewer == owner ? DisguiseAPI.getDisguise(owner) : DisguiseAPI.getDisguise(viewer, owner);
        if (disguise == null) return;
        // The packets LibsDisguises spawns the name with, as for a viewer that had no name before.
        for (final var packet : DisguiseUtilities.getNamePackets(disguise, viewer, new String[0])) {
            PacketEvents.getAPI().getPlayerManager().sendPacketSilently(viewer, packet);
        }
    }

    /**
     * How a player disguise names its wearer.
     *
     * @param name         the disguise's name without colors: the player whose look it shows
     * @param nameTeam     the team whose prefix shows the name, when LibsDisguises uses one
     * @param nameEntry    the profile name the client shows otherwise
     * @param nameEntities the entities LibsDisguises shows the name with, empty when it uses none
     */
    public record PlayerLook(@NotNull String name, @Nullable String nameTeam, @Nullable String nameEntry,
                             @NotNull IntList nameEntities) {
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
