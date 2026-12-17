package com.github.groundbreakingmc.moderntags.listener.handler.clientbound;

import com.github.groundbreakingmc.moderntags.debug.DebugLog;
import com.github.groundbreakingmc.moderntags.render.TagManager;
import com.github.groundbreakingmc.moderntags.config.ConfigValues;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate.Action;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate.PlayerInfo;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Reads added profiles, which get a team each, and advertised spectator-mode changes,
 * independently of profile membership.
 */
public final class PlayerInfoUpdateHandler {

    private static final int ADD_PLAYER_ACTION = 1 << Action.ADD_PLAYER.ordinal();
    private static final int GAME_MODE_ACTION = 1 << Action.UPDATE_GAME_MODE.ordinal();
    // PacketEvents reads ceil(action count / 8) bytes before the entry count.
    private static final boolean SINGLE_ACTION_BYTE = Action.VALUES.length <= 8;
    /** A game-mode entry is a UUID and at least one more byte. */
    private static final int MIN_ENTRY_BYTES = 2 * Long.BYTES + 1;

    private final TagManager tags;
    /** Profiles and game modes are advertised to every viewer with the same bytes; they are decoded once. */
    private final DecodedPackets<InfoChange> decoded = new DecodedPackets<>();

    /**
     * Connects added profiles and advertised game modes to the tag manager.
     */
    public PlayerInfoUpdateHandler(@NotNull TagManager tags) {
        this.tags = tags;
    }

    /**
     * Reads added profiles and game-mode changes without changing the outgoing packet.
     */
    public void handle(@NotNull PacketSendEvent event, @NotNull ConfigValues config) {
        final var viewer = (Channel) event.getChannel();
        if (DebugLog.on()) log(event, viewer);
        if (event.getLastUsedWrapper() instanceof WrapperPlayServerPlayerInfoUpdate packet) {
            // Another listener decoded this packet and may have edited it; its bytes are stale.
            this.apply(event, viewer, InfoChange.of(packet), config);
            return;
        }
        final var buffer = (ByteBuf) event.getByteBuf();
        final int start = buffer.readerIndex();
        final int length = buffer.readableBytes();
        // Display-name, latency and other updates do not affect tags.
        if (SINGLE_ACTION_BYTE && (length == 0 || (buffer.getByte(start) & (ADD_PLAYER_ACTION | GAME_MODE_ACTION)) == 0)) {
            return;
        }
        var change = this.decoded.find(buffer, start, length);
        if (change == null) {
            change = this.decode(event, buffer, start);
            this.decoded.remember(buffer, start, length, change);
        }
        this.apply(event, viewer, change, config);
    }

    /** Writes every action of the packet except latency-only updates, leaving the event as it was. */
    private static void log(PacketSendEvent event, Channel viewer) {
        final var previousWrapper = event.getLastUsedWrapper();
        final var buffer = (ByteBuf) event.getByteBuf();
        final int start = buffer.readerIndex();
        try {
            final var packet = previousWrapper instanceof WrapperPlayServerPlayerInfoUpdate decoded
                    ? decoded : new WrapperPlayServerPlayerInfoUpdate(event);
            final var actions = packet.getActions();
            if (actions.size() == 1 && actions.contains(Action.UPDATE_LATENCY)) return;
            final var line = new StringBuilder(DebugLog.who(viewer)).append(" actions=").append(actions);
            for (final var entry : packet.getEntries()) {
                final var profile = entry.getGameProfile();
                line.append("\n    ").append(entry.getProfileId());
                if (actions.contains(Action.ADD_PLAYER)) {
                    line.append(" name=").append(DebugLog.text(profile == null ? null : profile.getName()));
                }
                if (actions.contains(Action.UPDATE_LISTED)) line.append(" listed=").append(entry.isListed());
                if (actions.contains(Action.UPDATE_GAME_MODE)) line.append(" mode=").append(entry.getGameMode());
                if (actions.contains(Action.UPDATE_LIST_ORDER)) line.append(" list-order=").append(entry.getListOrder());
                if (actions.contains(Action.UPDATE_DISPLAY_NAME)) {
                    line.append(" display-name=").append(DebugLog.text(entry.getDisplayName()));
                }
            }
            DebugLog.log("info-in", line.toString());
        } catch (RuntimeException failure) {
            DebugLog.log("info-in", DebugLog.who(viewer) + " could not decode: " + failure);
        } finally {
            buffer.readerIndex(start);
            event.setLastUsedWrapper(previousWrapper);
        }
    }

    private void apply(PacketSendEvent event, Channel viewer, InfoChange change, ConfigValues config) {
        if (change.added.length != 0) this.tags.list(viewer, change.added, change.addedNames);
        if (change.modes.length == 0) return;
        final var viewerId = event.getUser().getUUID();
        for (int i = 0; i < change.modes.length; i++) {
            this.tags.updateSpectator(viewer, viewerId, change.modes[i], change.spectator[i], config);
        }
    }

    /**
     * Decodes a packet seen for the first time and leaves the event as it was. A lone game-mode
     * action is read directly; any other combination goes through PacketEvents' full decoder.
     */
    private InfoChange decode(PacketSendEvent event, ByteBuf buffer, int start) {
        final var previousWrapper = event.getLastUsedWrapper();
        try {
            if (SINGLE_ACTION_BYTE && (buffer.getByte(start) & 0xFF) == GAME_MODE_ACTION) {
                buffer.readerIndex(start + 1);
                final int count = ByteBufHelper.readVarInt(buffer);
                if (count >= 0 && count <= buffer.readableBytes() / MIN_ENTRY_BYTES) {
                    final var profiles = new UUID[count];
                    final boolean[] spectator = new boolean[count];
                    for (int i = 0; i < count; i++) {
                        profiles[i] = new UUID(buffer.readLong(), buffer.readLong());
                        spectator[i] = ByteBufHelper.readVarInt(buffer) == GameMode.SPECTATOR.getId();
                    }
                    return new InfoChange(InfoChange.NO_PROFILES, InfoChange.NO_NAMES, profiles, spectator);
                }
                buffer.readerIndex(start);
            }
            return InfoChange.of(new WrapperPlayServerPlayerInfoUpdate(event));
        } finally {
            buffer.readerIndex(start);
            // Observation must not introduce a packet rewrite or replace earlier edits.
            event.setLastUsedWrapper(previousWrapper);
        }
    }

    /**
     * The profiles and game modes one packet advertises, as parallel arrays that every viewer
     * shares. No array is modified after decoding.
     *
     * @param added      profiles added to the tab list whose names the team handler treats as players
     * @param addedNames their names
     * @param modes      profiles whose game mode is advertised
     * @param spectator  whether each of those is a spectator
     */
    private record InfoChange(UUID[] added, String[] addedNames, UUID[] modes, boolean[] spectator) {

        private static final UUID[] NO_PROFILES = new UUID[0];
        private static final String[] NO_NAMES = new String[0];

        private static InfoChange of(WrapperPlayServerPlayerInfoUpdate packet) {
            final var actions = packet.getActions();
            final List<PlayerInfo> entries = packet.getEntries();
            var added = NO_PROFILES;
            var addedNames = NO_NAMES;
            if (actions.contains(Action.ADD_PLAYER)) {
                final var ids = new ArrayList<UUID>(entries.size());
                final var names = new ArrayList<String>(entries.size());
                for (final var entry : entries) {
                    final var name = entry.getGameProfile().getName();
                    if (name == null || !UpdateTeamHandler.isPlayer(name)) continue;
                    ids.add(entry.getProfileId());
                    names.add(name);
                }
                added = ids.toArray(UUID[]::new);
                addedNames = names.toArray(String[]::new);
            }
            var modes = NO_PROFILES;
            var spectator = new boolean[0];
            if (actions.contains(Action.UPDATE_GAME_MODE)) {
                modes = new UUID[entries.size()];
                spectator = new boolean[modes.length];
                for (int i = 0; i < modes.length; i++) {
                    final var entry = entries.get(i);
                    modes[i] = entry.getProfileId();
                    spectator[i] = entry.getGameMode() == GameMode.SPECTATOR;
                }
            }
            return new InfoChange(added, addedNames, modes, spectator);
        }
    }
}
