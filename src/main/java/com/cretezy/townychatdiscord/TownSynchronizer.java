package com.cretezy.townychatdiscord;

import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.object.Resident;
import com.palmergames.bukkit.towny.object.Town;
import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.dependencies.jda.api.JDA;
import github.scarsz.discordsrv.dependencies.jda.api.Permission;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Guild;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Member;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Role;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Category;
import github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Reconciliation avoids relying on Towny implementation events and also repairs manual Discord edits. */
final class TownSynchronizer {
    private final TownyChatDiscordPlugin plugin;
    private final Set<String> pendingCreations = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingArchives = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingDeletions = ConcurrentHashMap.newKeySet();
    private boolean reconciling;

    TownSynchronizer(TownyChatDiscordPlugin plugin) {
        this.plugin = plugin;
    }

    boolean reconcile() {
        if (reconciling) return false;
        String guildId = Objects.requireNonNullElse(plugin.getConfig().getString("guild-id", ""), "");
        if (guildId.isBlank() || !DiscordSRV.isReady) return false;
        DiscordSRV discordSrv = DiscordSRV.getPlugin();
        JDA jda = discordSrv == null ? null : discordSrv.getJda();
        if (jda == null) return false;
        Guild guild = jda.getGuildById(guildId);
        if (guild == null) {
            plugin.getLogger().warning("Discord guild " + guildId + " is unavailable to DiscordSRV's bot.");
            return false;
        }
        reconciling = true;
        try {
            Set<String> live = new HashSet<>();
            Collection<Town> towns = TownyAPI.getInstance().getTowns();
            for (Town town : towns) {
                String townId = town.getUUID().toString();
                live.add(townId);
                provision(guild, town);
            }
            syncResidents(guild, towns);
            archiveMissing(guild, live);
            cleanupArchives(guild);
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Towny reconciliation failed: " + exception.getMessage());
        } finally {
            reconciling = false;
        }
        return true;
    }

    private void provision(Guild guild, Town town) {
        FileConfiguration townsConfig = plugin.getTownsConfig();
        String townId = town.getUUID().toString();
        String path = "towns." + townId;
        String roleName = roleName(town.getName());
        if (pendingCreations.contains(townId)) return;
        Role role = roleById(guild, townsConfig.getString(path + ".role-id", ""));
        if (role == null) {
            pendingCreations.add(townId);
            guild.createRole().setName(roleName).reason("Towny town provisioning").queue(created -> {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (TownyAPI.getInstance().getTown(town.getUUID()) == null) {
                        pendingCreations.remove(townId);
                        created.delete().reason("Town was deleted during provisioning").queue(null, error ->
                                logDiscordFailure("town " + townId + " stale role cleanup", error));
                        return;
                    }
                    persist(path + ".role-id", created.getId());
                    provisionChannel(guild, town, path, created, townId, true);
                });
            }, error -> {
                pendingCreations.remove(townId);
                logDiscordFailure("town " + townId + " role creation", error);
            });
        } else {
            if (!role.getName().equals(roleName)) {
                role.getManager().setName(roleName).queue(null, error ->
                        logDiscordFailure("town " + townId + " role rename", error));
            }
            provisionChannel(guild, town, path, role, townId, false);
        }
    }

    private void provisionChannel(Guild guild, Town town, String path, Role role, String townId, boolean creationPending) {
        TextChannel channel = channelById(guild, plugin.getTownsConfig().getString(path + ".channel-id", ""));
        String desiredName = channelName(town.getName());
        if (channel != null) {
            if (!channel.getName().equals(desiredName)) {
                channel.getManager().setName(desiredName).queue(null, error ->
                        logDiscordFailure("town " + townId + " channel rename", error));
            }
            applyPrivatePermissions(channel, guild, role);
            if (creationPending) pendingCreations.remove(townId);
            return;
        }
        if (!creationPending && !pendingCreations.add(townId)) return;
        Category category = category(guild);
        guild.createTextChannel(desiredName, category).queue(created -> {
            persist(path + ".channel-id", created.getId());
            applyPrivatePermissions(created, guild, role);
            pendingCreations.remove(townId);
        }, error -> {
            pendingCreations.remove(townId);
            logDiscordFailure("town " + townId + " channel creation", error);
        });
    }

    private void applyPrivatePermissions(TextChannel channel, Guild guild, Role role) {
        channel.upsertPermissionOverride(guild.getPublicRole())
                .deny(Permission.VIEW_CHANNEL, Permission.MESSAGE_WRITE)
                .queue(null, error -> logDiscordFailure("channel " + channel.getId() + " public permission update", error));
        channel.upsertPermissionOverride(role)
                .grant(Permission.VIEW_CHANNEL, Permission.MESSAGE_WRITE, Permission.MESSAGE_HISTORY)
                .queue(null, error -> logDiscordFailure("channel " + channel.getId() + " town role permission update", error));
    }

    private void syncResidents(Guild guild, Collection<Town> towns) {
        Map<String, Role> townRoles = new HashMap<>();
        Map<String, String> expectedTownByDiscordId = new HashMap<>();
        for (Town town : towns) {
            Role role = roleById(guild, plugin.getTownsConfig().getString("towns." + town.getUUID() + ".role-id", ""));
            if (role != null) townRoles.put(town.getUUID().toString(), role);
        }
        for (Resident resident : TownyAPI.getInstance().getResidents()) {
            String discordId = DiscordSRV.getPlugin().getAccountLinkManager().getDiscordId(resident.getUUID());
            if (discordId == null) continue;
            Town currentTown = TownyAPI.getInstance().getResidentTownOrNull(resident);
            String expectedTownId = currentTown == null ? null : currentTown.getUUID().toString();
            expectedTownByDiscordId.put(discordId, expectedTownId);
        }
        if (townRoles.isEmpty()) return;

        guild.findMembersWithRoles(townRoles.values())
                .onSuccess(members -> {
                    Set<String> seen = new HashSet<>();
                    for (Member member : members) {
                        seen.add(member.getId());
                        syncMemberRoles(guild, member, expectedTownByDiscordId.get(member.getId()), townRoles);
                    }
                    for (Map.Entry<String, String> entry : expectedTownByDiscordId.entrySet()) {
                        if (entry.getValue() == null || seen.contains(entry.getKey())) continue;
                        guild.retrieveMemberById(entry.getKey()).queue(member ->
                                syncMemberRoles(guild, member, entry.getValue(), townRoles), error ->
                                logDiscordFailure("linked member " + entry.getKey() + " lookup", error));
                    }
                })
                .onError(error -> logDiscordFailure("managed role member lookup", error));
    }

    private void syncMemberRoles(Guild guild, Member member, String expectedTownId, Map<String, Role> townRoles) {
        for (Map.Entry<String, Role> entry : townRoles.entrySet()) {
            boolean hasRole = member.getRoles().contains(entry.getValue());
            if (entry.getKey().equals(expectedTownId) && !hasRole) {
                guild.addRoleToMember(member, entry.getValue()).queue(null, error ->
                        logDiscordFailure("member " + member.getId() + " role add", error));
            } else if (!entry.getKey().equals(expectedTownId) && hasRole) {
                guild.removeRoleFromMember(member, entry.getValue()).queue(null, error ->
                        logDiscordFailure("member " + member.getId() + " role removal", error));
            }
        }
    }

    private void archiveMissing(Guild guild, Set<String> live) {
        if (!plugin.getConfig().getBoolean("archive-deleted-towns", true)) return;
        ConfigurationSection towns = plugin.getTownsConfig().getConfigurationSection("towns");
        if (towns == null) return;
        for (String townId : towns.getKeys(false)) {
            if (live.contains(townId) || towns.getBoolean(townId + ".archived", false)) continue;
            if (!pendingArchives.add(townId)) continue;
            String path = "towns." + townId;
            TextChannel channel = channelById(guild, towns.getString(townId + ".channel-id", ""));
            Role role = roleById(guild, towns.getString(townId + ".role-id", ""));
            int operationCount = (channel == null ? 0 : 2) + (role == null ? 0 : 1);
            AtomicInteger pending = new AtomicInteger(operationCount);
            AtomicBoolean failed = new AtomicBoolean();
            Runnable completed = () -> {
                if (pending.decrementAndGet() == 0 && !failed.get()) persistArchived(path, townId);
            };
            java.util.function.Consumer<Throwable> failure = error -> {
                failed.set(true);
                pendingArchives.remove(townId);
                logDiscordFailure("town " + townId + " archive", error);
            };
            if (channel != null) {
                channel.getManager().setName(archiveName(channel.getName())).queue(ignored -> completed.run(), failure);
                channel.upsertPermissionOverride(guild.getPublicRole())
                        .deny(Permission.VIEW_CHANNEL, Permission.MESSAGE_WRITE)
                        .queue(ignored -> completed.run(), failure);
            }
            if (role != null) {
                role.delete().reason("Towny town was deleted").queue(ignored -> completed.run(), failure);
            }
            if (operationCount == 0) persistArchived(path, townId);
        }
    }

    private void cleanupArchives(Guild guild) {
        int days = plugin.getConfig().getInt("archive-days", 7);
        if (days <= 0) return;
        ConfigurationSection towns = plugin.getTownsConfig().getConfigurationSection("towns");
        if (towns == null) return;
        long cutoff = Instant.now().minusSeconds(days * 86_400L).toEpochMilli();
        for (String id : new HashSet<>(towns.getKeys(false))) {
            String path = "towns." + id;
            long archivedAt = towns.getLong(id + ".archived-at", 0L);
            if (!towns.getBoolean(id + ".archived", false) || archivedAt <= 0L || archivedAt > cutoff) continue;
            TextChannel channel = channelById(guild, towns.getString(id + ".channel-id", ""));
            if (channel == null) {
                removeMapping(path, id);
            } else if (pendingDeletions.add(id)) {
                channel.delete().reason("Town archive retention expired").queue(ignored -> removeMapping(path, id), error -> {
                    pendingDeletions.remove(id);
                    logDiscordFailure("town " + id + " archive deletion", error);
                });
            }
        }
    }

    private Category category(Guild guild) {
        String id = Objects.requireNonNullElse(plugin.getConfig().getString("category-id", ""), "");
        if (id.isBlank()) return null;
        Category category = guild.getCategoryById(id);
        if (category == null) plugin.getLogger().warning("Configured Discord category " + id + " was not found; creating town channels at guild root.");
        return category;
    }

    private Role roleById(Guild guild, String id) {
        return id == null || id.isBlank() ? null : guild.getRoleById(id);
    }

    private TextChannel channelById(Guild guild, String id) {
        return id == null || id.isBlank() ? null : guild.getTextChannelById(id);
    }

    private String channelName(String townName) {
        String prefix = Objects.requireNonNullElse(plugin.getConfig().getString("channel-prefix", "town-"), "");
        String normalized = (prefix + townName).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-").replaceAll("-+", "-");
        normalized = normalized.replaceAll("^-+|-+$", "");
        if (normalized.isBlank()) normalized = "town";
        return normalized.substring(0, Math.min(100, normalized.length()));
    }

    private String archiveName(String oldName) {
        String prefix = Objects.requireNonNullElse(plugin.getConfig().getString("archive-prefix", "archived-"), "archived-");
        String normalizedPrefix = prefix.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-");
        if (oldName.startsWith(normalizedPrefix)) return oldName;
        return (normalizedPrefix + oldName).substring(0, Math.min(100, normalizedPrefix.length() + oldName.length()));
    }

    private String roleName(String townName) {
        String prefix = Objects.requireNonNullElse(plugin.getConfig().getString("role-prefix", "Town: "), "");
        String name = prefix + townName;
        if (name.isBlank()) name = "Town";
        return name.substring(0, Math.min(100, name.length()));
    }

    private void persist(String path, Object value) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            plugin.getTownsConfig().set(path, value);
            plugin.saveTownsConfig();
        });
    }

    private void persistArchived(String path, String townId) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            plugin.getTownsConfig().set(path + ".archived", true);
            plugin.getTownsConfig().set(path + ".archived-at", Instant.now().toEpochMilli());
            plugin.saveTownsConfig();
            pendingArchives.remove(townId);
        });
    }

    private void removeMapping(String path, String townId) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            plugin.getTownsConfig().set(path, null);
            plugin.saveTownsConfig();
            pendingDeletions.remove(townId);
        });
    }

    private void logDiscordFailure(String operation, Throwable error) {
        plugin.getLogger().warning("Discord " + operation + " failed: " + error.getMessage());
    }
}
