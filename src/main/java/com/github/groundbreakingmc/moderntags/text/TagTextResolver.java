package com.github.groundbreakingmc.moderntags.text;

import com.github.groundbreakingmc.gikymessage.Text;
import com.github.groundbreakingmc.gikymessage.ValueResolver;
import com.github.groundbreakingmc.moderntags.util.NumberUtils;
import com.github.groundbreakingmc.moderntags.util.PaperApi;
import me.clip.placeholderapi.PlaceholderAPIPlugin;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import me.clip.placeholderapi.expansion.Relational;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.milkbowl.vault.chat.Chat;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.ToIntBiFunction;
import java.util.logging.Logger;

/** Compiles owner, viewer and relational placeholders for GikyMessage. */
public final class TagTextResolver {

    private static final ToIntBiFunction<Player, Player> ZERO = (owner, viewer) -> 0;
    // One instance per format: a binding parses a raw prefix again only for a different string
    // or parser instance, so the same parser must be reported every time.
    private static final Function<String, Component> MINI_MESSAGE_VAULT =
            raw -> raw.isEmpty() ? Component.empty() : MiniMessage.miniMessage().deserialize(raw);
    /**
     * Prefixes, suffixes and PlaceholderAPI values come colored with either character, sometimes
     * both in one value: {@code &c}, {@code &#RRGGBB} and {@code &x&R&R&G&G&B&B}, or the same with
     * {@code §}, as plugins that translate colors before storing them write it. Adventure reads one
     * character, so {@code §} becomes {@code &} first. A {@code §} code left in the text is not shown
     * as it is: the client applies each one it knows as a legacy color, so every digit of
     * {@code §x§R§R§G§G§B§B} recolors the text and the last one wins.
     */
    private static final Function<String, Component> LEGACY_COLORS = raw -> raw.isEmpty() ? Component.empty()
            : LegacyComponentSerializer.legacyAmpersand().deserialize(raw.replace('§', '&'));

    private final Logger logger;
    private final @Nullable Chat chat;
    /** Direct source of prefixes and suffixes when the Vault chat provider is LuckPerms' own. */
    private final @Nullable LuckPermsMeta luckPerms;
    private final boolean supportsPapi;

    /**
     * Creates a resolver with integrations captured at startup.
     *
     * @param logger receives placeholder compilation warnings
     * @param chat Vault chat provider, or null when unavailable
     * @param supportsPapi whether PlaceholderAPI expansions can be resolved
     */
    public TagTextResolver(Logger logger, @Nullable Chat chat, boolean supportsPapi) {
        this.logger = logger;
        this.chat = chat;
        // LuckPerms registers its Vault provider under this name. LuckPerms is then the source
        // either way, and asking it directly skips what that provider rebuilds for every call.
        this.luckPerms = chat != null && "LuckPerms".equals(chat.getName()) ? new LuckPermsMeta() : null;
        this.supportsPapi = supportsPapi;
    }

    /**
     * Binds each key, its Vault formatting mode and whose value it shows above a player disguise
     * to the configuration that compiled the template.
     *
     * @param pattern          the tag text
     * @param miniMessageVault whether Vault prefixes and suffixes are MiniMessage
     * @param wearerKeys       the owner and relational keys that show the wearer of a player
     *                         disguise rather than the player it looks like
     * @return the compiled template
     */
    public @NotNull Template compile(@NotNull String pattern, boolean miniMessageVault, @NotNull Set<String> wearerKeys) {
        final boolean[] viewerDependent = {false};
        // Owner-only templates are bound per tag source, which bypasses this per-thread result.
        // Viewer-dependent ones keep it: consecutive viewers of one owner often resolve equal values.
        final var compiled = Text.cacheableOf(pattern, key -> {
            if (dependsOnViewer(key)) {
                viewerDependent[0] = true;
            }
            return this.bindText(key, miniMessageVault, wearerKeys);
        });
        return new Template(compiled, viewerDependent[0]);
    }

    /**
     * Creates what a tag shows of the player a player disguise looks like while that player is
     * offline; see {@link OfflineLook}.
     *
     * @param name the disguise's name
     * @return a look that asks LuckPerms for that player on its first update
     */
    public @NotNull OfflineLook offlineLook(@NotNull String name) {
        return new OfflineLook(name, this.luckPerms, this.logger);
    }

    public @NotNull Component resolve(@NotNull Context players, @NotNull Template template) {
        return template.compiled().render(players);
    }

    /**
     * Compiles a numeric expression once. Built-in health and plain PAPI results
     * do not need an intermediate Component or a plain-text serialization.
     * The result retains its viewer dependency and captures Vault formatting from
     * the compiling configuration.
     */
    public @NotNull NumericTemplate compileNumeric(@NotNull String pattern, boolean miniMessageVault) {
        final ToIntBiFunction<Player, Player> compiled = switch (pattern) {
            case "" -> ZERO;
            case "owner:health" -> (owner, viewer) -> NumberUtils.healthToInt(owner.getHealth());
            case "viewer:health" -> (owner, viewer) -> NumberUtils.healthToInt(viewer.getHealth());

            case "owner:name" -> (owner, viewer) -> parseInt(owner.getName());
            case "viewer:name" -> (owner, viewer) -> parseInt(viewer.getName());

            case "owner:display_name" -> (owner, viewer) -> componentToInt(displayName(owner));
            case "viewer:display_name" -> (owner, viewer) -> componentToInt(displayName(viewer));

            case "owner:prefix" -> (owner, viewer) -> componentToInt(this.vaultComponent(owner, true, miniMessageVault));
            case "owner:suffix" -> (owner, viewer) -> componentToInt(this.vaultComponent(owner, false, miniMessageVault));
            case "viewer:prefix" -> (owner, viewer) -> componentToInt(this.vaultComponent(viewer, true, miniMessageVault));
            case "viewer:suffix" -> (owner, viewer) -> componentToInt(this.vaultComponent(viewer, false, miniMessageVault));

            default -> this.bindNumericPapi(pattern);
        };
        return new NumericTemplate(compiled, dependsOnViewer(pattern));
    }

    private static boolean dependsOnViewer(String key) {
        return key.startsWith("viewer:") || key.startsWith("rel:");
    }

    /**
     * Above a player disguise, owner and relational keys show the player the disguise looks like,
     * apart from the wearer's keys; see {@link Context#look()}. Elsewhere the look is the owner.
     */
    private @NotNull ValueResolver<Context> bindText(@NotNull String key, boolean miniMessageVault,
                                                     @NotNull Set<String> wearerKeys) {
        final var own = this.bindOwnText(key, miniMessageVault);
        if (!key.startsWith("owner:") && !key.startsWith("rel:") || wearerKeys.contains(key)) return own;
        final var offline = this.bindOffline(key, miniMessageVault);
        return (pair, value) -> {
            final var look = pair.look();
            if (look != null) own.resolve(look, value);
            else offline.resolve(pair, value);
        };
    }

    /**
     * Binds a key for the player a disguise looks like while that player is offline: the name is
     * the disguise's, the prefix and suffix are LuckPerms', every other value is empty.
     */
    private @NotNull ValueResolver<Context> bindOffline(@NotNull String key, boolean miniMessageVault) {
        return switch (key) {
            case "owner:name", "owner:display_name" -> (pair, value) -> value.text(pair.offlineLook().name());
            case "owner:prefix" -> this.bindOfflineVault(true, miniMessageVault);
            case "owner:suffix" -> this.bindOfflineVault(false, miniMessageVault);
            default -> (pair, value) -> value.text("");
        };
    }

    private @NotNull ValueResolver<Context> bindOfflineVault(boolean prefix, boolean miniMessageVault) {
        // As for an online player: without Vault chat the placeholder stays literal.
        if (this.chat == null) return (pair, value) -> { };
        final var parser = miniMessageVault ? MINI_MESSAGE_VAULT : LEGACY_COLORS;
        return (pair, value) -> {
            final var look = pair.offlineLook();
            final var raw = prefix ? look.prefix() : look.suffix();
            value.component(raw == null ? "" : raw, parser);
        };
    }

    private @NotNull ValueResolver<Context> bindOwnText(@NotNull String key, boolean miniMessageVault) {
        return switch (key) {
            case "owner:name" -> (pair, value) -> value.text(pair.owner().getName());
            case "viewer:name" -> (pair, value) -> value.text(pair.viewer().getName());

            // Shared components of common health values spare a text conversion and a component per render.
            case "owner:health" -> (pair, value) -> value.component(NumberUtils.healthToComponent(pair.owner().getHealth()));
            case "viewer:health" -> (pair, value) -> value.component(NumberUtils.healthToComponent(pair.viewer().getHealth()));

            case "owner:display_name" -> (pair, value) -> value.component(displayName(pair.owner()));
            case "viewer:display_name" -> (pair, value) -> value.component(displayName(pair.viewer()));

            case "owner:prefix" -> this.bindVault(true, true, miniMessageVault);
            case "owner:suffix" -> this.bindVault(true, false, miniMessageVault);
            case "viewer:prefix" -> this.bindVault(false, true, miniMessageVault);
            case "viewer:suffix" -> this.bindVault(false, false, miniMessageVault);

            default -> this.bindTextPapi(key);
        };
    }

    /**
     * Reports the raw prefix or suffix with its parser. A binding compares the raw text and
     * parses it only when it changes; a render without a binding parses it every time.
     */
    private @NotNull ValueResolver<Context> bindVault(boolean owner, boolean prefix, boolean miniMessageVault) {
        // No report: without Vault chat the placeholder stays literal, as with any unknown value.
        if (this.chat == null) return (pair, value) -> { };
        final var parser = miniMessageVault ? MINI_MESSAGE_VAULT : LEGACY_COLORS;
        return owner
                ? (pair, value) -> value.component(this.vaultRaw(pair.owner(), prefix), parser)
                : (pair, value) -> value.component(this.vaultRaw(pair.viewer(), prefix), parser);
    }

    private @NotNull ValueResolver<Context> bindTextPapi(@NotNull String key) {
        final var provider = this.bindPapi(key);
        if (provider != null) {
            return (pair, value) -> {
                final String raw = provider.apply(pair.owner(), pair.viewer());
                // Plain text is reported as it is; colored text is parsed, which a binding
                // repeats only when the string changes.
                if (raw == null || raw.indexOf('&') < 0 && raw.indexOf('§') < 0) value.text(raw);
                else value.component(raw, LEGACY_COLORS);
            };
        }

        final Component fallback = this.unknownPlaceholder(key);
        return (pair, value) -> value.component(fallback);
    }

    private @NotNull ToIntBiFunction<Player, Player> bindNumericPapi(@NotNull String key) {
        final var provider = this.bindPapi(key);
        if (provider != null) {
            return (owner, viewer) -> parseInt(provider.apply(owner, viewer));
        }

        this.warnUnknown(key);
        return ZERO;
    }

    /** Splits the key and specializes the callback once, avoiding a scope switch per render. */
    private @Nullable BiFunction<Player, Player, String> bindPapi(@NotNull String key) {
        final Scope scope;
        final int offset;
        if (key.startsWith("owner:")) {
            scope = Scope.OWNER;
            offset = 6;
        } else if (key.startsWith("viewer:")) {
            scope = Scope.VIEWER;
            offset = 7;
        } else if (key.startsWith("rel:")) {
            scope = Scope.RELATIONAL;
            offset = 4;
        } else {
            return null;
        }

        final String raw = key.substring(offset);
        final int separator = raw.indexOf('_');
        if (scope == Scope.RELATIONAL && separator < 0) {
            return (owner, viewer) -> null;
        }

        final String identifier = separator < 0 ? raw : raw.substring(0, separator);
        final String params = separator < 0 ? "" : raw.substring(separator + 1);

        return switch (scope) {
            case OWNER -> (owner, viewer) -> {
                final var expansion = this.findExpansion(identifier);
                return expansion == null ? null : expansion.onRequest(owner, params);
            };
            case VIEWER -> (owner, viewer) -> {
                final var expansion = this.findExpansion(identifier);
                return expansion == null ? null : expansion.onRequest(viewer, params);
            };
            case RELATIONAL -> (owner, viewer) -> {
                final var expansion = this.findExpansion(identifier);
                return expansion instanceof Relational relational
                        ? relational.onPlaceholderRequest(viewer, owner, params) : null;
            };
        };
    }

    private @Nullable PlaceholderExpansion findExpansion(@NotNull String identifier) {
        if (!this.supportsPapi) return null;
        // Deliberately dynamic: expansion registration can change after compilation.
        return PlaceholderAPIPlugin.getInstance().getLocalExpansionManager().getExpansion(identifier);
    }

    private @Nullable Component vaultComponent(@NotNull Player player, boolean prefix, boolean miniMessageVault) {
        if (this.chat == null) return null;
        return (miniMessageVault ? MINI_MESSAGE_VAULT : LEGACY_COLORS).apply(this.vaultRaw(player, prefix));
    }

    /** The player's raw prefix or suffix, empty when there is none. Requires Vault chat. */
    private @NotNull String vaultRaw(@NotNull Player player, boolean prefix) {
        final String raw;
        if (this.luckPerms != null) {
            raw = prefix ? this.luckPerms.prefix(player) : this.luckPerms.suffix(player);
        } else {
            raw = prefix ? this.chat.getPlayerPrefix(player) : this.chat.getPlayerSuffix(player);
        }
        return raw == null ? "" : raw;
    }

    private @NotNull Component unknownPlaceholder(@NotNull String key) {
        this.warnUnknown(key);
        return Component.text('{' + key + '}');
    }

    private void warnUnknown(@NotNull String key) {
        this.logger.warning("Unknown placeholder '" + key + "'. "
                + "If this is intended to be plain text and not a placeholder, escape it using '\\'.");
    }

    @SuppressWarnings("deprecation") // the legacy getter is the only display name on Spigot
    private static @NotNull Component displayName(@NotNull Player player) {
        return PaperApi.COMPONENT_DISPLAY_NAMES
                ? player.displayName()
                : LegacyComponentSerializer.legacySection().deserialize(player.getDisplayName());
    }

    private static int componentToInt(@Nullable Component component) {
        return component == null ? 0 : parseInt(PlainTextComponentSerializer.plainText().serialize(component));
    }

    private static int parseInt(@Nullable String value) {
        if (value == null) return 0;
        try {
            return (int) Double.parseDouble(value.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private enum Scope { OWNER, VIEWER, RELATIONAL }

    /**
     * Player identities used when evaluating a text template.
     */
    public interface Context {

        /**
         * @return the player whose tag is being evaluated
         */
        @NotNull Player owner();

        /**
         * @return the player observing the tag
         */
        @NotNull Player viewer();

        /**
         * Returns the context whose owner the look placeholders show. Above a player disguise,
         * {@link #owner()} is the player wearing it, and the look is a context whose owner is the
         * player it looks like, or null while that player is offline; see {@link #offlineLook()}.
         *
         * @return this context without a disguise, the look's context, or null
         */
        default @Nullable Context look() {
            return this;
        }

        /**
         * Returns what is known about the player a player disguise looks like, while that player
         * is offline.
         *
         * @return the offline look, or null when {@link #look()} is not null
         */
        default @Nullable OfflineLook offlineLook() {
            return null;
        }
    }

    /**
     * A compiled text template of one configuration.
     *
     * @param compiled the template; bind it to keep one owner's last result
     * @param viewerDependent whether evaluation needs the actual viewer, including relational placeholders
     */
    public record Template(@NotNull Text<Context> compiled, boolean viewerDependent) {
    }

    /**
     * An immutable numeric placeholder compiled once for a configuration snapshot.
     *
     * @param compiled integer resolver; owner-only results can be shared among viewers
     * @param viewerDependent whether evaluation needs the actual viewer, including relational placeholders
     */
    public record NumericTemplate(@NotNull ToIntBiFunction<Player, Player> compiled, boolean viewerDependent) {
    }
}
