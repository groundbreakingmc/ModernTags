package com.github.groundbreakingmc.moderntags.render;

import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTeams.CollisionRule;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * The properties of a player's source team that our team for that player copies: the name
 * and glow color, and the collision rule, which the client applies by the player's own team.
 *
 * <p>Instances are shared: {@link #of} returns one per combination, so every viewer can keep
 * the style of every team without allocating. Compare them by reference.
 *
 * @param color         the team color, or null when the team has none
 * @param collisionRule the team's collision rule
 */
public record TeamStyle(@Nullable NamedTextColor color, @NotNull CollisionRule collisionRule) {

    /** Style of a player outside any source team, as the client treats such a player. */
    public static final TeamStyle NONE = new TeamStyle(null, CollisionRule.ALWAYS);

    private static final Map<CollisionRule, Map<NamedTextColor, TeamStyle>> COLORED = colored();
    private static final Map<CollisionRule, TeamStyle> UNCOLORED = uncolored();

    /**
     * Returns the shared style with these properties.
     *
     * @param color         the team color, or null when the team has none
     * @param collisionRule the team's collision rule
     * @return the shared instance
     */
    public static @NotNull TeamStyle of(@Nullable NamedTextColor color, @NotNull CollisionRule collisionRule) {
        return color == null ? UNCOLORED.get(collisionRule) : COLORED.get(collisionRule).get(color);
    }

    private static Map<CollisionRule, Map<NamedTextColor, TeamStyle>> colored() {
        final var styles = new EnumMap<CollisionRule, Map<NamedTextColor, TeamStyle>>(CollisionRule.class);
        for (final var rule : CollisionRule.values()) {
            // Decoded colors are always these constants, so identity lookups never miss.
            final var byColor = new IdentityHashMap<NamedTextColor, TeamStyle>();
            for (final var color : NamedTextColor.NAMES.values()) {
                byColor.put(color, new TeamStyle(color, rule));
            }
            styles.put(rule, byColor);
        }
        return styles;
    }

    private static Map<CollisionRule, TeamStyle> uncolored() {
        final var styles = new EnumMap<CollisionRule, TeamStyle>(CollisionRule.class);
        for (final var rule : CollisionRule.values()) {
            styles.put(rule, rule == CollisionRule.ALWAYS ? NONE : new TeamStyle(null, rule));
        }
        return styles;
    }
}
