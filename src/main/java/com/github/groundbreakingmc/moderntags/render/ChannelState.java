package com.github.groundbreakingmc.moderntags.render;

import com.github.groundbreakingmc.moderntags.config.ConfigValues;
import com.github.groundbreakingmc.moderntags.config.model.TagEntry;
import com.github.groundbreakingmc.moderntags.config.model.TagGroup;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import io.github.retrooper.packetevents.util.SpigotReflectionUtil;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Everything ModernTags keeps for one connection, stored in a single channel attribute.
 *
 * <p>A connection plays two roles. As a viewer, only its own EventLoop touches
 * {@link #targets}, {@link #spectators}, {@link #teams} and {@link #belowName}. As a tag
 * owner, other EventLoops read the final {@link #tagEntityId} and {@link #tagUniqueId},
 * which are safely published by the attribute's atomic update. Condition
 * snapshots are published separately by the ticker through volatile fields; the ticker also
 * keeps the owner's {@link #sources} here for its own use.
 *
 * <p>Netty attribute names are shared by all class loaders. The value must therefore be
 * removed during shutdown cleanup with {@link #discard} to release the plugin's class
 * loader. Shutdown waits for that cleanup, so a copy of the plugin loaded in its place never
 * finds a value of the old class loader. Configuration reload keeps the same class loader and state.
 */
final class ChannelState {

    private static final AttributeKey<ChannelState> KEY = AttributeKey.valueOf("moderntags:state");

    final @NotNull Channel channel;
    private final TagManager tags;
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Runnable notification = this::checkUpdates;
    /** Set and cleared only by the ticker, before requesting at most one notification per pass. */
    boolean dirty;

    /** Entity ID of this player's tag, fixed for the connection and identical for every viewer. */
    final int tagEntityId = SpigotReflectionUtil.generateEntityId();
    /** UUID of this player's tag entity, fixed for the connection. */
    final @NotNull UUID tagUniqueId = UUID.randomUUID();

    /** Players this connection tracks, by entity ID. Viewer EventLoop only. */
    final @NotNull Int2ObjectMap<TagManager.TrackedPlayer> targets = new Int2ObjectOpenHashMap<>();
    /**
     * Last spectator modes advertised to this connection, created on first use.
     * Retained across profile refreshes and native despawn until a new mode or channel cleanup.
     * Viewer EventLoop only.
     */
    @Nullable Set<UUID> spectators;
    /**
     * This connection's own profile ID while it was last advertised to itself in spectator mode,
     * otherwise null. Such a viewer sees invisible and spectator players with their tags, as in
     * vanilla, but not its own. Viewer EventLoop only.
     */
    @Nullable UUID spectatorSelf;
    /** Scoreboard teams of player entries on this connection's client. Viewer EventLoop only. */
    final @NotNull ClientTeams teams;
    /** Current below-name label of our objective, or null when it does not exist. Viewer EventLoop only. */
    @Nullable Component belowName;
    /**
     * Tracking entry of this player's own LibsDisguises disguise while they see it, otherwise null.
     * Their own tag is above the disguise then, not above their real entity. Viewer EventLoop only.
     */
    TagManager.@Nullable TrackedPlayer selfDisguise;
    /**
     * Entities with which LibsDisguises names player disguises that our tags cover for this
     * viewer; their spawns are cancelled. Null until the first one. Viewer EventLoop only.
     */
    @Nullable IntSet hiddenNameEntities;
    /** True while a retry of pending selections is scheduled on this connection. Viewer EventLoop only. */
    boolean retrying;

    /**
     * This player's owner-side condition result, written only by the ticker thread and read by
     * the EventLoops of everyone who tracks this player. Null until the first condition pass.
     */
    volatile @Nullable OwnerSnapshot ownerSnapshot;
    /**
     * This player's viewer-side condition result, written only by the ticker thread and read by
     * this connection's EventLoop. Null until the first condition pass.
     */
    volatile @Nullable ViewerSnapshot viewerSnapshot;
    /**
     * This player's tag sources, one per definition some viewer has asked for, created on first
     * use. A source stays here while nobody consumes it, so a returning viewer reuses it and an
     * unchanged tag keeps its frame; each idle source retains its last frame. Ticker thread only.
     */
    @Nullable List<RenderTicker.Source> sources;

    private ChannelState(Channel channel, TagManager tags) {
        this.channel = channel;
        this.tags = tags;
        this.teams = new ClientTeams(channel);
    }

    /** Returns the state of the connection, or null when none was created yet. Any thread. */
    static @Nullable ChannelState get(@NotNull Channel channel) {
        return channel.attr(KEY).get();
    }

    /**
     * Returns the state of the connection, creating it when missing. Any thread: viewers on
     * different EventLoops may first need the same owner at the same time, and the loser of
     * that race adopts the winner's instance.
     */
    static @NotNull ChannelState of(@NotNull Channel channel, @NotNull TagManager tags) {
        final var attribute = channel.attr(KEY);
        final var existing = attribute.get();
        if (existing != null) return existing;
        final var created = new ChannelState(channel, tags);
        final var previous = attribute.setIfAbsent(created);
        return previous == null ? created : previous;
    }

    /** Queues the reusable notification unless another notification is already waiting. */
    void requestUpdates() {
        if (!this.queued.compareAndSet(false, true)) return;
        try {
            this.channel.eventLoop().execute(this.notification);
        } catch (RejectedExecutionException ignored) {
            this.queued.set(false);
        }
    }

    private void checkUpdates() {
        // Publications after this reset can queue another pass, including while this one runs.
        this.queued.set(false);
        this.tags.checkUpdates(this);
    }

    /**
     * Owner conditions of one configuration generation: the groups whose owner condition passed,
     * in selection order. Immutable. Compared by reference, so the ticker keeps the previous
     * instance when nothing changed.
     */
    record OwnerSnapshot(@NotNull ConfigValues config, @NotNull List<TagGroup> eligible) {

        /** Returns true when the other snapshot holds the same configuration and the same groups. */
        boolean sameAs(@Nullable OwnerSnapshot other) {
            if (other == null || this.config != other.config || this.eligible.size() != other.eligible.size()) {
                return false;
            }
            for (int i = 0; i < this.eligible.size(); i++) {
                if (this.eligible.get(i) != other.eligible.get(i)) return false;
            }
            return true;
        }
    }

    /**
     * Viewer conditions of one configuration generation: the entry each group offers this viewer,
     * plus the viewer facts selection needs. Never modified after publication.
     */
    record ViewerSnapshot(@NotNull ConfigValues config, @NotNull UUID viewerId, @NotNull ClientVersion version,
                          boolean seesOwn, @NotNull Map<TagGroup, TagEntry> entries) {

        /** Returns true when nothing selection depends on differs. The entries map compares by reference. */
        boolean sameAs(@Nullable ViewerSnapshot other) {
            return other != null && this.config == other.config && this.seesOwn == other.seesOwn
                    && this.version == other.version && this.viewerId.equals(other.viewerId)
                    && this.entries.equals(other.entries);
        }
    }

    /** Removes the state from the connection so that no object of this class loader stays in it. */
    static void discard(@NotNull Channel channel) {
        channel.attr(KEY).set(null);
    }
}
