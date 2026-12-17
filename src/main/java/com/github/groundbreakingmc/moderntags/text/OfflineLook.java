package com.github.groundbreakingmc.moderntags.text;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * What a tag shows of the player a player disguise looks like while that player is offline: the
 * disguise's name, and the prefix and suffix LuckPerms keeps for the player who joined under it.
 *
 * <p>LuckPerms finds that player by name and loads them asynchronously. Every render then reads
 * the values from LuckPerms' own cache, which keeps the player loaded and shows a change made in
 * LuckPerms at the next render. A name LuckPerms has never seen, or a failed lookup, leaves the
 * prefix and suffix empty; so does a missing LuckPerms.
 *
 * <p>The render thread owns an instance; LuckPerms' callbacks set only the volatile fields.
 */
public final class OfflineLook {

    private final String name;
    private final @Nullable LuckPermsMeta luckPerms;
    private final Logger logger;
    private boolean lookupStarted;
    /** Set when LuckPerms' lookup ends, with {@link #playerId} still null for an unknown name. */
    private volatile boolean lookedUp;
    private volatile @Nullable UUID playerId;
    private volatile boolean loading;
    /** Set when a load failed: the values stay as they are rather than being asked for again. */
    private volatile boolean failed;
    private boolean read;
    private @Nullable String prefix;
    private @Nullable String suffix;

    OfflineLook(@NotNull String name, @Nullable LuckPermsMeta luckPerms, @NotNull Logger logger) {
        this.name = name;
        this.luckPerms = luckPerms;
        this.logger = logger;
    }

    /**
     * Reads the current prefix and suffix before a render.
     *
     * @return false while LuckPerms still looks the player up or loads them for the first time
     */
    public boolean update() {
        if (this.luckPerms == null || this.failed) return true;
        final var id = this.playerId;
        if (id == null) {
            if (!this.lookupStarted) {
                this.lookupStarted = true;
                this.luckPerms.lookupUniqueId(this.name).whenComplete((found, failure) -> {
                    if (failure != null) {
                        this.logger.log(Level.WARNING, "LuckPerms could not look up the player " + this.name, failure);
                    }
                    this.playerId = found;
                    this.lookedUp = true;
                });
            }
            // A lookup that ended after the ID was read found the player, who is loaded next tick.
            return this.lookedUp && this.playerId == null;
        }
        final var meta = this.luckPerms.loadedMeta(id);
        if (meta != null) {
            this.prefix = meta.prefix();
            this.suffix = meta.suffix();
            this.read = true;
            return true;
        }
        // Loaded for the first time, or again after a pause long enough for LuckPerms to unload
        // the player; the values read before stay meanwhile.
        if (!this.loading) {
            this.loading = true;
            this.luckPerms.load(id).whenComplete((user, failure) -> {
                if (failure != null) {
                    this.logger.log(Level.WARNING, "LuckPerms could not load the player " + this.name, failure);
                    this.failed = true;
                }
                this.loading = false;
            });
        }
        return this.read;
    }

    /** @return the disguise's name */
    @NotNull String name() {
        return this.name;
    }

    /** @return the prefix read by the last update, or null when there is none */
    @Nullable String prefix() {
        return this.prefix;
    }

    /** @return the suffix read by the last update, or null when there is none */
    @Nullable String suffix() {
        return this.suffix;
    }
}
