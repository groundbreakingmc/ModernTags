package com.github.groundbreakingmc.moderntags.listener.handler.clientbound;

import com.github.groundbreakingmc.moderntags.render.PacketBytes;
import com.github.groundbreakingmc.moderntags.render.TagManager;
import com.github.groundbreakingmc.moderntags.render.TeamStyle;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.ScoreBoardTeamInfo;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.TeamMode;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Takes player entries of foreign teams over and passes everything else on.
 *
 * <p>The client keeps one team per entry, so a foreign team that a player joins would take the
 * player out of ours and bring the vanilla name tag back. Player entries therefore never reach
 * the client in foreign packets; their membership is recorded, and our team for a player copies
 * the color and collision rule of the player's foreign team (see {@link TeamStyle}). Teams themselves
 * and their other entries, such as entity UUIDs that disable pushing or color a glowing mob,
 * reach the client as the server sent them.
 *
 * <p>Whether an entry is a player depends only on the entry, never on who is online: the client
 * disconnects when told to remove an entry that is not in that team, so an entry must go either
 * always or never.
 */
public final class UpdateTeamHandler {

    /** Longest name a game profile can have. */
    private static final int MAX_PLAYER_NAME = 16;

    private final TagManager tags;
    /** A team change is broadcast to every player with the same bytes; it is decoded once. */
    private final DecodedPackets<TeamChange> decoded = new DecodedPackets<>();

    /**
     * Connects source team membership and styles to the tag manager.
     */
    public UpdateTeamHandler(@NotNull TagManager tags) {
        this.tags = tags;
    }

    /**
     * Records source styles and player membership, then removes player entries from the packet:
     * a packet without them passes unchanged, one with them is replaced by a copy without them,
     * and a membership change that has nothing else left is cancelled.
     */
    public void handle(@NotNull PacketSendEvent event) {
        final var viewer = (Channel) event.getChannel();
        if (event.getLastUsedWrapper() instanceof WrapperPlayServerTeams packet) {
            // Another listener decoded this packet and may have edited it; its bytes are stale.
            this.handleDecoded(event, viewer, packet);
            return;
        }
        final var buffer = (ByteBuf) event.getByteBuf();
        final int start = buffer.readerIndex();
        final int length = buffer.readableBytes();
        var change = this.decoded.find(buffer, start, length);
        if (change == null) {
            change = TeamChange.of(new WrapperPlayServerTeams(event));
            // Without a wrapper PacketEvents passes the original bytes on instead of encoding them again.
            event.setLastUsedWrapper(null);
            this.decoded.remember(buffer, start, length, change);
        }
        this.tags.updateTeam(viewer, change.name, change.mode, change.style, change.players);
        if (change.players.isEmpty()) return;
        event.setCancelled(true);
        final byte[] replacement = change.replacement;
        if (replacement != null) {
            PacketBytes.write(viewer, viewer.alloc().buffer(replacement.length).writeBytes(replacement));
        }
    }

    private void handleDecoded(PacketSendEvent event, Channel viewer, WrapperPlayServerTeams packet) {
        final var entries = packet.getPlayers();
        final int players = countPlayers(entries);
        final boolean onlyPlayers = players == entries.size();
        this.tags.updateTeam(viewer, packet.getTeamName(), packet.getTeamMode(), styleOf(packet.getTeamInfo().orElse(null)),
                players == 0 ? List.of() : onlyPlayers ? entries : filter(entries, true));
        if (players == 0) return;
        if (onlyPlayers && isMembershipChange(packet.getTeamMode())) {
            event.setCancelled(true);
            return;
        }
        packet.setPlayers(onlyPlayers ? List.of() : filter(entries, false));
        event.markForReEncode(true);
    }

    /** Returns the shared style of the team info; only CREATE and UPDATE carry one. */
    private static TeamStyle styleOf(@Nullable ScoreBoardTeamInfo info) {
        return info == null ? TeamStyle.NONE : TeamStyle.of(info.getColor(), info.getCollisionRule());
    }

    private static boolean isPlayer(String entry) {
        return entry.length() <= MAX_PLAYER_NAME && entry.indexOf('§') < 0;
    }

    private static int countPlayers(Collection<String> entries) {
        int count = 0;
        for (final var entry : entries) {
            if (isPlayer(entry)) count++;
        }
        return count;
    }

    /** Returns the entries that are players, or the ones that are not. */
    private static List<String> filter(Collection<String> entries, boolean players) {
        final var filtered = new ArrayList<String>(entries.size());
        for (final var entry : entries) {
            if (isPlayer(entry) == players) filtered.add(entry);
        }
        return filtered;
    }

    /** Whether the packet only adds or removes entries; without entries it changes nothing. */
    private static boolean isMembershipChange(TeamMode mode) {
        return mode == TeamMode.ADD_ENTITIES || mode == TeamMode.REMOVE_ENTITIES;
    }

    /**
     * The parts of a team packet that tags use, detached from its wrapper so all viewers share them.
     *
     * @param players     the player entries, which our teams take over
     * @param replacement the packet without player entries, or null when it would change nothing;
     *                    unused when there are no player entries, since the packet then passes as it is
     */
    private record TeamChange(String name, TeamMode mode, TeamStyle style,
                              List<String> players, byte @Nullable [] replacement) {

        private static TeamChange of(WrapperPlayServerTeams packet) {
            final var entries = packet.getPlayers();
            final int players = countPlayers(entries);
            final var info = packet.getTeamInfo().orElse(null);
            byte[] replacement = null;
            if (players != 0 && (players != entries.size() || !isMembershipChange(packet.getTeamMode()))) {
                replacement = PacketBytes.of(new WrapperPlayServerTeams(packet.getTeamName(), packet.getTeamMode(),
                        info, filter(entries, false)));
            }
            return new TeamChange(packet.getTeamName(), packet.getTeamMode(), styleOf(info),
                    players == 0 ? List.of() : List.copyOf(filter(entries, true)), replacement);
        }
    }
}
