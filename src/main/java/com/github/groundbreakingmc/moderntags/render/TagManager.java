package com.github.groundbreakingmc.moderntags.render;

import com.github.groundbreakingmc.moderntags.ModernTags;

import com.github.groundbreakingmc.moderntags.config.model.LegacyTag;
import com.github.groundbreakingmc.moderntags.config.model.ModernTag;
import com.github.groundbreakingmc.moderntags.config.model.TagEntry;
import com.github.groundbreakingmc.moderntags.config.ConfigValues;
import com.github.groundbreakingmc.moderntags.debug.DebugLog;
import com.github.groundbreakingmc.moderntags.hook.LibsDisguisesHook;
import com.github.groundbreakingmc.moderntags.listener.handler.clientbound.UpdateTeamHandler;
import com.github.groundbreakingmc.moderntags.util.PaperApi;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import com.github.groundbreakingmc.moderntags.render.ModernRenderer.CompiledFrame;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.ScoreBoardTeamInfo;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.TeamMode;
import io.netty.channel.Channel;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Objects;
import java.util.UUID;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;

public final class TagManager {

    private static final int CLOSE_TIMEOUT_SECONDS = 3;

    private final ModernTags plugin;
    private final RenderTicker ticker;
    /** LibsDisguises while it is enabled, otherwise null. */
    private final @Nullable LibsDisguisesHook disguises;

    /**
     * Creates the manager; configuration is read from the current published generation.
     * Natively written packets are first compared with PacketEvents' encoding, so an
     * unsupported server protocol fails here, during startup.
     *
     * @param plugin    the plugin that publishes the configuration
     * @param disguises LibsDisguises when it is enabled, so disguised players can be tracked;
     *                  null otherwise
     * @throws IllegalStateException when this server's protocol lays a packet out differently
     */
    public TagManager(@NotNull ModernTags plugin, @Nullable LibsDisguisesHook disguises) {
        ModernRenderer.verify();
        LegacyRenderer.verify();
        this.plugin = plugin;
        this.ticker = new RenderTicker(plugin);
        this.disguises = disguises;
    }

    /** Starts the common ticker after listener registration. */
    public void start() {
        this.ticker.start();
    }

    /**
     * Stops preparation, cleans every online connection up in its EventLoop and waits for that,
     * at most {@link #CLOSE_TIMEOUT_SECONDS} seconds. The sweep also covers connections the
     * ticker never watched, such as an owner nobody has tracked yet.
     *
     * <p>The wait matters when the plugin is unloaded on a running server: its class loader may
     * be closed right after, and a copy loaded in its place uses the same channel attribute.
     */
    public void close() {
        this.ticker.close();
        final var cleanups = new ArrayList<Future<?>>();
        int skipped = 0;
        for (final var player : Bukkit.getOnlinePlayers()) {
            final var channel = (Channel) PacketEvents.getAPI().getPlayerManager().getChannel(player);
            if (channel == null) {
                skipped++;
                continue;
            }
            try {
                cleanups.add(channel.eventLoop().submit(() -> this.clear(channel)));
            } catch (RejectedExecutionException ignored) {
                // A closed connection has no client resources to remove.
            }
        }
        if (DebugLog.on()) {
            DebugLog.log("close", "clearing " + cleanups.size() + " connections, " + skipped + " players without one");
        }
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLOSE_TIMEOUT_SECONDS);
        int late = 0;
        for (final var cleanup : cleanups) {
            try {
                cleanup.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (TimeoutException timeout) {
                late++;
            } catch (ExecutionException failure) {
                this.plugin.getLogger().log(Level.WARNING, "Failed to remove tags of a player", failure.getCause());
            }
        }
        if (late != 0) {
            this.plugin.getLogger().warning("Tags of " + late + " players were not removed within "
                    + CLOSE_TIMEOUT_SECONDS + " seconds; they disappear when those players reconnect.");
        }
        if (DebugLog.on()) DebugLog.log("close", "done, " + late + " connections late");
    }

    /**
     * Writes what every viewer's client should have into the debug log: tracked players, their
     * tags and teams, and the tab-list order those teams give. Waits for each viewer's EventLoop.
     */
    public void debugDump() {
        final var dumps = new ArrayList<Future<String>>();
        for (final var player : Bukkit.getOnlinePlayers()) {
            final var channel = (Channel) PacketEvents.getAPI().getPlayerManager().getChannel(player);
            if (channel == null) {
                DebugLog.log("dump", player.getName() + " has no connection known to PacketEvents");
                continue;
            }
            dumps.add(channel.eventLoop().submit(() -> this.describe(channel)));
        }
        for (final var dump : dumps) {
            try {
                DebugLog.log("dump", dump.get(5, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException | TimeoutException failure) {
                DebugLog.log("dump", "failed: " + failure);
            }
        }
    }

    private String describe(Channel channel) {
        final var builder = new StringBuilder("===== viewer ").append(DebugLog.who(channel)).append(" =====\n");
        final var state = ChannelState.get(channel);
        if (state == null) return builder.append("no state\n").toString();
        builder.append("spectators=").append(state.spectators).append(" self-spectator=").append(state.spectatorSelf)
                .append(" below-name=").append(state.belowName != null).append('\n');
        builder.append("tracked (").append(state.targets.size()).append("):\n");
        for (final var entry : state.targets.int2ObjectEntrySet()) {
            final var target = entry.getValue();
            builder.append("  entity=").append(entry.getIntKey()).append(" owner=").append(target.ownerId)
                    .append(" disguised=").append(target.disguised).append(" look=").append(target.look)
                    .append(" pending=").append(target.pendingSelection)
                    .append(" display=").append(target.display != null)
                    .append(" subscription=").append(target.subscription == null ? "none"
                            : target.subscription.definition.getClass().getSimpleName()
                            + (target.subscription.lookName == null ? "" : " of " + target.subscription.lookName))
                    .append(" team=").append(target.team == null ? "none" : target.team.playerName())
                    .append(" dead=").append(target.dead).append(" invisible=").append(target.invisible)
                    .append(" sneaking=").append(target.sneaking).append(" passengers=")
                    .append(Arrays.toString(target.passengers)).append('\n');
        }
        builder.append(state.teams.describe(state.spectators));
        return builder.toString();
    }

    /**
     * Records a player spawn in the recipient's EventLoop. The channel owns the
     * tracking map; no other thread may access its entries. Repeated spawns of
     * the same player reuse the entry and reset native flags, while a changed UUID
     * replaces the entry for that entity ID.
     */
    public void track(@NotNull Channel viewer, int entityId, @NotNull UUID ownerId, @NotNull ConfigValues config) {
        this.removeStale(viewer, entityId, ownerId);
        this.spawn(viewer, entityId, ownerId, false, null, config);
    }

    /**
     * Removes what the viewer's client still keeps of the player under another entity ID, before
     * the spawn being handled is written. A player is one entity on a client. When the removal of
     * their old entity never passes the listeners, for example because another plugin cancelled
     * it, the client keeps that entity and refuses their next spawn as a duplicate UUID: after a
     * rejoin the player stays invisible until the viewer reconnects, and the tag waits where the
     * new entity should have been.
     */
    private void removeStale(Channel viewer, int entityId, UUID ownerId) {
        final var state = ChannelState.get(viewer);
        if (state == null || state.targets.isEmpty()) return;
        // A viewer's own entity is never spawned to them: a spawn with their UUID is a copy.
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(viewer);
        if (user == null || ownerId.equals(user.getUUID())) return;
        IntArrayList stale = null;
        final var iterator = Int2ObjectMaps.fastIterator(state.targets);
        while (iterator.hasNext()) {
            final var entry = iterator.next();
            if (entry.getIntKey() == entityId || !entry.getValue().ownerId.equals(ownerId)) continue;
            if (stale == null) stale = new IntArrayList(1);
            stale.add(entry.getIntKey());
        }
        if (stale == null) return;
        final var removed = new IntArrayList(stale.size() * 2);
        for (int i = 0; i < stale.size(); i++) {
            final int staleId = stale.getInt(i);
            final var display = this.untrack(viewer, staleId);
            removed.add(staleId);
            if (display != null) removed.add(display.entityId());
            if (DebugLog.on()) {
                DebugLog.log("stale", DebugLog.who(viewer) + " entity=" + staleId + " owner=" + ownerId
                        + " is still on the client; removed before entity=" + entityId);
            }
        }
        PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer,
                new WrapperPlayServerDestroyEntities(removed.toIntArray()));
    }

    /**
     * Records a player spawn that another listener cancelled, in the recipient's EventLoop.
     * LibsDisguises cancels the spawn of a disguised player and sends the disguise past the
     * listeners under the player's entity ID; the disguise is tracked like the player when
     * LibsDisguises confirms that this viewer sees it. A player's own disguise is handled by
     * {@link #trackSelfDisguise}. Other cancelled spawns are ignored.
     *
     * @param viewer   the recipient's connection
     * @param entityId the entity ID of the cancelled spawn
     * @param ownerId  the UUID of the cancelled spawn
     * @param config   the configuration of the packet being handled
     */
    public void trackDisguise(@NotNull Channel viewer, int entityId, @NotNull UUID ownerId,
                              @NotNull ConfigValues config) {
        if (this.disguises == null) return;
        final var owner = Bukkit.getPlayer(ownerId);
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(viewer);
        final var viewerId = user == null ? null : user.getUUID();
        final var player = viewerId == null ? null : Bukkit.getPlayer(viewerId);
        if (DebugLog.on()) {
            DebugLog.log("disguise", DebugLog.who(viewer) + " cancelled spawn entity=" + entityId + " uuid=" + ownerId
                    + " owner=" + (owner == null ? "none" : owner.getName() + "/" + owner.getEntityId())
                    + (owner == null || player == null ? "" : " sees=" + this.disguises.seesDisguise(player, owner)
                    + " look=" + this.disguises.playerLook(player, owner)));
        }
        // Packet-only copies may reuse a real player's UUID, but not their entity ID.
        if (owner == null || owner.getEntityId() != entityId) return;
        if (player == null) return;
        if (player == owner) {
            this.trackSelfDisguise(viewer, entityId, ownerId, owner, config);
        } else if (this.disguises.seesDisguise(player, owner)) {
            this.removeStale(viewer, entityId, ownerId);
            this.spawn(viewer, entityId, ownerId, true, this.disguises.playerLook(player, owner), config);
        }
    }

    /**
     * LibsDisguises shows a player their own disguise by spawning their own entity for them, which
     * it cancels and replaces with an entity of its own ID. The own tag moves onto that entity;
     * the one above the player's real entity, which LibsDisguises makes invisible, stays hidden.
     */
    private void trackSelfDisguise(Channel viewer, int entityId, UUID ownerId, Player owner, ConfigValues config) {
        if (!this.disguises.seesSelfDisguise(owner)) return;
        final var self = this.tracked(viewer, entityId);
        if (self != null) {
            this.stopSubscription(self);
            self.hideTag(viewer);
        }
        final var disguise = this.spawn(viewer, this.disguises.selfDisguiseId(), ownerId, true,
                this.disguises.playerLook(owner, owner), config);
        ChannelState.of(viewer, this).selfDisguise = disguise;
    }

    /**
     * Records a spawn of a player or of a disguise.
     *
     * @param look how a player disguise names its wearer, or null for players and other disguises
     */
    private TrackedPlayer spawn(Channel viewer, int entityId, UUID ownerId, boolean disguised,
                                @Nullable LibsDisguisesHook.PlayerLook look, ConfigValues config) {
        final var target = this.getOrCreate(viewer, entityId, ownerId, disguised);
        if (!Objects.equals(target.look, look)) {
            // The old disguise's name is no longer under our tag; a surviving tag covers the new one.
            target.showLookName(viewer, false);
            target.look = look;
            if (target.display != null) this.hideLookName(viewer, target);
        }
        target.dead = false;
        target.invisible = false;
        target.sneaking = false;
        target.passengers = IntArrays.EMPTY_ARRAY;
        if (target.display != null) {
            target.display.updateSneaking(viewer, false);
            this.attachAfterSpawn(viewer, entityId, target, config);
        }
        this.refreshTarget(viewer, entityId, target, config);
        return target;
    }

    /**
     * Removes the team and ends tracking in the recipient's EventLoop, while its native entity
     * is being removed. Unknown IDs are ignored; the map is retained for subsequent spawns.
     *
     * <p>The display is not removed here: the caller adds its entity ID to the native removal
     * packet, which saves a packet of its own and removes the tag with its owner.
     *
     * @param viewer   the recipient's connection
     * @param entityId the native entity being removed
     * @return the display the caller must remove in the same packet, or null when there is none
     */
    public @Nullable ModernDisplay untrack(@NotNull Channel viewer, int entityId) {
        final var state = ChannelState.get(viewer);
        if (state == null) return null;
        final var target = state.targets.get(entityId);
        if (target == null) return null;
        this.stopSubscription(target);
        target.showLookName(viewer, false);
        target.releaseTeam(viewer);
        state.targets.remove(entityId);
        final var display = target.display;
        target.display = null;
        if (DebugLog.on()) {
            DebugLog.log("untrack", DebugLog.who(viewer) + " entity=" + entityId + " owner=" + target.ownerId
                    + " display=" + (display != null));
        }
        if (state.selfDisguise == target) {
            state.selfDisguise = null;
            this.restoreOwnTag(viewer);
        }
        return display;
    }

    /**
     * Shows the own tag above the player's real entity again once their own disguise is gone.
     * Runs after the removal being handled is written: the removal also carries the ID of the
     * display the disguise wore, which the own tag shares, and would remove a display spawned now.
     */
    private void restoreOwnTag(Channel viewer) {
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(viewer);
        if (user == null) return;
        final int entityId = user.getEntityId();
        viewer.eventLoop().execute(() -> {
            final var self = this.tracked(viewer, entityId);
            if (!viewer.isActive() || self == null) return;
            this.refreshTarget(viewer, entityId, self, this.plugin.configValues());
            viewer.flush();
        });
    }

    /**
     * Checks tracking in the recipient's EventLoop before decoding entity data.
     */
    public boolean isTracked(@NotNull Channel viewer, int entityId) {
        final var state = ChannelState.get(viewer);
        return state != null && state.targets.containsKey(entityId);
    }

    /**
     * Checks in the recipient's EventLoop whether the entity is a tracked disguise, whose
     * native packets LibsDisguises cancels and replaces.
     */
    public boolean isDisguised(@NotNull Channel viewer, int entityId) {
        final var target = this.tracked(viewer, entityId);
        return target != null && target.disguised;
    }

    /**
     * Removes all displays, teams and our objective in the viewer's EventLoop, then removes
     * the connection's state. Players return to their source teams. Without that state delayed
     * attachments cannot reuse these entries, and the channel keeps no object of this class
     * loader. Repeated calls are no-ops.
     */
    public void clear(@NotNull Channel viewer) {
        final var state = ChannelState.get(viewer);
        if (DebugLog.on()) {
            int displays = 0;
            if (state != null) {
                for (final var target : state.targets.values()) if (target.display != null) displays++;
            }
            DebugLog.log("clear", DebugLog.who(viewer) + (state == null ? " no state"
                    : " displays=" + displays + " tracked=" + state.targets.size()));
        }
        if (state == null) return;
        try {
            for (final var target : state.targets.values()) {
                this.stopSubscription(target);
                target.destroyDisplay(viewer);
                // Disguises stay after the plugin goes, with their names as LibsDisguises shows them.
                if (target.disguised) target.showLookName(viewer, true);
            }
            state.targets.clear();
            state.teams.clear();
            if (state.belowName != null) LegacyRenderer.destroyBelowName(viewer);
        } finally {
            // Whatever failed, the removals written so far must reach the client.
            ChannelState.discard(viewer);
            viewer.flush();
        }
    }

    private void ensureBelowName(Channel viewer, ConfigValues config) {
        final var state = ChannelState.of(viewer, this);
        final var previous = state.belowName;
        final var label = config.belowNameChar();
        if (previous == null) LegacyRenderer.createBelowName(viewer, label);
        else if (!previous.equals(label)) LegacyRenderer.updateBelowName(viewer, label);
        else return;
        state.belowName = label;
    }

    /** Shows a tag through the target's team, taking the player's team on first use. */
    private void renderTeam(Channel viewer, TrackedPlayer target, String playerName,
                            @Nullable LegacyTag definition, NamedTextColor fallbackColor,
                            @Nullable Component prefix, @Nullable Component suffix, boolean visible) {
        if (target.team == null) target.team = ChannelState.of(viewer, this).teams.hold(playerName);
        target.team.show(definition, fallbackColor, prefix, suffix, visible);
    }

    /**
     * Restores the recipient's own tracking entry after a position packet.
     * Recreates its permitted tag after a possible world change, once its Bukkit player
     * is available. Runs in its EventLoop and preserves flags across ordinary teleports.
     * The tag above the player's own disguise is recreated the same way; it reattaches when
     * LibsDisguises sends the disguise again.
     */
    public void positionSelf(@NotNull Channel viewer, int entityId, @NotNull UUID ownerId, @NotNull ConfigValues config) {
        final var self = this.getOrCreate(viewer, entityId, ownerId, false);
        self.dead = false;
        this.stopSubscription(self);
        self.destroyDisplay(viewer);
        this.refreshTarget(viewer, entityId, self, config);
        final var disguise = ChannelState.of(viewer, this).selfDisguise;
        if (disguise != null) {
            this.stopSubscription(disguise);
            disguise.destroyDisplay(viewer);
            this.refreshTarget(viewer, this.disguises.selfDisguiseId(), disguise, config);
        }
    }

    /**
     * Marks an already tracked player as dead in the recipient's EventLoop.
     * Death preserves tracking; a subsequent spawn resets the flag.
     */
    public void markDead(@NotNull Channel viewer, int entityId) {
        final var target = this.tracked(viewer, entityId);
        if (target == null) return;
        target.dead = true;
        this.stopSubscription(target);
        target.hideTag(viewer);
    }

    /**
     * Applies partial metadata in the recipient's EventLoop.
     * Null values leave the corresponding native state unchanged.
     */
    public void updateMetadata(@NotNull Channel viewer, int entityId,
                               @Nullable Boolean invisible, @Nullable Boolean sneaking, @NotNull ConfigValues config) {
        final var target = this.tracked(viewer, entityId);
        if (target == null) return;
        if (sneaking != null) target.sneaking = sneaking;
        if (invisible != null && target.invisible != invisible) {
            // A spectator viewer sees invisible players, so only a changed verdict needs a new selection.
            final boolean rendered = this.canRender(viewer, target, config);
            target.invisible = invisible;
            if (rendered != this.canRender(viewer, target, config)) this.refreshTarget(viewer, entityId, target, config);
        }
        // A pending selection returns before hiding, so an invisible target is hidden here as well.
        if (target.invisible && !this.canRender(viewer, target, config)) target.hideTag(viewer);
        else if (target.display != null && sneaking != null) target.display.updateSneaking(viewer, target.sneaking);
    }

    /**
     * Records passengers excluding our tag, then returns the outgoing passenger list.
     * The input array is never modified. The handler replaces it only when necessary.
     * Runs in the recipient's EventLoop and respects hide-tag-when-has-passenger.
     */
    public int @NotNull [] updatePassengers(@NotNull Channel viewer, int entityId, int @NotNull [] passengers, @NotNull ConfigValues config) {
        final var target = this.tracked(viewer, entityId);
        if (target == null) return passengers;
        final var previousDisplay = target.display;
        final int[] nativePassengers = previousDisplay == null ? passengers
                : withoutPassenger(passengers, previousDisplay.entityId());
        final boolean passengersChanged = !Arrays.equals(target.passengers, nativePassengers);
        if (passengersChanged) {
            target.passengers = nativePassengers.length == 0 ? IntArrays.EMPTY_ARRAY
                    : nativePassengers == passengers ? nativePassengers.clone() : nativePassengers;
        }
        if (passengersChanged) this.refreshTarget(viewer, entityId, target, config);
        if (!this.canRender(viewer, target, config)) {
            target.hideTag(viewer);
            return nativePassengers;
        }
        // Selection may have removed the display; use the state that survived refreshTarget.
        final var display = target.display;
        if (display == null || !display.isAttached()) return nativePassengers;
        if (nativePassengers != passengers) return passengers;
        final int[] attached = Arrays.copyOf(passengers, passengers.length + 1);
        attached[passengers.length] = display.entityId();
        return attached;
    }

    /**
     * Records an advertised game mode and refreshes matching tracked players in the
     * recipient's EventLoop. Profile additions/removals do not affect tag visibility.
     * The last advertised mode survives native despawn and profile refreshes.
     * Only players whose visibility verdict may change are refreshed: a spectator also sees
     * invisible and spectator players, so a change of the recipient's own mode refreshes
     * those and itself, while other players' modes do not matter to a spectator recipient.
     *
     * @param viewer   the recipient's connection
     * @param viewerId the recipient's own profile ID, or null when not known yet
     * @param ownerId  the profile whose game mode is advertised
     */
    public void updateSpectator(@NotNull Channel viewer, @Nullable UUID viewerId, @NotNull UUID ownerId,
                                boolean spectator, @NotNull ConfigValues config) {
        final boolean modeChanged = this.setSpectatorProfile(viewer, ownerId, spectator);
        final boolean self = ownerId.equals(viewerId);
        final var state = self && spectator ? ChannelState.of(viewer, this) : ChannelState.get(viewer);
        if (state == null) return;
        final boolean viewerChanged = self && (state.spectatorSelf != null) != spectator;
        if (self) state.spectatorSelf = spectator ? ownerId : null;
        if (!viewerChanged && (!modeChanged || state.spectatorSelf != null)) return;
        final var spectators = state.spectators;
        final var iterator = Int2ObjectMaps.fastIterator(state.targets);
        while (iterator.hasNext()) {
            final var entry = iterator.next();
            final var target = entry.getValue();
            if (!target.ownerId.equals(ownerId) && (!viewerChanged || !target.invisible
                    && (spectators == null || !spectators.contains(target.ownerId)))) continue;
            this.refreshTarget(viewer, entry.getIntKey(), target, config);
        }
    }

    /**
     * Records a source team change in the recipient's EventLoop, after the packet without player
     * entries was written; see {@link ClientTeams}.
     *
     * @param info    the team's properties for CREATE and UPDATE; ignored by other modes
     * @param players the player entries of the packet
     */
    public void updateTeam(@NotNull Channel viewer, @NotNull String name, @NotNull TeamMode mode,
                           @Nullable ScoreBoardTeamInfo info, @NotNull Collection<String> players) {
        ChannelState.of(viewer, this).teams.updateSource(name, mode, info, players);
    }

    /**
     * Returns the info to send instead of a source team's own, in the recipient's EventLoop: a
     * team that shows the name of a disguise with our tag above it hides that name.
     *
     * @param name the source team
     * @param info the info the server sent, or null for modes without one
     * @return the replacement, or null when the packet may pass as it is
     */
    public @Nullable ScoreBoardTeamInfo hiddenTeamInfo(@NotNull Channel viewer, @NotNull String name,
                                                       @Nullable ScoreBoardTeamInfo info) {
        final var state = ChannelState.get(viewer);
        return state == null ? null : state.teams.hiddenInfo(name, info);
    }

    /**
     * Gives profiles added to the recipient's tab list a team each, in its EventLoop.
     *
     * @param profileIds  the added profiles
     * @param playerNames their names, in the same order; only names the team handler treats as
     *                    players
     */
    public void list(@NotNull Channel viewer, @NotNull UUID @NotNull [] profileIds, @NotNull String @NotNull [] playerNames) {
        final var teams = ChannelState.of(viewer, this).teams;
        for (int i = 0; i < profileIds.length; i++) teams.list(profileIds[i], playerNames[i]);
    }

    /**
     * Removes the teams of profiles removed from the recipient's tab list, in its EventLoop.
     * A team that a tag still uses stays until the tag ends.
     */
    public void unlist(@NotNull Channel viewer, @NotNull Collection<UUID> profileIds) {
        final var state = ChannelState.get(viewer);
        if (state == null) return;
        for (final var profileId : profileIds) state.teams.unlist(profileId);
    }

    /**
     * Reconciles published conditions and applies new frames in one viewer-EventLoop pass.
     * No conditions or text providers run here; the ticker publishes their immutable results.
     */
    void checkUpdates(ChannelState state) {
        final var channel = state.channel;
        if (this.ticker.isClosing() || !channel.isActive() || ChannelState.get(channel) != state) return;
        final var config = this.plugin.configValues();
        final var viewer = state.viewerSnapshot;
        final var iterator = Int2ObjectMaps.fastIterator(state.targets);
        while (iterator.hasNext()) {
            final var entry = iterator.next();
            final var target = entry.getValue();
            try {
                final var owner = target.ownerState == null ? null : target.ownerState.ownerSnapshot;
                if (viewer != target.seenViewer || owner != target.seenOwner) {
                    target.seenViewer = viewer;
                    target.seenOwner = owner;
                    this.reselect(channel, entry.getIntKey(), target, viewer, owner, config);
                }
                final var subscription = target.subscription;
                if (subscription == null || subscription.config != config) continue;
                final var frame = subscription.latest;
                if (frame == null || frame == subscription.applied) continue;
                if (this.apply(subscription, target, frame, config)) subscription.applied = frame;
            } catch (RuntimeException failure) {
                this.plugin.getLogger().log(Level.WARNING, "Failed to apply tag update", failure);
            }
        }
        // One system call for the whole pass; no native packet follows to carry these.
        channel.flush();
    }

    /**
     * Selects a tag at a render trigger such as spawn, visibility or passenger changes. Conditions
     * are evaluated now, not taken from a snapshot, so the choice matches this moment. Players that
     * are not available yet stay pending and are retried from this EventLoop.
     */
    private void refreshTarget(Channel channel, int entityId, TrackedPlayer target, ConfigValues config) {
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(channel);
        final var owner = Bukkit.getPlayer(target.ownerId);
        // LibsDisguises confirmed a disguise when it was tracked; the own one has an ID of its own.
        if (owner != null && owner.getEntityId() != entityId && !target.disguised) {
            // Packet-only copies may reuse a real player's UUID, but not their entity ID.
            target.pendingSelection = false;
            target.ownerState = null;
            target.identity = null;
            this.stopSubscription(target);
            target.hideTag(channel);
            return;
        }
        // A player disguise shows the tag selected for the player it looks like. While that player
        // is offline, the tag is selected for the owner, as no conditions can be checked for them;
        // either way its placeholders show that player apart from the wearer's ones.
        var shown = owner;
        final var lookName = lookName(target, config);
        if (lookName != null) {
            final var lookalike = Bukkit.getPlayerExact(lookName);
            if (lookalike != null) shown = lookalike;
        }
        if (DebugLog.on() && target.disguised) {
            DebugLog.log("disguise", DebugLog.who(channel) + " select entity=" + entityId + " owner="
                    + (owner == null ? "none" : owner.getName()) + " look=" + target.look
                    + " shown=" + (shown == null ? "none" : shown.getName()));
        }
        final var viewer = user == null || user.getUUID() == null ? null : Bukkit.getPlayer(user.getUUID());
        final var ownerChannel = owner == null ? null : (Channel) PacketEvents.getAPI().getPlayerManager().getChannel(owner);
        final var shownChannel = shown == owner ? ownerChannel : (Channel) PacketEvents.getAPI().getPlayerManager().getChannel(shown);
        target.pendingSelection = viewer == null || !isConnected(ownerChannel, target.ownerId)
                || !isConnected(shownChannel, shown.getUniqueId());
        if (target.pendingSelection) {
            this.scheduleRetry(channel);
            return;
        }
        target.identity = ChannelState.of(ownerChannel, this);
        target.ownerState = shown == owner ? target.identity : ChannelState.of(shownChannel, this);
        final var viewerState = ChannelState.get(channel);
        target.seenViewer = viewerState == null ? null : viewerState.viewerSnapshot;
        target.seenOwner = target.ownerState.ownerSnapshot;
        TagEntry entry = null;
        if (this.canRender(channel, target, config)
                && (viewer != owner || viewer.hasPermission("moderntags.see.own"))) {
            entry = config.selector().select(shown, viewer, user.getClientVersion());
        }
        this.applySelection(channel, entityId, target, entry, viewer.getUniqueId(), user.getClientVersion(), config);
    }

    /** Whether the player's connection is open and already known to PacketEvents as theirs. */
    private static boolean isConnected(@Nullable Channel channel, UUID playerId) {
        if (channel == null || !channel.isActive()) return false;
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(channel);
        return user != null && playerId.equals(user.getUUID());
    }

    /**
     * Selects a tag from published snapshots after a condition pass changed them. The first group
     * in the owner's eligible list that offers this viewer an entry wins, as in the selector.
     */
    private void reselect(Channel channel, int entityId, TrackedPlayer target,
                          ChannelState.ViewerSnapshot viewer, ChannelState.OwnerSnapshot owner, ConfigValues config) {
        if (viewer == null || owner == null || viewer.config() != config || owner.config() != config) return;
        TagEntry entry = null;
        if (this.canRender(channel, target, config)
                && (viewer.seesOwn() || !viewer.viewerId().equals(target.ownerId))) {
            for (final var group : owner.eligible()) {
                entry = viewer.entries().get(group);
                if (entry != null) break;
            }
        }
        this.applySelection(channel, entityId, target, entry, viewer.viewerId(), viewer.version(), config);
    }

    /** Hides the tag when nothing is selected; otherwise keeps or replaces the subscription for the chosen entry. */
    private void applySelection(Channel channel, int entityId, TrackedPlayer target, TagEntry entry,
                                UUID viewerId, ClientVersion version, ConfigValues config) {
        final boolean modern = version.isNewerThanOrEquals(ClientVersion.V_1_19_4);
        // A legacy tag is shown in the player's name, which a disguise replaces.
        if (entry == null || target.disguised && !modern) {
            this.stopSubscription(target);
            target.hideTag(channel);
            return;
        }
        final Object definition = modern ? entry.modern() : entry.legacy();
        final var lookName = lookName(target, config);
        final var current = target.subscription;
        if (current != null && current.config == config && current.definition == definition
                && Objects.equals(current.lookName, lookName)) return;
        this.stopSubscription(target);
        // The owner's connection keeps the source, also for a tag that shows another player.
        target.subscription = new RenderTicker.Subscription(ChannelState.of(channel, this), target.identity,
                entityId, target.ownerId, lookName, viewerId, config, definition);
        this.ticker.subscribe(target.subscription);
    }

    /** The name of the player whose tag a player disguise shows, or null when the owner's own is shown. */
    private static @Nullable String lookName(TrackedPlayer target, ConfigValues config) {
        return target.look != null && config.fakePlayerDisguiseTags() ? target.look.name() : null;
    }

    /** Schedules one retry of pending selections, replacing per-tick polling. */
    private void scheduleRetry(Channel channel) {
        final var state = ChannelState.get(channel);
        if (state == null || state.retrying) return;
        state.retrying = true;
        try {
            channel.eventLoop().schedule(() -> this.retryPending(channel), 50, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            state.retrying = false;
        }
    }

    private void retryPending(Channel channel) {
        final var state = ChannelState.get(channel);
        if (state == null) return;
        state.retrying = false;
        if (!channel.isActive()) return;
        final var config = this.plugin.configValues();
        for (final var entry : state.targets.int2ObjectEntrySet()) {
            if (entry.getValue().pendingSelection) {
                this.refreshTarget(channel, entry.getIntKey(), entry.getValue(), config);
            }
        }
        channel.flush();
    }

    private void stopSubscription(TrackedPlayer target) {
        if (target.subscription == null) return;
        this.ticker.unsubscribe(target.subscription);
        target.subscription = null;
    }

    /**
     * Applies a prepared result to the current subscription in the viewer's EventLoop.
     * Returns false when no display could be created, so the frame is not recorded as applied.
     */
    private boolean apply(RenderTicker.Subscription subscription, TrackedPlayer target,
                          RenderTicker.Frame frame, ConfigValues config) {
        final var channel = subscription.viewer.channel;
        if (!this.canRender(channel, target, config)) {
            this.stopSubscription(target);
            target.hideTag(channel);
            return false;
        }
        if (subscription.definition instanceof ModernTag modern) {
            return this.renderModern(subscription, target, config.modernFrames(modern).get(frame.index()),
                    frame.encodedText());
        }
        return this.renderLegacy(subscription, target, (LegacyTag) subscription.definition, frame);
    }

    /**
     * Shows or updates the modern tag of a verified, renderable target in the viewer's EventLoop.
     * The tag identity and spawn position are needed only when the display is created.
     */
    private boolean renderModern(RenderTicker.Subscription subscription, TrackedPlayer target,
                                 CompiledFrame frame, byte[] text) {
        final var channel = subscription.viewer.channel;
        final byte opacity = frame.opacity(target.sneaking);
        if (target.display != null) {
            target.display.update(channel, frame, text, opacity);
            return true;
        }
        // The tag stands on the owner's entity even when it shows another player's tag.
        final var owner = Bukkit.getPlayer(target.ownerId);
        final var identity = target.identity;
        if (owner == null || identity == null) return false;
        if (!target.disguised) {
            this.renderTeam(channel, target,
                    target.team == null ? owner.getName() : target.team.playerName(),
                    null, NamedTextColor.WHITE, null, null, false);
        } else {
            this.hideLookName(channel, target);
        }
        // Only Spigot needs a Location; Paper reads the coordinates directly.
        final var location = PaperApi.ENTITY_COORDINATES ? null : owner.getLocation();
        final double x = location == null ? owner.getX() : location.getX();
        final double y = location == null ? owner.getY() : location.getY();
        final double z = location == null ? owner.getZ() : location.getZ();
        target.display = new ModernDisplay(channel, identity.tagEntityId, identity.tagUniqueId,
                x, y + 1.8, z, frame, text, opacity);
        if (DebugLog.on()) {
            DebugLog.log("display", DebugLog.who(channel) + " spawn tag=" + identity.tagEntityId + " on entity="
                    + subscription.entityId + " owner=" + owner.getName() + " look=" + subscription.lookName);
        }
        // This pass runs after the owner's native spawn was written, so the client knows it.
        target.display.attach(channel, subscription.entityId, target.passengers);
        return true;
    }

    /**
     * Returns whether the entity names a player disguise that our tag covers for the viewer,
     * so that its spawn must not reach the viewer.
     *
     * @param viewer   the recipient's connection
     * @param entityId the spawned entity
     * @return true when LibsDisguises spawns a name our tag replaces
     */
    public boolean isHiddenName(@NotNull Channel viewer, int entityId) {
        final var state = ChannelState.get(viewer);
        return state != null && state.hiddenNameEntities != null && state.hiddenNameEntities.contains(entityId);
    }

    /**
     * Hides the name a player disguise shows under our tag. LibsDisguises shows it through a team
     * of its own, whose name tags are hidden for this viewer, or as the profile name, whose team
     * the tag then takes like a player's. Mob disguises keep their names: LibsDisguises sends
     * their data past the packet listeners.
     */
    private void hideLookName(Channel viewer, TrackedPlayer target) {
        final var look = target.look;
        if (look == null) return;
        if (look.nameTeam() != null) {
            if (!target.lookHidden) {
                ChannelState.of(viewer, this).teams.hideSource(look.nameTeam());
                target.lookHidden = true;
            }
        } else if (look.nameEntry() != null && UpdateTeamHandler.isPlayer(look.nameEntry())) {
            this.renderTeam(viewer, target, look.nameEntry(), null, NamedTextColor.WHITE, null, null, false);
        }
        // PlayerNames ARMORSTANDS and TEXT_DISPLAY: LibsDisguises sends these entities with the
        // disguise past the listeners and again a tick later through them, so the ones already
        // sent are removed and later spawns cancelled; they are asked for again when the tag goes.
        if (look.nameEntities().isEmpty() || target.restoreNameEntities != null) return;
        final var state = ChannelState.of(viewer, this);
        if (state.hiddenNameEntities == null) state.hiddenNameEntities = new IntOpenHashSet(4);
        state.hiddenNameEntities.addAll(look.nameEntities());
        if (DebugLog.on()) {
            DebugLog.log("disguise", DebugLog.who(viewer) + " hide name entities=" + look.nameEntities()
                    + " owner=" + target.ownerId);
        }
        PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer,
                new WrapperPlayServerDestroyEntities(look.nameEntities().toIntArray()));
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(viewer);
        final var viewerId = user == null ? null : user.getUUID();
        final var ownerId = target.ownerId;
        final var hook = this.disguises;
        target.restoreNameEntities = () -> {
            final var viewerPlayer = viewerId == null ? null : Bukkit.getPlayer(viewerId);
            final var owner = Bukkit.getPlayer(ownerId);
            if (hook != null && viewerPlayer != null && owner != null) hook.resendNames(viewerPlayer, owner);
        };
    }

    /**
     * Applies the legacy team and below-name score of a verified, renderable target in the
     * viewer's EventLoop, reusing the hiding team when switching from a modern tag.
     */
    private boolean renderLegacy(RenderTicker.Subscription subscription, TrackedPlayer target,
                                 LegacyTag definition, RenderTicker.Frame frame) {
        final var channel = subscription.viewer.channel;
        final String playerName;
        if (target.team != null) {
            playerName = target.team.playerName();
        } else {
            final var owner = Bukkit.getPlayer(subscription.ownerId);
            if (owner == null || target.ownerState == null) return false;
            playerName = owner.getName();
        }
        target.destroyDisplay(channel);
        this.renderTeam(channel, target, playerName, definition,
                definition.frames().get(frame.index()).nameColor(), frame.text(), frame.suffix(), true);
        this.ensureBelowName(channel, subscription.config);
        target.team.updateScore(frame.score());
        return true;
    }

    private TrackedPlayer tracked(Channel viewer, int entityId) {
        final var state = ChannelState.get(viewer);
        return state == null ? null : state.targets.get(entityId);
    }

    /**
     * Whether the target's tag may be shown to this viewer. As in vanilla, a spectator viewer
     * sees invisible and spectator players with their tags; other viewers see neither. A
     * spectator's own tag stays hidden: it would follow the camera while spectating someone.
     * A disguise shows the tag only when the configuration asks for it.
     */
    private boolean canRender(Channel viewer, TrackedPlayer target, ConfigValues config) {
        if (target.dead || config.hideTagWhenHasPassenger() && target.passengers.length != 0) return false;
        if (target.disguised && !config.showTagsAboveDisguises()) return false;
        final var state = ChannelState.get(viewer);
        if (state == null) return !target.invisible;
        // While the player sees their own disguise, their own tag is above it instead.
        if (state.selfDisguise != null && !target.disguised && target.identity == state) return false;
        if (state.spectatorSelf != null) return !target.ownerId.equals(state.spectatorSelf);
        return !target.invisible && (state.spectators == null || !state.spectators.contains(target.ownerId));
    }

    /**
     * Reattaches a surviving display once the native spawn being handled has been written.
     * Packets written now would reach the client before the spawn, which ignores passengers
     * of an entity it does not know; a task queued now runs right after that write.
     */
    private void attachAfterSpawn(Channel viewer, int ownerEntityId, TrackedPlayer target, ConfigValues config) {
        final var display = target.display;
        viewer.eventLoop().execute(() -> {
            if (!viewer.isActive() || this.tracked(viewer, ownerEntityId) != target || target.display != display) return;
            if (!this.canRender(viewer, target, config)) {
                this.stopSubscription(target);
                target.destroyDisplay(viewer);
            } else {
                display.attach(viewer, ownerEntityId, target.passengers);
            }
            viewer.flush();
        });
    }

    private static int[] withoutPassenger(int[] passengers, int entityId) {
        int count = 0;
        for (final int passenger : passengers) {
            if (passenger != entityId) count++;
        }
        if (count == passengers.length) return passengers;
        if (count == 0) return IntArrays.EMPTY_ARRAY;
        final int[] filtered = new int[count];
        int index = 0;
        for (final int passenger : passengers) {
            if (passenger != entityId) filtered[index++] = passenger;
        }
        return filtered;
    }

    /** Records the advertised mode and returns whether it differs from the previous one. */
    private boolean setSpectatorProfile(Channel viewer, UUID ownerId, boolean spectator) {
        final var state = spectator ? ChannelState.of(viewer, this) : ChannelState.get(viewer);
        if (state == null) return false;
        if (spectator) {
            if (state.spectators == null) state.spectators = new ObjectOpenHashSet<>();
            return state.spectators.add(ownerId);
        }
        return state.spectators != null && state.spectators.remove(ownerId);
    }

    private TrackedPlayer getOrCreate(Channel viewer, int entityId, UUID ownerId, boolean disguised) {
        final var state = ChannelState.of(viewer, this);
        final var targets = state.targets;
        if (targets.isEmpty()) this.ticker.watch(state);
        final var target = targets.get(entityId);
        if (target != null && target.ownerId.equals(ownerId) && target.disguised == disguised) return target;
        if (target != null) {
            this.stopSubscription(target);
            target.destroyDisplay(viewer);
            target.showLookName(viewer, false);
            target.releaseTeam(viewer);
        }
        final var created = new TrackedPlayer(ownerId, disguised);
        targets.put(entityId, created);
        return created;
    }

    static final class TrackedPlayer {

        private final UUID ownerId;
        /** Whether the entity is a LibsDisguises disguise of the owner rather than the owner's player entity. */
        private final boolean disguised;
        private boolean dead;
        private boolean invisible;
        private boolean sneaking;
        private int[] passengers = IntArrays.EMPTY_ARRAY;
        private ModernDisplay display;
        /** The player's team while this target's tag uses it. */
        private ClientTeams.Team team;
        private RenderTicker.Subscription subscription;
        private boolean pendingSelection = true;
        /** How a player disguise names its wearer, or null for players and other disguises. */
        private LibsDisguisesHook.PlayerLook look;
        /** Whether the team of {@link #look} hides its names for this viewer. */
        private boolean lookHidden;
        /** Sends the name entities of {@link #look} again, set while they are removed for this viewer. */
        private Runnable restoreNameEntities;
        /** Connection state of the owner, whose entity carries the tag and whose tag entity it uses. */
        private ChannelState identity;
        /**
         * Connection state of the player whose tag is shown, resolved by the last trigger-time
         * selection: the owner, or the player a player disguise looks like.
         */
        private ChannelState ownerState;
        /** Snapshots the current selection was reconciled with; a different published one means reselect. */
        private ChannelState.OwnerSnapshot seenOwner;
        private ChannelState.ViewerSnapshot seenViewer;

        private TrackedPlayer(UUID ownerId, boolean disguised) {
            this.ownerId = ownerId;
            this.disguised = disguised;
        }

        private void destroyDisplay(Channel viewer) {
            if (this.display == null) return;
            if (DebugLog.on()) DebugLog.log("display", DebugLog.who(viewer) + " destroy tag of owner=" + this.ownerId);
            this.display.destroy(viewer);
            this.display = null;
        }

        private void hideTag(Channel viewer) {
            this.destroyDisplay(viewer);
            if (this.disguised) {
                this.showLookName(viewer, true);
            } else if (this.team != null) {
                this.team.hide();
            }
        }

        /**
         * Shows the name of a player disguise again, which our tag no longer covers.
         *
         * @param entities whether to ask for the name entities again; not when the disguise goes,
         *                 since LibsDisguises then removes or replaces them itself
         */
        private void showLookName(Channel viewer, boolean entities) {
            if (this.lookHidden) {
                final var state = ChannelState.get(viewer);
                if (state != null) state.teams.showSource(this.look.nameTeam());
                this.lookHidden = false;
            }
            if (this.restoreNameEntities != null) {
                final var state = ChannelState.get(viewer);
                if (state != null && state.hiddenNameEntities != null) {
                    state.hiddenNameEntities.removeAll(this.look.nameEntities());
                }
                if (DebugLog.on()) {
                    DebugLog.log("disguise", DebugLog.who(viewer) + " show name entities=" + this.look.nameEntities()
                            + " resend=" + entities + " owner=" + this.ownerId);
                }
                if (entities) this.restoreNameEntities.run();
                this.restoreNameEntities = null;
            }
            // A disguise holds a team only for the profile name of its look.
            if (this.disguised) this.releaseTeam(viewer);
        }

        /** Gives the player's team back: it returns to the source team's look, or goes when unlisted. */
        private void releaseTeam(Channel viewer) {
            if (this.team == null) return;
            final var state = ChannelState.get(viewer);
            if (state != null) state.teams.release(this.team);
            this.team = null;
        }
    }
}
