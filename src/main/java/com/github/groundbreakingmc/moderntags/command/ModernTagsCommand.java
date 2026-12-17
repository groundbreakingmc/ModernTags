package com.github.groundbreakingmc.moderntags.command;

import com.github.groundbreakingmc.moderntags.ModernTags;
import com.github.groundbreakingmc.moderntags.debug.DebugEnvironment;
import com.github.groundbreakingmc.moderntags.debug.DebugLog;
import com.github.groundbreakingmc.mylib.command.CommandUtils;
import com.github.groundbreakingmc.mylib.updateschecker.UpdatesChecker;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.List;
import java.util.logging.Level;

/**
 * Handles configuration reloads and update downloads for ModernTags.
 */
public final class ModernTagsCommand implements TabExecutor {

    private final ModernTags plugin;
    private final UpdatesChecker updatesChecker;

    /**
     * Creates the command using the same checker as the startup update check.
     *
     * @param plugin         the plugin whose configuration and JAR are managed
     * @param updatesChecker the shared checker for update operations
     */
    public ModernTagsCommand(@NotNull ModernTags plugin, @NotNull UpdatesChecker updatesChecker) {
        this.plugin = plugin;
        this.updatesChecker = updatesChecker;
    }

    /**
     * Reloads configuration synchronously, or checks for and downloads an update asynchronously.
     * The server checks the command permission from plugin.yml before calling this method.
     *
     * @param sender  the command sender
     * @param command the registered command
     * @param label   the command name or alias used
     * @param args    the subcommand arguments
     * @return true after handling the command or displaying an error
     */
    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String @NotNull [] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("reload")) {
            this.reloadConfiguration(sender);
        } else if (args[0].equalsIgnoreCase("update")) {
            this.downloadUpdate(sender);
        } else if (args[0].equalsIgnoreCase("debug")) {
            this.debug(sender, args.length > 1 && args[1].equalsIgnoreCase("dump"));
        } else {
            sender.sendMessage("§eUsage: /" + label + " <reload|update|debug [dump]>");
        }

        return true;
    }

    /**
     * Starts the debug log with a picture of the server and of every client, or stops it with a
     * last picture. {@code dump} adds a picture to a running log.
     */
    private void debug(@NotNull CommandSender sender, boolean dump) {
        if (dump) {
            if (!DebugLog.on()) {
                sender.sendMessage("§cThe debug log is off. Start it with /moderntags debug");
                return;
            }
            this.plugin.tags().debugDump();
            sender.sendMessage("§aThe state of every client was written to the debug log.");
            return;
        }
        if (DebugLog.on()) {
            DebugLog.log("command", sender.getName() + " stopped the log");
            this.plugin.tags().debugDump();
            final var file = DebugLog.stop();
            sender.sendMessage("§aDebug log stopped: §f" + file);
            return;
        }
        try {
            final var file = DebugLog.start(this.plugin.getDataFolder().toPath().resolve("debug"));
            DebugLog.log("command", sender.getName() + " started the log");
            DebugEnvironment.write(this.plugin);
            this.plugin.tags().debugDump();
            sender.sendMessage("§aDebug log started: §f" + file);
            sender.sendMessage("§eReproduce the problem, then run §f/moderntags debug §eagain to stop it.");
        } catch (IOException failure) {
            sender.sendMessage("§cThe debug log could not be created. See the console for details.");
            this.plugin.getLogger().log(Level.SEVERE, "Failed to create the debug log", failure);
        }
    }

    private void reloadConfiguration(@NotNull CommandSender sender) {
        try {
            this.plugin.reload();
            sender.sendMessage("§aModernTags configuration reloaded successfully!");
        } catch (RuntimeException error) {
            sender.sendMessage("§cFailed to reload configuration. See the console for details.");
            this.plugin.getLogger().log(Level.SEVERE, "Error reloading configuration", error);
        }
    }

    private void downloadUpdate(@NotNull CommandSender sender) {
        sender.sendMessage("§eChecking for updates...");
        this.updatesChecker.check(true).whenComplete((status, error) -> {
            if (error != null) {
                sender.sendMessage("§cFailed to check or download the update. See the console for details.");
                return;
            }
            sender.sendMessage(switch (status) {
                case NO_UPDATE -> "§aNo updates were found.";
                case DOWNLOADED -> "§aUpdate downloaded. Restart the server to install it.";
                case BUSY -> "§eAn update check or download is already in progress. Try again shortly.";
                default -> "§cThe update could not be downloaded. See the console for details.";
            });
        });
    }

    /**
     * Suggests permitted subcommands using the current configuration.
     * The update suggestion is hidden when automatic downloads are enabled.
     *
     * @param sender  the command sender
     * @param command the registered command
     * @param label   the command name or alias used
     * @param args    the arguments being completed
     * @return matching subcommands, or an empty list for later arguments
     */
    @Override
    public @NotNull List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String @NotNull [] args) {
        if (!sender.hasPermission("moderntags.admin")) return List.of();
        if (args.length == 2 && args[0].equalsIgnoreCase("debug") && DebugLog.on()) {
            return CommandUtils.tabComplete(args[1], List.of("dump"));
        }
        if (args.length != 1) return List.of();
        if (this.plugin.configValues().autoDownloadUpdates()) {
            return CommandUtils.tabComplete(args[0], List.of("reload", "debug"));
        }
        return CommandUtils.tabComplete(args[0], List.of("reload", "update", "debug"));
    }
}
