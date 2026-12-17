package com.github.groundbreakingmc.moderntags.listener.handler.clientbound;

import com.github.groundbreakingmc.moderntags.render.TagManager;
import com.github.groundbreakingmc.moderntags.config.ConfigValues;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import org.jetbrains.annotations.NotNull;
import io.netty.channel.Channel;

import java.util.UUID;

public final class SpawnEntityHandler {

    private final TagManager tags;
    private final int playerType;

    /**
     * Connects spawn handling to the manager and resolves the server's player entity type.
     */
    public SpawnEntityHandler(@NotNull TagManager tags) {
        this.tags = tags;
        this.playerType = EntityTypes.PLAYER.getId(PacketEvents.getAPI().getServerManager().getVersion().toClientVersion());
    }

    /**
     * Reads player spawns without decoding the remaining entity data or changing the packet.
     *
     * @param cancelled whether another listener cancelled the spawn; such a spawn is tracked
     *                  only as a disguise, see {@link TagManager#trackDisguise}
     */
    public void handle(@NotNull PacketSendEvent event, @NotNull ConfigValues config, boolean cancelled) {
        final var wrapper = event.getLastUsedWrapper();
        if (wrapper instanceof WrapperPlayServerSpawnEntity packet) {
            this.handleDecoded(event, packet, config, cancelled);
        } else if (wrapper instanceof WrapperPlayServerSpawnPlayer packet) {
            this.spawned(event, packet.getEntityId(), packet.getUUID(), config, cancelled);
        } else {
            this.handleNative(event, config, cancelled);
        }
    }

    private void spawned(PacketSendEvent event, int entityId, UUID uniqueId, ConfigValues config, boolean cancelled) {
        final var viewer = (Channel) event.getChannel();
        if (cancelled) {
            this.tags.trackDisguise(viewer, entityId, uniqueId, config);
        } else {
            this.tags.track(viewer, entityId, uniqueId, config);
        }
    }

    private void handleDecoded(PacketSendEvent event, WrapperPlayServerSpawnEntity packet,
                               ConfigValues config, boolean cancelled) {
        if (packet.getEntityType() != EntityTypes.PLAYER) {
            if (!cancelled) this.hideName(event, packet.getEntityId());
            return;
        }
        final var uniqueId = packet.getUUID().orElse(null);
        if (uniqueId == null) return;
        this.spawned(event, packet.getEntityId(), uniqueId, config, cancelled);
    }

    private void handleNative(PacketSendEvent event, ConfigValues config, boolean cancelled) {
        final var buffer = event.getByteBuf();
        final int readerIndex = ByteBufHelper.readerIndex(buffer);
        final int entityId;
        final UUID uniqueId;
        try {
            entityId = ByteBufHelper.readVarInt(buffer);
            final long most = ByteBufHelper.readLong(buffer);
            final long least = ByteBufHelper.readLong(buffer);
            if (event.getPacketType() == PacketType.Play.Server.SPAWN_ENTITY
                    && ByteBufHelper.readVarInt(buffer) != this.playerType) {
                if (!cancelled) this.hideName(event, entityId);
                return;
            }
            uniqueId = new UUID(most, least);
        } finally {
            ByteBufHelper.readerIndex(buffer, readerIndex);
        }
        this.spawned(event, entityId, uniqueId, config, cancelled);
    }

    /** Cancels the spawn of a LibsDisguises name that a tag covers for this viewer. */
    private void hideName(PacketSendEvent event, int entityId) {
        if (this.tags.isHiddenName((Channel) event.getChannel(), entityId)) event.setCancelled(true);
    }
}
