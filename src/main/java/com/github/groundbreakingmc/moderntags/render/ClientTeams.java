package com.github.groundbreakingmc.moderntags.render;

import com.github.groundbreakingmc.moderntags.config.model.LegacyTag;
import com.github.groundbreakingmc.moderntags.debug.DebugLog;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.CollisionRule;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.NameTagVisibility;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.OptionData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.ScoreBoardTeamInfo;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.TeamMode;
import io.netty.channel.Channel;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The scoreboard teams of player entries on one viewer's client. Viewer EventLoop only.
 *
 * <p>The client keeps one team per entry, and a foreign team that a player joins would take the
 * player out of ours and bring the vanilla name back. Player entries of foreign ("source") teams
 * therefore never reach the client; this class records them and gives every listed player a team
 * of ours instead. Our team copies the player's source team, so names, tab list prefixes and
 * colors look as the server meant them, and changes only what a tag needs: the name visibility,
 * and the text and color of a legacy tag.
 *
 * <p>The client sorts the tab list by the name of each player's team, so our team is named after
 * the source team (see {@link #teamName}). A player who is neither listed nor tagged, such as an
 * NPC removed from the tab list, has no team of ours; the client has them in their source team,
 * and membership changes of such players are sent here.
 */
final class ClientTeams {

    /** What the client applies to a player outside any team. */
    private static final ScoreBoardTeamInfo NO_TEAM = new ScoreBoardTeamInfo(Component.empty(),
            Component.empty(), Component.empty(), NameTagVisibility.ALWAYS, CollisionRule.ALWAYS, null, OptionData.NONE);
    /** Characters of the source team kept in a name for clients before 1.18; see {@link #teamName}. */
    private static final int SHORT_SOURCE = 7;

    private final Channel viewer;
    /** Last properties of each source team by name. Infos decoded from one broadcast are shared by all viewers. */
    private final Map<String, ScoreBoardTeamInfo> sources = new HashMap<>();
    /** Source team of each player entry. */
    private final Map<String, String> membership = new HashMap<>();
    /** Our team of each player entry. */
    private final Map<String, Team> teams = new HashMap<>();
    /** Names of the listed profiles, by profile ID. */
    private final Map<UUID, String> listed = new HashMap<>();
    /** Source teams whose names are hidden, with the number of tags that hide them. */
    private final Map<String, Integer> hiddenSources = new HashMap<>();
    /** Source of unique name endings for clients before 1.18. */
    private int nextId;

    ClientTeams(@NotNull Channel viewer) {
        this.viewer = viewer;
    }

    /** Gives a profile added to the tab list a team of ours. */
    void list(@NotNull UUID profileId, @NotNull String playerName) {
        final var previous = this.listed.put(profileId, playerName);
        if (playerName.equals(previous)) return;
        if (previous != null) this.unlisted(previous);
        final var team = this.team(playerName);
        team.listed++;
        if (DebugLog.on()) {
            DebugLog.log("list", DebugLog.who(this.viewer) + " profile=" + profileId + " name=" + playerName
                    + " team=" + DebugLog.text(team.name) + " source=" + DebugLog.text(team.source));
        }
    }

    /** Removes the team of a profile removed from the tab list, unless a tag still uses it. */
    void unlist(@NotNull UUID profileId) {
        final var playerName = this.listed.remove(profileId);
        if (DebugLog.on()) {
            DebugLog.log("unlist", DebugLog.who(this.viewer) + " profile=" + profileId + " name=" + playerName);
        }
        if (playerName != null) this.unlisted(playerName);
    }

    /**
     * Describes everything this viewer's client should have, and the tab-list order the client
     * computes from it, for the debug log.
     *
     * @param spectators the profiles the client shows as spectators, or null for none
     */
    @NotNull String describe(@Nullable Collection<UUID> spectators) {
        final var builder = new StringBuilder();
        builder.append("our teams (").append(this.teams.size()).append("):\n");
        for (final var team : this.teams.values()) {
            builder.append("  ").append(team.playerName).append(" -> ").append(DebugLog.text(team.name))
                    .append(" source=").append(DebugLog.text(team.source)).append(" listed=").append(team.listed)
                    .append(" held=").append(team.held).append(" visible=").append(team.visible)
                    .append(" sent=").append(DebugLog.text(team.sent)).append('\n');
        }
        builder.append("source teams (").append(this.sources.size()).append("):\n");
        for (final var source : this.sources.entrySet()) {
            builder.append("  ").append(DebugLog.text(source.getKey())).append(' ')
                    .append(DebugLog.text(source.getValue())).append(" players=");
            for (final var member : this.membership.entrySet()) {
                if (member.getValue().equals(source.getKey())) builder.append(member.getKey()).append(' ');
            }
            builder.append('\n');
        }
        builder.append("hidden source teams: ").append(this.hiddenSources).append('\n');
        // PlayerTabOverlay.PLAYER_COMPARATOR without the list order of 1.21.2+, which the packets show.
        final var order = new ArrayList<Map.Entry<UUID, String>>(this.listed.entrySet());
        order.sort(Comparator
                .<Map.Entry<UUID, String>>comparingInt(entry -> spectators != null && spectators.contains(entry.getKey()) ? 1 : 0)
                .thenComparing(entry -> {
                    final var team = this.teams.get(entry.getValue());
                    return team == null ? "" : team.name;
                })
                .thenComparing(Map.Entry::getValue, String::compareToIgnoreCase));
        builder.append("tab order the client computes (").append(order.size()).append(" listed):\n");
        for (final var entry : order) {
            final var team = this.teams.get(entry.getValue());
            builder.append("  ").append(entry.getValue()).append("  team=")
                    .append(DebugLog.text(team == null ? null : team.name))
                    .append(spectators != null && spectators.contains(entry.getKey()) ? "  spectator" : "")
                    .append('\n');
        }
        return builder.toString();
    }

    private void unlisted(String playerName) {
        final var team = this.teams.get(playerName);
        if (team == null) return;
        team.listed--;
        if (team.listed == 0 && team.held == 0) this.destroy(team);
    }

    /**
     * Returns the player's team for a tag, creating it when the player is not listed.
     * Call {@link #release} when the tag no longer needs it.
     */
    @NotNull Team hold(@NotNull String playerName) {
        final var team = this.team(playerName);
        team.held++;
        return team;
    }

    /**
     * Gives back one {@link #hold}. The last one returns the team to its source's look, or
     * removes it when the player is not listed.
     */
    void release(@NotNull Team team) {
        if (--team.held > 0) return;
        team.removeScore();
        if (team.listed == 0) {
            this.destroy(team);
            return;
        }
        team.prefix = null;
        team.suffix = null;
        team.definition = null;
        team.apply();
    }

    /**
     * Records a source team change that reached the client without its player entries, and
     * applies it to our teams.
     *
     * @param info    the team's properties for CREATE and UPDATE; ignored by other modes
     * @param players the player entries of the packet
     */
    void updateSource(@NotNull String name, @NotNull TeamMode mode, @Nullable ScoreBoardTeamInfo info,
                      @NotNull Collection<String> players) {
        if (mode != TeamMode.CREATE && !this.sources.containsKey(name)) return;
        switch (mode) {
            case CREATE -> {
                if (this.sources.containsKey(name)) this.removeSource(name);
                this.sources.put(name, info);
                for (final var player : players) this.join(name, player);
            }
            case REMOVE -> this.removeSource(name);
            case UPDATE -> this.sources.put(name, info);
            case ADD_ENTITIES -> {
                for (final var player : players) this.join(name, player);
            }
            case REMOVE_ENTITIES -> {
                for (final var player : players) {
                    // The client has the player in this team only if the server last put them there.
                    if (this.membership.remove(player, name) && !this.teams.containsKey(player)) {
                        LegacyRenderer.leave(this.viewer, name, player);
                    }
                }
            }
        }
        // Only the teams of the packet's players and of the team's members can change.
        for (final var player : players) {
            final var team = this.teams.get(player);
            if (team != null) team.refresh();
        }
        if (mode == TeamMode.CREATE || mode == TeamMode.UPDATE || mode == TeamMode.REMOVE) {
            for (final var team : this.teams.values()) {
                if (name.equals(team.source)) team.refresh();
            }
        }
    }

    private void join(String name, String player) {
        this.membership.put(player, name);
        if (!this.teams.containsKey(player)) LegacyRenderer.join(this.viewer, name, player);
    }

    private void removeSource(String name) {
        this.sources.remove(name);
        // The client drops the team with its entries.
        this.membership.values().removeIf(name::equals);
    }

    /**
     * Hides the names a source team shows, such as the name LibsDisguises puts on a player
     * disguise, while a tag is above them. Each call needs a matching {@link #showSource}.
     */
    void hideSource(@NotNull String name) {
        if (this.hiddenSources.merge(name, 1, Integer::sum) != 1) return;
        final var info = this.sources.get(name);
        if (info != null) LegacyRenderer.update(this.viewer, name, hidden(info));
    }

    /** Ends one {@link #hideSource}; the last one restores the team as the server sent it. */
    void showSource(@NotNull String name) {
        if (this.hiddenSources.computeIfPresent(name, (team, count) -> count == 1 ? null : count - 1) != null) return;
        final var info = this.sources.get(name);
        if (info != null) LegacyRenderer.update(this.viewer, name, info);
    }

    /**
     * Returns the info to send instead of a source team's own while its names are hidden, or null
     * when the packet may pass as it is.
     *
     * @param name the source team
     * @param info the info the server sent, or null for modes without one
     */
    @Nullable ScoreBoardTeamInfo hiddenInfo(@NotNull String name, @Nullable ScoreBoardTeamInfo info) {
        return info == null || !this.hiddenSources.containsKey(name) ? null : hidden(info);
    }

    private static ScoreBoardTeamInfo hidden(ScoreBoardTeamInfo info) {
        return new ScoreBoardTeamInfo(info.getDisplayName(), info.getPrefix(), info.getSuffix(),
                NameTagVisibility.NEVER, info.getCollisionRule(), info.getColor(), info.getOptionData());
    }

    /** Removes our teams, returns their players to their source teams and shows hidden names again. */
    void clear() {
        for (final var team : new ArrayList<>(this.teams.values())) this.destroy(team);
        this.listed.clear();
        for (final var name : this.hiddenSources.keySet()) {
            final var info = this.sources.get(name);
            if (info != null) LegacyRenderer.update(this.viewer, name, info);
        }
        this.hiddenSources.clear();
    }

    private Team team(String playerName) {
        var team = this.teams.get(playerName);
        if (team != null) return team;
        team = new Team(playerName, this.membership.get(playerName));
        team.name = this.teamName(team.source, playerName);
        team.sent = team.info();
        LegacyRenderer.create(this.viewer, team.name, team.sent, playerName);
        this.teams.put(playerName, team);
        return team;
    }

    private void destroy(Team team) {
        team.removeScore();
        if (team.source != null) LegacyRenderer.join(this.viewer, team.source, team.playerName);
        LegacyRenderer.destroy(this.viewer, team.name);
        this.teams.remove(team.playerName);
    }

    /**
     * Returns the name of a new team of ours. It starts with the player's source team, so players
     * keep the place that team gives them in the tab list; {@code \0} sorts before any other
     * character, so the rest of the name never overtakes a longer source name. Players of one
     * source team follow by name, ignoring case, as the client orders them; the exact name keeps
     * team names unique.
     *
     * <p>ViaBackwards cuts team names to 16 characters for clients before 1.18. There the name
     * keeps the first characters of the source team and ends in a number unique to this viewer.
     */
    private String teamName(@Nullable String source, String playerName) {
        final boolean shortNames = this.shortNames();
        final var unique = shortNames ? Integer.toHexString(this.nextId++)
                : playerName.toLowerCase(Locale.ROOT) + '\0' + playerName;
        return sourcePart(shortNames, source) + '\0' + unique;
    }

    private boolean shortNames() {
        final var user = PacketEvents.getAPI().getProtocolManager().getUser(this.viewer);
        return user == null || user.getClientVersion().isOlderThan(ClientVersion.V_1_18);
    }

    private static String sourcePart(boolean shortNames, @Nullable String source) {
        if (source == null) return "";
        return shortNames && source.length() > SHORT_SOURCE ? source.substring(0, SHORT_SOURCE) : source;
    }

    /**
     * Our team of one player entry. Without a tag it carries the source team's properties; a tag
     * hides the name or, for legacy tags, replaces the text and color.
     */
    final class Team {

        private final String playerName;
        private String name;
        /** The source team the name follows, or null when the player is in none. */
        private @Nullable String source;
        /** The info last written to the client. */
        private ScoreBoardTeamInfo sent;
        /** Listed profiles with this name; a disguise may list a second one. */
        private int listed;
        /** Tags that use this team: a player's own and a disguise that shows the same name. */
        private int held;

        /** Tag text, or null to keep the source team's; only legacy tags set it. */
        private @Nullable Component prefix;
        private @Nullable Component suffix;
        private @Nullable LegacyTag definition;
        private NamedTextColor fallbackColor = NamedTextColor.WHITE;
        private boolean visible;

        private boolean scorePresent;
        private int score;

        private Team(String playerName, @Nullable String source) {
            this.playerName = playerName;
            this.source = source;
        }

        @NotNull String playerName() {
            return this.playerName;
        }

        /**
         * Shows a tag through this team.
         *
         * @param definition    the legacy tag, or null for a modern one
         * @param fallbackColor the name color when the source team's color is not kept
         * @param prefix        the legacy prefix, or null to keep the source team's
         * @param suffix        the legacy suffix, or null to keep the source team's
         * @param visible       whether the client shows the name
         */
        void show(@Nullable LegacyTag definition, @NotNull NamedTextColor fallbackColor,
                  @Nullable Component prefix, @Nullable Component suffix, boolean visible) {
            this.definition = definition;
            this.fallbackColor = fallbackColor;
            this.prefix = prefix;
            this.suffix = suffix;
            this.visible = visible;
            this.apply();
            if (!visible) this.removeScore();
        }

        /** Hides the name while keeping the tag's other properties. */
        void hide() {
            this.visible = false;
            this.apply();
            this.removeScore();
        }

        /** Follows the player's current source team and writes changed properties. */
        private void refresh() {
            final var current = ClientTeams.this.membership.get(this.playerName);
            if (!Objects.equals(current, this.source)) this.follow(current);
            this.apply();
        }

        /**
         * Moves the player into a team named after the new source team. The new team is created
         * first, so the client never shows the player without a team in between.
         */
        private void follow(@Nullable String source) {
            this.source = source;
            // The part after the source team is unique to the player and stays.
            final var name = sourcePart(ClientTeams.this.shortNames(), source) + this.name.substring(this.name.indexOf('\0'));
            // Shortened names of clients before 1.18 may stay the same.
            if (name.equals(this.name)) return;
            if (DebugLog.on()) {
                DebugLog.log("follow", DebugLog.who(ClientTeams.this.viewer) + ' ' + this.playerName + ' '
                        + DebugLog.text(this.name) + " -> " + DebugLog.text(name));
            }
            this.sent = this.info();
            LegacyRenderer.create(ClientTeams.this.viewer, name, this.sent, this.playerName);
            LegacyRenderer.destroy(ClientTeams.this.viewer, this.name);
            this.name = name;
        }

        private void apply() {
            final var info = this.info();
            if (LegacyRenderer.sameInfo(info, this.sent)) return;
            LegacyRenderer.update(ClientTeams.this.viewer, this.name, info);
            this.sent = info;
        }

        private ScoreBoardTeamInfo info() {
            final var source = this.source == null ? null : ClientTeams.this.sources.get(this.source);
            if (this.held == 0) return source == null ? NO_TEAM : source;
            if (source == null && this.prefix == null && this.suffix == null) {
                return new ScoreBoardTeamInfo(Component.empty(), Component.empty(), Component.empty(),
                        this.visibility(), CollisionRule.ALWAYS, this.color(null), OptionData.NONE);
            }
            final var base = source == null ? NO_TEAM : source;
            return new ScoreBoardTeamInfo(base.getDisplayName(),
                    this.prefix != null ? this.prefix : base.getPrefix(),
                    this.suffix != null ? this.suffix : base.getSuffix(),
                    this.visibility(), base.getCollisionRule(), this.color(base.getColor()), base.getOptionData());
        }

        private NameTagVisibility visibility() {
            return this.visible ? NameTagVisibility.ALWAYS : NameTagVisibility.NEVER;
        }

        private NamedTextColor color(@Nullable NamedTextColor sourceColor) {
            final var definition = this.definition;
            if (definition != null && !definition.preservePlayerNameColor()) return this.fallbackColor;
            return sourceColor == null || definition != null && definition.ignoredColors().contains(sourceColor)
                    ? this.fallbackColor : sourceColor;
        }

        void updateScore(int value) {
            if (this.scorePresent && this.score == value) return;
            LegacyRenderer.updateScore(ClientTeams.this.viewer, this.playerName, value);
            this.score = value;
            this.scorePresent = true;
        }

        private void removeScore() {
            if (!this.scorePresent) return;
            LegacyRenderer.removeScore(ClientTeams.this.viewer, this.playerName);
            this.scorePresent = false;
        }
    }
}
