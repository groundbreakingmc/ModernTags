package com.github.groundbreakingmc.moderntags.render;

import com.github.groundbreakingmc.moderntags.debug.DebugLog;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerScoreboardObjective;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerScoreboardObjective.ObjectiveMode;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerScoreboardObjective.RenderType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDisplayScoreboard;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateScore;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateScore.Action;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerResetScore;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.CollisionRule;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.NameTagVisibility;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.OptionData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.ScoreBoardTeamInfo;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.TeamMode;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Scoreboard team operations shared by legacy nametags and modern name hiding.
 * Name-hiding teams without text, which modern tags give players outside foreign teams, are
 * written straight into a pooled buffer around info that PacketEvents encoded once; see
 * {@link PacketBytes}. Other teams go through a wrapper.
 */
public final class LegacyRenderer {

    private static final String OBJECTIVE_NAME = "ModernTags";

    private static final int TEAMS = PacketType.Play.Server.TEAMS.getId(
            PacketEvents.getAPI().getServerManager().getVersion().toClientVersion());
    private static final byte[] NO_INFO = new byte[0];

    /**
     * Encoded info of a team that hides names and has no prefix or suffix, by collision rule
     * and color. Covers every rule and named color, so a lookup never misses. The arrays are
     * never modified.
     */
    private static final Map<CollisionRule, Map<NamedTextColor, byte[]>> HIDDEN_INFO = hiddenInfo();

    private LegacyRenderer() {
    }

    /**
     * Creates a client team containing one player, in the recipient's EventLoop. The team name
     * must be unused for this viewer and, for clients before 1.18, at most 16 characters.
     *
     * @param viewer     the recipient's connection
     * @param teamName   the new team
     * @param info       the team's properties; never modified
     * @param playerName the only entry
     */
    public static void create(@NotNull Channel viewer, @NotNull String teamName,
                              @NotNull ScoreBoardTeamInfo info, @NotNull String playerName) {
        if (DebugLog.on()) {
            DebugLog.log("team-out", DebugLog.who(viewer) + " CREATE " + DebugLog.text(teamName) + ' '
                    + DebugLog.text(info) + " players=[" + playerName + "]");
        }
        final byte[] hidden = hiddenInfo(info);
        if (hidden != null) {
            PacketBytes.write(viewer, teamPacket(viewer.alloc(), teamName, TeamMode.CREATE, hidden, playerName));
            return;
        }
        final var packet = new WrapperPlayServerTeams(teamName, TeamMode.CREATE, info, List.of(playerName));
        PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer, packet);
    }

    /** Removes an existing team in the recipient's EventLoop. The caller clears its state after return. */
    public static void destroy(@NotNull Channel viewer, @NotNull String teamName) {
        if (DebugLog.on()) DebugLog.log("team-out", DebugLog.who(viewer) + " REMOVE " + DebugLog.text(teamName));
        PacketBytes.write(viewer, teamPacket(viewer.alloc(), teamName, TeamMode.REMOVE, NO_INFO, null));
    }

    /**
     * Adds a player to an existing team in the recipient's EventLoop. The client takes the player
     * out of their previous team, as the server's own packets do.
     *
     * @param viewer     the recipient's connection
     * @param teamName   the team the client already knows
     * @param playerName the entry to add
     */
    public static void join(@NotNull Channel viewer, @NotNull String teamName, @NotNull String playerName) {
        if (DebugLog.on()) {
            DebugLog.log("team-out", DebugLog.who(viewer) + " ADD_ENTITIES " + DebugLog.text(teamName)
                    + " players=[" + playerName + "]");
        }
        PacketBytes.write(viewer, teamPacket(viewer.alloc(), teamName, TeamMode.ADD_ENTITIES, NO_INFO, playerName));
    }

    /**
     * Removes a player from a team in the recipient's EventLoop. The client disconnects when the
     * player is not in that team, so call it only when the player certainly is.
     *
     * @param viewer     the recipient's connection
     * @param teamName   the team the client has the player in
     * @param playerName the entry to remove
     */
    public static void leave(@NotNull Channel viewer, @NotNull String teamName, @NotNull String playerName) {
        if (DebugLog.on()) {
            DebugLog.log("team-out", DebugLog.who(viewer) + " REMOVE_ENTITIES " + DebugLog.text(teamName)
                    + " players=[" + playerName + "]");
        }
        PacketBytes.write(viewer, teamPacket(viewer.alloc(), teamName, TeamMode.REMOVE_ENTITIES, NO_INFO, playerName));
    }

    /**
     * Updates an existing team's full properties without changing membership, in the recipient's
     * EventLoop. Call it only when the properties differ.
     *
     * @param viewer   the recipient's connection
     * @param teamName the team the client knows
     * @param info     the team's properties; never modified
     */
    public static void update(@NotNull Channel viewer, @NotNull String teamName, @NotNull ScoreBoardTeamInfo info) {
        if (DebugLog.on()) {
            DebugLog.log("team-out", DebugLog.who(viewer) + " UPDATE " + DebugLog.text(teamName) + ' ' + DebugLog.text(info));
        }
        final byte[] hidden = hiddenInfo(info);
        if (hidden != null) {
            PacketBytes.write(viewer, teamPacket(viewer.alloc(), teamName, TeamMode.UPDATE, hidden, null));
            return;
        }
        final var packet = new WrapperPlayServerTeams(teamName, TeamMode.UPDATE, info, List.of());
        PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer, packet);
    }

    /**
     * Returns whether two team infos write the same packet. Infos decoded from one broadcast are
     * the same instance; text is compared only when the instances differ.
     *
     * @param first  an info, or null
     * @param second another info, or null
     * @return true when both are null or carry equal properties
     */
    public static boolean sameInfo(@Nullable ScoreBoardTeamInfo first, @Nullable ScoreBoardTeamInfo second) {
        if (first == second) return true;
        if (first == null || second == null) return false;
        return first.getTagVisibility() == second.getTagVisibility()
                && first.getCollisionRule() == second.getCollisionRule()
                && first.getColor() == second.getColor()
                && first.getOptionData() == second.getOptionData()
                && Objects.equals(first.getPrefix(), second.getPrefix())
                && Objects.equals(first.getSuffix(), second.getSuffix())
                && Objects.equals(first.getDisplayName(), second.getDisplayName());
    }

    /** Creates and displays the viewer's single below-name objective in its EventLoop. */
    public static void createBelowName(@NotNull Channel viewer, @NotNull Component label) {
        final var protocol = PacketEvents.getAPI().getProtocolManager();
        protocol.writePacketSilently(viewer, new WrapperPlayServerScoreboardObjective(
                OBJECTIVE_NAME, ObjectiveMode.CREATE, label, RenderType.INTEGER));
        protocol.writePacketSilently(viewer, new WrapperPlayServerDisplayScoreboard(2, OBJECTIVE_NAME));
    }

    /** Removes our objective and all its scores in the viewer's EventLoop. */
    public static void destroyBelowName(@NotNull Channel viewer) {
        PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer,
                new WrapperPlayServerScoreboardObjective(OBJECTIVE_NAME, ObjectiveMode.REMOVE, null, null));
    }

    /** Updates an existing objective's label without recreating its scores. */
    public static void updateBelowName(@NotNull Channel viewer, @NotNull Component label) {
        PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer,
                new WrapperPlayServerScoreboardObjective(OBJECTIVE_NAME, ObjectiveMode.UPDATE, label, RenderType.INTEGER));
    }

    /** Sends a resolved score for one owner to the existing below-name objective. */
    public static void updateScore(@NotNull Channel viewer, @NotNull String playerName, int value) {
        PacketEvents.getAPI().getProtocolManager().writePacketSilently(viewer,
                new WrapperPlayServerUpdateScore(playerName, Action.CREATE_OR_UPDATE_ITEM,
                        OBJECTIVE_NAME, Optional.of(value)));
    }

    /** Removes only this owner's score in our objective, using the server's packet format. */
    public static void removeScore(@NotNull Channel viewer, @NotNull String playerName) {
        final var protocol = PacketEvents.getAPI().getProtocolManager();
        if (PacketEvents.getAPI().getServerManager().getVersion().isNewerThanOrEquals(ServerVersion.V_1_20_3)) {
            protocol.writePacketSilently(viewer, new WrapperPlayServerResetScore(playerName, OBJECTIVE_NAME));
        } else {
            protocol.writePacketSilently(viewer, new WrapperPlayServerUpdateScore(
                    playerName, Action.REMOVE_ITEM, OBJECTIVE_NAME, Optional.empty()));
        }
    }

    /**
     * Compares each natively written team packet with PacketEvents' encoding of the same values.
     * Called once at startup, before any connection is served: a server protocol that lays
     * these packets out differently must stop the plugin there rather than corrupt packets.
     *
     * @throws IllegalStateException when a layout differs
     */
    static void verify() {
        final var allocator = UnpooledByteBufAllocator.DEFAULT;
        final var color = NamedTextColor.RED;
        final var collisionRule = CollisionRule.NEVER;
        final byte[] hidden = HIDDEN_INFO.get(collisionRule).get(color);
        final var info = teamInfo(Component.empty(), Component.empty(), color, collisionRule, false);
        // A member outside ASCII also checks that the length prefix counts UTF-8 bytes.
        final String team = "MT-12c";
        final String member = "\u0418\u0433\u0440\u043e\u043a_1";
        PacketBytes.expect(new WrapperPlayServerTeams(team, TeamMode.CREATE, info, List.of(member)),
                teamPacket(allocator, team, TeamMode.CREATE, hidden, member));
        PacketBytes.expect(new WrapperPlayServerTeams(team, TeamMode.UPDATE, info, List.of()),
                teamPacket(allocator, team, TeamMode.UPDATE, hidden, null));
        PacketBytes.expect(new WrapperPlayServerTeams(team, TeamMode.REMOVE, (ScoreBoardTeamInfo) null, List.of()),
                teamPacket(allocator, team, TeamMode.REMOVE, NO_INFO, null));
        PacketBytes.expect(new WrapperPlayServerTeams(team, TeamMode.ADD_ENTITIES, (ScoreBoardTeamInfo) null, List.of(member)),
                teamPacket(allocator, team, TeamMode.ADD_ENTITIES, NO_INFO, member));
        PacketBytes.expect(new WrapperPlayServerTeams(team, TeamMode.REMOVE_ENTITIES, (ScoreBoardTeamInfo) null, List.of(member)),
                teamPacket(allocator, team, TeamMode.REMOVE_ENTITIES, NO_INFO, member));
    }

    /** Writes a team packet: name, mode, then the info and the single member its mode carries. */
    private static ByteBuf teamPacket(ByteBufAllocator allocator, String teamName, TeamMode mode,
                                      byte[] info, @Nullable String member) {
        final ByteBuf buffer = allocator.buffer(64 + info.length);
        ByteBufHelper.writeVarInt(buffer, TEAMS);
        writeString(buffer, teamName);
        buffer.writeByte(mode.ordinal());
        buffer.writeBytes(info);
        if (member != null) {
            ByteBufHelper.writeVarInt(buffer, 1);
            writeString(buffer, member);
        }
        return buffer;
    }

    /**
     * Writes a protocol string. Team names and vanilla player names are ASCII and are written
     * byte by byte: Netty's UTF-8 writer creates a temporary ByteBuffer per pooled direct buffer.
     */
    private static void writeString(ByteBuf buffer, String value) {
        final int length = value.length();
        int ascii = 0;
        while (ascii < length && value.charAt(ascii) < 0x80) ascii++;
        if (ascii == length) {
            ByteBufHelper.writeVarInt(buffer, length);
            for (int i = 0; i < length; i++) buffer.writeByte(value.charAt(i));
        } else {
            final byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
            ByteBufHelper.writeVarInt(buffer, encoded.length);
            buffer.writeBytes(encoded);
        }
    }

    /**
     * Returns the prepared info for a name-hiding team without text, or null when the team
     * needs a wrapper. {@link Component#empty()} is one shared instance, so no text is compared.
     */
    private static byte @Nullable [] hiddenInfo(ScoreBoardTeamInfo info) {
        final var color = info.getColor();
        return info.getTagVisibility() != NameTagVisibility.NEVER || info.getOptionData() != OptionData.NONE
                || color == null || info.getPrefix() != Component.empty() || info.getSuffix() != Component.empty()
                || info.getDisplayName() != Component.empty()
                ? null : HIDDEN_INFO.get(info.getCollisionRule()).get(color);
    }

    private static Map<CollisionRule, Map<NamedTextColor, byte[]>> hiddenInfo() {
        final var encoded = new EnumMap<CollisionRule, Map<NamedTextColor, byte[]>>(CollisionRule.class);
        // An UPDATE packet ends with its info, after the packet ID, a one-byte name and the mode;
        // verify() checks the result.
        final int head = ByteBufHelper.getByteSize(TEAMS) + 3;
        for (final var collisionRule : CollisionRule.values()) {
            final var byColor = new IdentityHashMap<NamedTextColor, byte[]>();
            for (final var color : NamedTextColor.NAMES.values()) {
                final byte[] packet = PacketBytes.of(new WrapperPlayServerTeams("-", TeamMode.UPDATE,
                        teamInfo(Component.empty(), Component.empty(), color, collisionRule, false), List.of()));
                byColor.put(color, Arrays.copyOfRange(packet, Math.min(head, packet.length), packet.length));
            }
            encoded.put(collisionRule, byColor);
        }
        return encoded;
    }

    private static ScoreBoardTeamInfo teamInfo(Component prefix, Component suffix, NamedTextColor color,
                                               CollisionRule collisionRule, boolean visible) {
        return new ScoreBoardTeamInfo(
                Component.empty(), prefix, suffix,
                visible ? NameTagVisibility.ALWAYS : NameTagVisibility.NEVER,
                collisionRule, color, OptionData.NONE);
    }
}
