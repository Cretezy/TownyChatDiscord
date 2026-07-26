package com.cretezy.townychatdiscord;

import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.object.Resident;
import com.palmergames.bukkit.towny.object.Town;
import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.api.Subscribe;
import github.scarsz.discordsrv.api.events.DiscordGuildMessageReceivedEvent;
import github.scarsz.discordsrv.api.events.GameChatMessagePreProcessEvent;
import github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel;
import github.scarsz.discordsrv.dependencies.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import github.scarsz.discordsrv.util.WebhookUtil;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

import java.util.Objects;
import java.util.UUID;

/** Bridges TownyChat's shared town channel by resolving the sender's actual Towny town. */
final class TownChatBridge {
    private final TownyChatDiscordPlugin plugin;

    TownChatBridge(TownyChatDiscordPlugin plugin) {
        this.plugin = plugin;
    }

    @Subscribe
    public void onTownyChatMessage(GameChatMessagePreProcessEvent event) {
        if (!enabled() || event.getChannel() == null || !event.getChannel().equalsIgnoreCase(townyChatChannelName())) return;

        // Suppress DiscordSRV's one-static-channel forwarding; the scheduled task forwards to
        // the specific town channel after safely reading Towny state on the server thread.
        event.setCancelled(true);
        UUID playerId = event.getPlayer().getUniqueId();
        String message = event.getMessageComponent() == null
                ? ""
                : PlainTextComponentSerializer.plainText().serialize(event.getMessageComponent());
        Bukkit.getScheduler().runTask(plugin, () -> forwardMinecraftMessage(playerId, message));
    }

    @Subscribe
    public void onDiscordMessage(DiscordGuildMessageReceivedEvent event) {
        if (!enabled() || event.getAuthor().isBot() || event.getMessage().isWebhookMessage()) return;
        String townId = townIdForChannel(event.getChannel().getId());
        if (townId == null) return;

        UUID minecraftId = DiscordSRV.getPlugin().getAccountLinkManager().getUuid(event.getAuthor().getId());
        if (minecraftId == null) return;
        String senderName = event.getMember() == null ? event.getAuthor().getName() : event.getMember().getEffectiveName();
        String message = event.getMessage().getContentDisplay();
        Bukkit.getScheduler().runTask(plugin, () -> forwardDiscordMessage(townId, minecraftId, senderName, message));
    }

    private void forwardMinecraftMessage(UUID playerId, String message) {
        Player player = Bukkit.getPlayer(playerId);
        if (player == null) return;
        Town town = TownyAPI.getInstance().getTown(player);
        if (town == null) return;
        TextChannel channel = channelForTown(town.getUUID().toString());
        if (channel != null) {
            // This is DiscordSRV's normal webhook delivery path, including its configured avatar
            // and player-name handling, rather than an imitation sent by this plugin.
            WebhookUtil.deliverMessage(channel, player, message);
        }
    }

    private void forwardDiscordMessage(String townId, UUID minecraftId, String senderName, String message) {
        Town town;
        try {
            town = TownyAPI.getInstance().getTown(UUID.fromString(townId));
        } catch (IllegalArgumentException ignored) {
            return;
        }
        if (town == null) return;

        Resident sender = TownyAPI.getInstance().getResident(minecraftId);
        Town senderTown = sender == null ? null : TownyAPI.getInstance().getResidentTownOrNull(sender);
        // A linked account may write only to the channel for its current Towny town.
        if (senderTown == null || !senderTown.getUUID().equals(town.getUUID())) return;

        String formatted = formatIncoming(senderName, town.getName(), message);
        for (Resident resident : town.getResidents()) {
            Player player = Bukkit.getPlayer(resident.getUUID());
            if (player != null) player.sendMessage(formatted);
        }
        if (plugin.getConfig().getBoolean("town-chat-bridge.include-towny-spies", true)) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (!town.hasResident(player.getName()) && player.hasPermission("towny.chat.spy")) {
                    player.sendMessage(formatted);
                }
            }
        }
    }

    private TextChannel channelForTown(String townId) {
        String id = plugin.getTownsConfig().getString("towns." + townId + ".channel-id", "");
        return id.isBlank() ? null : DiscordSRV.getPlugin().getJda().getTextChannelById(id);
    }

    private String townIdForChannel(String channelId) {
        var towns = plugin.getTownsConfig().getConfigurationSection("towns");
        if (towns == null) return null;
        for (String townId : towns.getKeys(false)) {
            if (!towns.getBoolean(townId + ".archived", false)
                    && channelId.equals(towns.getString(townId + ".channel-id"))) return townId;
        }
        return null;
    }

    private String formatIncoming(String name, String town, String message) {
        String template = plugin.getConfig()
                .getString("town-chat-bridge.discord-to-minecraft-format", "&7[&bDiscord &7| &b%name%&7] &f%message%");
        template = Objects.requireNonNullElse(template, "&7[&bDiscord &7| &b%name%&7] &f%message%");
        String translatedTemplate = ChatColor.translateAlternateColorCodes('&', template);
        return translatedTemplate
                .replace("%name%", safeMinecraftText(name))
                .replace("%town%", safeMinecraftText(town))
                .replace("%message%", safeMinecraftText(message));
    }

    private String safeMinecraftText(String text) {
        return ChatColor.stripColor(text == null ? "" : text);
    }

    private boolean enabled() {
        return plugin.getConfig().getBoolean("town-chat-bridge.enabled", true);
    }

    private String townyChatChannelName() {
        return Objects.requireNonNullElse(plugin.getConfig().getString("town-chat-bridge.townychat-channel-name", "town"), "town");
    }
}
