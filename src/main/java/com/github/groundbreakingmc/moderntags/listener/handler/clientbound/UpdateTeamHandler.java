package com.github.groundbreakingmc.moderntags.listener.handler.clientbound;

import com.github.groundbreakingmc.moderntags.debug.DebugLog;
import com.github.groundbreakingmc.moderntags.render.PacketBytes;
import com.github.groundbreakingmc.moderntags.render.TagManager;
import com.github.retrooper.packetevents.PacketEvents;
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
 * the client in foreign packets; the tag manager records them and gives each player a team of
 * ours that copies their foreign team. Teams themselves and their other entries, such as entity
 * UUIDs that disable pushing or color a glowing mob, reach the client as the server sent them.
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
        final var hidden = this.tags.hiddenTeamInfo(viewer, change.name, change.info);
        if (DebugLog.on()) {
            log(viewer, change.name, change.mode, change.info, change.players, change.others, hidden, false);
        }
        if (hidden != null) {
            event.setCancelled(true);
            PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer,
                    new WrapperPlayServerTeams(change.name, change.mode, hidden, change.others));
        } else if (!change.players.isEmpty()) {
            event.setCancelled(true);
            final byte[] replacement = change.replacement;
            if (replacement != null) {
                PacketBytes.write(viewer, viewer.alloc().buffer(replacement.length).writeBytes(replacement));
            }
        }
        this.tags.updateTeam(viewer, change.name, change.mode, change.info, change.players);
    }

    private void handleDecoded(PacketSendEvent event, Channel viewer, WrapperPlayServerTeams packet) {
        final var entries = packet.getPlayers();
        final int players = countPlayers(entries);
        final boolean onlyPlayers = players == entries.size();
        final var mode = packet.getTeamMode();
        final var info = packet.getTeamInfo().orElse(null);
        final var hidden = this.tags.hiddenTeamInfo(viewer, packet.getTeamName(), info);
        if (DebugLog.on()) {
            log(viewer, packet.getTeamName(), mode, info, filter(entries, true), filter(entries, false), hidden, true);
        }
        if (players != 0 || hidden != null) {
            // Written here instead of re-encoded: the packets of updateTeam must follow it.
            event.setCancelled(true);
            if (hidden != null || !onlyPlayers || !isMembershipChange(mode)) {
                PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer, new WrapperPlayServerTeams(
                        packet.getTeamName(), mode, hidden != null ? hidden : info, filter(entries, false)));
            }
        }
        this.tags.updateTeam(viewer, packet.getTeamName(), mode, info,
                players == 0 ? List.of() : onlyPlayers ? entries : filter(entries, true));
    }

    /**
     * Returns whether a team entry is treated as a player. It depends on the entry alone, so the
     * same entry is always taken over or always passed on.
     *
     * @param entry a team entry: a player name or an entity UUID
     * @return true for entries that can be player names
     */
    public static boolean isPlayer(@NotNull String entry) {
        return entry.length() <= MAX_PLAYER_NAME && entry.indexOf('§') < 0;
    }

    private static int countPlayers(Collection<String> entries) {
        int count = 0;
        for (final var entry : entries) {
            if (isPlayer(entry)) count++;
        }
        return count;
    }

    private static void log(Channel viewer, String name, TeamMode mode, @Nullable ScoreBoardTeamInfo info,
                            Collection<String> players, Collection<String> others,
                            @Nullable ScoreBoardTeamInfo hidden, boolean decodedByOther) {
        final var entries = new StringBuilder();
        for (final var other : others) entries.append(DebugLog.text(other)).append(' ');
        DebugLog.log("team-in", DebugLog.who(viewer) + ' ' + mode + ' ' + DebugLog.text(name) + ' '
                + DebugLog.text(info) + " players=" + players + " other-entries=[" + entries.toString().trim() + "]"
                + (hidden != null ? " names-hidden" : "") + (decodedByOther ? " decoded-by-another-plugin" : ""));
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
     * @param info        the team's properties for CREATE and UPDATE, shared by every viewer and
     *                    never modified; null for other modes
     * @param players     the player entries, which our teams take over
     * @param others      the other entries, which reach the client
     * @param replacement the packet without player entries, or null when it would change nothing;
     *                    unused when there are no player entries, since the packet then passes as it is
     */
    private record TeamChange(String name, TeamMode mode, @Nullable ScoreBoardTeamInfo info,
                              List<String> players, List<String> others, byte @Nullable [] replacement) {

        private static TeamChange of(WrapperPlayServerTeams packet) {
            final var entries = packet.getPlayers();
            final int players = countPlayers(entries);
            final var info = packet.getTeamInfo().orElse(null);
            final var others = players == entries.size() ? List.<String>of() : List.copyOf(filter(entries, false));
            byte[] replacement = null;
            if (players != 0 && (players != entries.size() || !isMembershipChange(packet.getTeamMode()))) {
                replacement = PacketBytes.of(new WrapperPlayServerTeams(packet.getTeamName(), packet.getTeamMode(),
                        info, others));
            }
            return new TeamChange(packet.getTeamName(), packet.getTeamMode(), info,
                    players == 0 ? List.of() : List.copyOf(filter(entries, true)), others, replacement);
        }
    }
}
