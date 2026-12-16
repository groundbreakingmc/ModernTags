package com.github.groundbreakingmc.moderntags.listener;

import com.github.groundbreakingmc.moderntags.ModernTags;
import com.github.groundbreakingmc.moderntags.hook.LibsDisguisesHook;
import com.github.groundbreakingmc.moderntags.listener.handler.clientbound.UpdateTeamHandler;
import com.github.groundbreakingmc.moderntags.render.TagManager;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.CollisionRule;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.NameTagVisibility;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.OptionData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.ScoreBoardTeamInfo;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.TeamMode;
import io.netty.channel.Channel;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

/**
 * Takes over players who are already online when the plugin is enabled on a running server.
 *
 * <p>Their clients already know each other's entities, teams and game modes, and no packet
 * repeats them. This class reads that state from Bukkit on the server thread and gives it to the
 * tag manager in each viewer's EventLoop, the way the packet handlers would have given it.
 *
 * <p>Bukkit knows only the teams of a player's Bukkit scoreboard. Teams that plugins send as
 * packets stay unknown until they are sent again, so until then players of those teams get our
 * team without their team's color and tab list position. TAB is asked to send them again by
 * {@link com.github.groundbreakingmc.moderntags.hook.TabHook}.
 */
public final class OnlinePlayers {

    /** {@code Entity#getTrackedBy()}, which Bukkit has since 1.20.2. */
    private static final boolean TRACKED_BY = hasTrackedBy();

    private OnlinePlayers() {
    }

    /**
     * Tracks every online player for every viewer that sees them, including the viewer's own tag.
     * Call it on the server thread after the packet listener is registered, so nothing sent
     * after this snapshot is missed.
     *
     * @param plugin    the plugin that publishes the configuration
     * @param tags      the tag manager the packet handlers report to
     * @param disguises LibsDisguises when it is enabled, otherwise null
     */
    public static void track(@NotNull ModernTags plugin, @NotNull TagManager tags,
                             @Nullable LibsDisguisesHook disguises) {
        final var online = Bukkit.getOnlinePlayers();
        if (online.isEmpty()) return;
        if (!TRACKED_BY) {
            plugin.getLogger().info("This server cannot tell which players see each other: players who are "
                    + "already online get their tags once they come into view again.");
        }
        final var spectators = new ArrayList<UUID>();
        for (final var player : online) {
            if (player.getGameMode() == GameMode.SPECTATOR) spectators.add(player.getUniqueId());
        }
        for (final var viewer : online) {
            final var channel = (Channel) PacketEvents.getAPI().getPlayerManager().getChannel(viewer);
            if (channel == null) continue;
            final var teams = sourceTeams(viewer.getScoreboard());
            final var listedIds = new ArrayList<UUID>();
            final var listedNames = new ArrayList<String>();
            for (final var player : online) {
                // The server lists exactly the players the viewer can see.
                if (!viewer.canSee(player) || !UpdateTeamHandler.isPlayer(player.getName())) continue;
                listedIds.add(player.getUniqueId());
                listedNames.add(player.getName());
            }
            final var listed = new Listed(listedIds.toArray(UUID[]::new), listedNames.toArray(String[]::new));
            final var targets = new ArrayList<Target>();
            targets.add(Target.of(viewer, disguises != null && disguises.seesSelfDisguise(viewer)));
            if (TRACKED_BY) {
                for (final var owner : online) {
                    if (owner == viewer || !owner.getTrackedBy().contains(viewer)) continue;
                    targets.add(Target.of(owner, disguises != null && disguises.seesDisguise(viewer, owner)));
                }
            }
            final var viewerId = viewer.getUniqueId();
            try {
                channel.eventLoop().execute(() -> apply(plugin, tags, channel, viewerId, teams, listed, spectators, targets));
            } catch (RejectedExecutionException ignored) {
                // A closed connection has nothing to show.
            }
        }
    }

    private static void apply(ModernTags plugin, TagManager tags, Channel channel, UUID viewerId,
                              List<SourceTeam> teams, Listed listed, List<UUID> spectators, List<Target> targets) {
        if (!channel.isActive()) return;
        final var config = plugin.configValues();
        // Source teams first, so the listed players' teams are named after them from the start.
        for (final var team : teams) {
            tags.updateTeam(channel, team.name, TeamMode.CREATE, team.info, team.players);
        }
        tags.list(channel, listed.profileIds, listed.names);
        for (final var spectator : spectators) {
            tags.updateSpectator(channel, viewerId, spectator, true, config);
        }
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(channel);
        // As in the metadata handler: older clients hide the names of invisible players themselves.
        final boolean metadata = user != null && user.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_19_4);
        for (final var target : targets) {
            if (target.ownerId.equals(viewerId)) {
                tags.positionSelf(channel, target.entityId, target.ownerId, config);
            } else if (!target.disguised) {
                tags.track(channel, target.entityId, target.ownerId, config);
            }
            if (target.disguised) tags.trackDisguise(channel, target.entityId, target.ownerId, config);
            if (target.dead) {
                tags.markDead(channel, target.entityId);
                continue;
            }
            if (metadata) tags.updateMetadata(channel, target.entityId, target.invisible, target.sneaking, config);
            tags.updatePassengers(channel, target.entityId, target.passengers, config);
        }
        channel.flush();
    }

    /**
     * Returns the teams of the scoreboard as the server sent them, with the entries the team
     * handler treats as players.
     */
    @SuppressWarnings("deprecation") // Paper deprecates the legacy getters, Spigot has no others.
    private static List<SourceTeam> sourceTeams(Scoreboard scoreboard) {
        final var legacy = LegacyComponentSerializer.legacySection();
        final var teams = new ArrayList<SourceTeam>();
        for (final var team : scoreboard.getTeams()) {
            final var players = new ArrayList<String>();
            for (final var entry : team.getEntries()) {
                if (UpdateTeamHandler.isPlayer(entry)) players.add(entry);
            }
            final var color = team.getColor().isColor()
                    ? NamedTextColor.NAMES.value(team.getColor().name().toLowerCase(Locale.ROOT)) : null;
            // Bukkit names the statuses after who keeps the option, the protocol after who loses it.
            final var visibility = switch (team.getOption(Team.Option.NAME_TAG_VISIBILITY)) {
                case ALWAYS -> NameTagVisibility.ALWAYS;
                case NEVER -> NameTagVisibility.NEVER;
                case FOR_OTHER_TEAMS -> NameTagVisibility.HIDE_FOR_OWN_TEAM;
                case FOR_OWN_TEAM -> NameTagVisibility.HIDE_FOR_OTHER_TEAMS;
            };
            final var collisionRule = switch (team.getOption(Team.Option.COLLISION_RULE)) {
                case ALWAYS -> CollisionRule.ALWAYS;
                case NEVER -> CollisionRule.NEVER;
                case FOR_OTHER_TEAMS -> CollisionRule.PUSH_OTHER_TEAMS;
                case FOR_OWN_TEAM -> CollisionRule.PUSH_OWN_TEAM;
            };
            final var options = team.allowFriendlyFire()
                    ? team.canSeeFriendlyInvisibles() ? OptionData.ALL : OptionData.FRIENDLY_FIRE
                    : team.canSeeFriendlyInvisibles() ? OptionData.FRIENDLY_CAN_SEE_INVISIBLE : OptionData.NONE;
            final var info = new ScoreBoardTeamInfo(legacy.deserialize(team.getDisplayName()),
                    legacy.deserialize(team.getPrefix()), legacy.deserialize(team.getSuffix()),
                    visibility, collisionRule, color, options);
            teams.add(new SourceTeam(team.getName(), info, players));
        }
        return teams;
    }

    private static boolean hasTrackedBy() {
        try {
            Entity.class.getMethod("getTrackedBy");
            return true;
        } catch (NoSuchMethodException ignored) {
            return false;
        }
    }

    private record SourceTeam(String name, ScoreBoardTeamInfo info, List<String> players) {
    }

    /** The profiles in a viewer's tab list, as parallel arrays. */
    private record Listed(UUID[] profileIds, String[] names) {
    }

    /** What a viewer's client knows about a player, read on the server thread. */
    private record Target(int entityId, UUID ownerId, boolean disguised, boolean dead,
                          boolean invisible, boolean sneaking, int[] passengers) {

        private static Target of(Player owner, boolean disguised) {
            final var passengers = owner.getPassengers();
            final int[] ids = new int[passengers.size()];
            for (int i = 0; i < ids.length; i++) ids[i] = passengers.get(i).getEntityId();
            return new Target(owner.getEntityId(), owner.getUniqueId(), disguised, owner.isDead(),
                    owner.isInvisible(), owner.getPose() == Pose.SNEAKING, ids);
        }
    }
}
