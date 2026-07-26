package com.cretezy.townychatdiscord;

import github.scarsz.discordsrv.DiscordSRV;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.Objects;

public final class TownyChatDiscordPlugin extends JavaPlugin {
    private TownSynchronizer synchronizer;
    private TownChatBridge townChatBridge;
    private FileConfiguration townsConfig;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadTownsConfig();
        if (getConfig().getString("guild-id", "").isBlank()) {
            getLogger().warning("guild-id is not configured; synchronization is disabled.");
        }
        synchronizer = new TownSynchronizer(this);
        townChatBridge = new TownChatBridge(this);
        DiscordSRV.api.subscribe(townChatBridge);
        PluginCommand command = Objects.requireNonNull(getCommand("townychatdiscord"));
        TownyChatDiscordCommand commandHandler = new TownyChatDiscordCommand(synchronizer);
        command.setExecutor(commandHandler);
        command.setTabCompleter(commandHandler);

        long interval = Math.max(10, getConfig().getLong("sync-interval-seconds", 60)) * 20L;
        long initialDelay = getConfig().getBoolean("reconcile-on-startup", true) ? 60L : 40L;
        getServer().getScheduler().runTaskTimer(this, synchronizer::reconcile, initialDelay, interval);
    }

    @Override
    public void onDisable() {
        if (townChatBridge != null) {
            DiscordSRV.api.unsubscribe(townChatBridge);
        }
    }

    FileConfiguration getTownsConfig() {
        return townsConfig;
    }

    void saveTownsConfig() {
        try {
            townsConfig.save(new File(getDataFolder(), "towns.yml"));
        } catch (IOException exception) {
            getLogger().warning("Could not save towns.yml: " + exception.getMessage());
        }
    }

    private void loadTownsConfig() {
        File file = new File(getDataFolder(), "towns.yml");
        if (!file.exists()) saveResource("towns.yml", false);
        townsConfig = YamlConfiguration.loadConfiguration(file);
    }
}
