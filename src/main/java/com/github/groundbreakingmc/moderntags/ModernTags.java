package com.github.groundbreakingmc.moderntags;

import com.github.groundbreakingmc.moderntags.command.ModernTagsCommand;
import com.github.groundbreakingmc.moderntags.config.ConfigValues;
import com.github.groundbreakingmc.moderntags.debug.DebugLog;
import com.github.groundbreakingmc.moderntags.hook.LibsDisguisesHook;
import com.github.groundbreakingmc.moderntags.hook.TabHook;
import com.github.groundbreakingmc.moderntags.listener.OnlinePlayers;
import com.github.groundbreakingmc.moderntags.listener.PacketListener;
import com.github.groundbreakingmc.moderntags.render.TagManager;
import com.github.groundbreakingmc.moderntags.text.TagTextResolver;
import com.github.groundbreakingmc.mylib.updateschecker.UpdatesChecker;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import net.milkbowl.vault.chat.Chat;
import org.bstats.bukkit.Metrics;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;

public final class ModernTags extends JavaPlugin {

    private TagTextResolver tagTextResolver;
    private volatile ConfigValues configValues;
    private PacketListenerCommon packetListener;
    private Metrics metrics;
    private TagManager tags;

    @Override
    public void onEnable() {
        this.saveDefaultConfig();

        this.tagTextResolver = this.createTagTextResolver();
        this.reload();

        final var disguises = this.getServer().getPluginManager().isPluginEnabled("LibsDisguises")
                ? new LibsDisguisesHook() : null;
        this.tags = new TagManager(this, disguises);
        this.packetListener = PacketEvents.getAPI().getEventManager().registerListener(
                new PacketListener(this, this.tags, disguises != null));
        this.tags.start();
        OnlinePlayers.track(this, this.tags, disguises);
        TabHook.resendTeams(this.getLogger());

        final var updatesChecker = new UpdatesChecker(this,
                "https://raw.githubusercontent.com/groundbreakingmc/ModernTags/main/update.txt",
                !this.configValues.autoDownloadUpdates() ? "/moderntags update" : "");
        this.getCommand("moderntags").setExecutor(new ModernTagsCommand(this, updatesChecker));

        this.metrics = new Metrics(this, 34701);
        if (this.configValues.checkForUpdates()) {
            updatesChecker.check(this.configValues.autoDownloadUpdates());
        }
    }

    @Override
    public void onDisable() {
        if (DebugLog.on()) DebugLog.log("disable", "onDisable started");
        if (this.metrics != null) this.metrics.shutdown();
        if (this.packetListener != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(this.packetListener);
        }
        if (this.tags != null) this.tags.close();
        // The log thread belongs to this class loader, which PlugMan may close.
        DebugLog.stop();
    }

    /** The tag manager; null before {@link #onEnable} completes. */
    public TagManager tags() {
        return this.tags;
    }

    @Override
    public void saveDefaultConfig() {
        final var configFile = new File(getDataFolder(), "config.yml");
        if (!configFile.exists()) {
            saveResource("config.yml", false);
            saveResource("tags/default.yml", false);
            saveResource("tags/default-legacy.yml", false);
            saveResource("tags/vip.yml", false);
        }
    }

    /** Reloads synchronously on the server thread; a load error preserves the previous configuration. */
    public void reload() {
        this.configValues = ConfigValues.of(this.getDataFolder(), this::getResource, this.tagTextResolver,
                this.getLogger());
    }

    public TagTextResolver tagTextResolver() {
        return this.tagTextResolver;
    }

    public ConfigValues configValues() {
        return this.configValues;
    }

    private TagTextResolver createTagTextResolver() {
        final var pm = getServer().getPluginManager();
        final var chat = pm.getPlugin("Vault") != null
                ? getServer().getServicesManager().load(Chat.class) : null;
        return new TagTextResolver(
                getLogger(),
                chat,
                pm.getPlugin("PlaceholderAPI") != null
        );
    }
}
