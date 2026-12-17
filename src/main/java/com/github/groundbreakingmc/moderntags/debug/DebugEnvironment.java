package com.github.groundbreakingmc.moderntags.debug;

import com.github.retrooper.packetevents.PacketEvents;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Writes what the server runs into the debug log: versions, plugins, configuration files of
 * plugins that touch names, teams or the tab list, and the scoreboard teams of online players.
 * Server thread.
 */
public final class DebugEnvironment {

    /** Folders of plugins whose files may explain the tab list, names or teams; matched in lower case. */
    private static final List<String> RELATED = List.of("moderntags", "tab", "nametag", "libsdisguises",
            "viaversion", "viabackwards", "luckperms", "essentials", "placeholderapi", "packetevents",
            "protocollib", "citizens", "fancynpcs", "znpcs", "scoreboard", "belowname", "chat", "prefix",
            "team", "sort", "list", "vanish", "cmi", "deluxe");
    /** Folders of player data, not configuration. */
    private static final Set<String> STORAGE = Set.of("userdata", "data", "players", "playerdata", "cache",
            "logs", "backups", "backup", "libs", "libraries", "translations", "lang", "languages", "locale");
    private static final long MAX_FILE_BYTES = 512 * 1024;
    private static final int MAX_FILES_PER_PLUGIN = 80;
    /** Values of these keys are hidden: passwords and addresses of databases and services. */
    private static final Pattern SECRET = Pattern.compile(
            "(?i)^(\\s*-?\\s*[\\w.-]*(password|passwd|secret|token|license|webhook|username|host|address|url|uri|api-key|apikey)[\\w.-]*\\s*[:=]).*$");

    private DebugEnvironment() {
    }

    /**
     * Writes the whole environment.
     *
     * @param plugin the plugin whose folder sits next to the other plugins' folders
     */
    public static void write(@NotNull Plugin plugin) {
        server();
        plugins();
        files(plugin.getDataFolder().toPath().getParent());
        scoreboards();
    }

    private static void server() {
        final var server = Bukkit.getServer();
        DebugLog.block("server", "name=" + server.getName() + "\nversion=" + server.getVersion()
                + "\nbukkit=" + server.getBukkitVersion()
                + "\npacketevents=" + PacketEvents.getAPI().getVersion()
                + " server-version=" + PacketEvents.getAPI().getServerManager().getVersion()
                + "\njava=" + System.getProperty("java.version") + " " + System.getProperty("java.vendor")
                + "\nos=" + System.getProperty("os.name") + " " + System.getProperty("os.version")
                + "\nonline=" + server.getOnlinePlayers().size() + " online-mode=" + server.getOnlineMode());
    }

    private static void plugins() {
        final var builder = new StringBuilder();
        for (final var other : Bukkit.getPluginManager().getPlugins()) {
            final var meta = other.getDescription();
            builder.append(other.isEnabled() ? "enabled  " : "DISABLED ").append(meta.getName()).append(' ')
                    .append(meta.getVersion()).append("  depend=").append(meta.getDepend())
                    .append(" softdepend=").append(meta.getSoftDepend()).append(" loadbefore=")
                    .append(meta.getLoadBefore()).append('\n');
        }
        DebugLog.block("plugins", builder.toString());
    }

    /** Writes the YAML, properties and text files of related plugin folders, two levels deep. */
    private static void files(Path pluginsFolder) {
        if (pluginsFolder == null) return;
        try (Stream<Path> folders = Files.list(pluginsFolder)) {
            folders.filter(Files::isDirectory).filter(DebugEnvironment::related).sorted().forEach(folder -> {
                try (Stream<Path> files = Files.walk(folder, 2)) {
                    files.filter(Files::isRegularFile).filter(DebugEnvironment::readable)
                            .filter(file -> !STORAGE.contains(file.getParent().getFileName().toString()
                                    .toLowerCase(Locale.ROOT)))
                            .sorted().limit(MAX_FILES_PER_PLUGIN).forEach(file -> file(pluginsFolder, file));
                } catch (IOException | RuntimeException failure) {
                    DebugLog.log("file", folder + " could not be listed: " + failure);
                }
            });
        } catch (IOException failure) {
            DebugLog.log("file", "plugins folder could not be listed: " + failure);
        }
    }

    private static boolean related(Path folder) {
        final var name = folder.getFileName().toString().toLowerCase(Locale.ROOT);
        for (final var part : RELATED) {
            if (name.contains(part)) return true;
        }
        return false;
    }

    private static boolean readable(Path file) {
        final var name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".properties")
                || name.endsWith(".json") || name.endsWith(".conf") || name.endsWith(".toml");
    }

    private static void file(Path pluginsFolder, Path file) {
        final var title = pluginsFolder.relativize(file).toString();
        try {
            final long size = Files.size(file);
            if (size > MAX_FILE_BYTES) {
                DebugLog.log("file", title + " skipped: " + size + " bytes");
                return;
            }
            final var builder = new StringBuilder();
            for (final var line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                final var matcher = SECRET.matcher(line);
                builder.append(matcher.matches() ? matcher.group(1) + " <hidden>" : line).append('\n');
            }
            DebugLog.block(title, builder.toString());
        } catch (IOException | RuntimeException failure) {
            DebugLog.log("file", title + " could not be read: " + failure);
        }
    }

    /** Writes every online player and, for each scoreboard in use, the teams that hold players. */
    private static void scoreboards() {
        final var main = Bukkit.getScoreboardManager().getMainScoreboard();
        final Map<Scoreboard, String> boards = new IdentityHashMap<>();
        boards.put(main, "main");
        final var players = new StringBuilder();
        for (final var player : Bukkit.getOnlinePlayers()) {
            final var board = player.getScoreboard();
            final var boardName = boards.computeIfAbsent(board, ignored -> "board#" + boards.size());
            final var user = PacketEvents.getAPI().getPlayerManager().getUser(player);
            players.append(player.getName()).append(" uuid=").append(player.getUniqueId())
                    .append(" entity=").append(player.getEntityId())
                    .append(" client=").append(user == null ? "?" : user.getClientVersion().getReleaseName())
                    .append(" mode=").append(player.getGameMode())
                    .append(" scoreboard=").append(boardName)
                    .append(" list-name=").append(DebugLog.text(player.getPlayerListName()))
                    .append(" list-order=").append(listOrder(player)).append('\n');
        }
        DebugLog.block("players", players.toString());
        for (final var board : boards.entrySet()) {
            DebugLog.block("scoreboard " + board.getValue() + " teams with online players", teams(board.getKey()));
        }
    }

    @SuppressWarnings("deprecation") // Legacy getters read every server version alike.
    private static String teams(Scoreboard board) {
        final var builder = new StringBuilder();
        for (final var player : Bukkit.getOnlinePlayers()) {
            final Team team = board.getEntryTeam(player.getName());
            builder.append(player.getName()).append(" -> ");
            if (team == null) {
                builder.append("none\n");
                continue;
            }
            builder.append(DebugLog.text(team.getName())).append(" prefix=").append(DebugLog.text(team.getPrefix()))
                    .append(" suffix=").append(DebugLog.text(team.getSuffix())).append(" color=")
                    .append(team.getColor().name()).append(" size=").append(team.getSize()).append('\n');
        }
        builder.append("teams on this scoreboard: ").append(board.getTeams().size()).append('\n');
        return builder.toString();
    }

    /** Paper 1.21.2+ has a tab-list order of its own, which the client sorts by before teams. */
    private static String listOrder(Player player) {
        try {
            return String.valueOf(Player.class.getMethod("getPlayerListOrder").invoke(player));
        } catch (ReflectiveOperationException | RuntimeException absent) {
            return "n/a";
        }
    }
}
