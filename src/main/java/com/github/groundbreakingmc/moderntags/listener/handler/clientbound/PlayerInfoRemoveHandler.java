package com.github.groundbreakingmc.moderntags.listener.handler.clientbound;

import com.github.groundbreakingmc.moderntags.debug.DebugLog;
import com.github.groundbreakingmc.moderntags.render.TagManager;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import org.jetbrains.annotations.NotNull;

/** Removes the teams of profiles that leave the tab list. */
public final class PlayerInfoRemoveHandler {

    private final TagManager tags;

    /**
     * Connects removed profiles to the tag manager.
     */
    public PlayerInfoRemoveHandler(@NotNull TagManager tags) {
        this.tags = tags;
    }

    /**
     * Reads the removed profiles without changing the outgoing packet.
     */
    public void handle(@NotNull PacketSendEvent event) {
        final var viewer = (Channel) event.getChannel();
        if (event.getLastUsedWrapper() instanceof WrapperPlayServerPlayerInfoRemove packet) {
            if (DebugLog.on()) DebugLog.log("info-remove", DebugLog.who(viewer) + ' ' + packet.getProfileIds());
            this.tags.unlist(viewer, packet.getProfileIds());
            return;
        }
        final var buffer = (ByteBuf) event.getByteBuf();
        final int start = buffer.readerIndex();
        try {
            final var profileIds = new WrapperPlayServerPlayerInfoRemove(event).getProfileIds();
            if (DebugLog.on()) DebugLog.log("info-remove", DebugLog.who(viewer) + ' ' + profileIds);
            this.tags.unlist(viewer, profileIds);
        } finally {
            buffer.readerIndex(start);
            // Without a wrapper PacketEvents passes the original bytes on instead of encoding them again.
            event.setLastUsedWrapper(null);
        }
    }
}
