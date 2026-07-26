package com.cretezy.townychatdiscord;

import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class TownyChatDiscordCommand implements CommandExecutor, TabCompleter {
    private final TownSynchronizer synchronizer;

    TownyChatDiscordCommand(TownSynchronizer synchronizer) {
        this.synchronizer = synchronizer;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reconcile")) {
            if (synchronizer.reconcile()) {
                sender.sendMessage(ChatColor.GREEN + "Towny Discord reconciliation started.");
            } else {
                sender.sendMessage(ChatColor.YELLOW + "Reconciliation is unavailable or already running.");
            }
            return true;
        }
        sender.sendMessage(ChatColor.YELLOW + "Usage: /townychatdiscord reconcile");
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, String[] args) {
        if (args.length != 1) return Collections.emptyList();
        return "reconcile".startsWith(args[0].toLowerCase(Locale.ROOT)) ? List.of("reconcile") : Collections.emptyList();
    }
}
