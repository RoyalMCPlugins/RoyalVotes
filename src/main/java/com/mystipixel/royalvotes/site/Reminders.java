package com.mystipixel.royalvotes.site;

import com.mystipixel.royalvotes.RoyalVotesPlugin;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Tells players that they can vote: once after they join, and again every so often if that is set. */
public final class Reminders {

    private final RoyalVotesPlugin plugin;
    // online players only: when they were last reminded, or joined
    private final Map<UUID, Long> last = new HashMap<>();
    private boolean enabled;
    private long repeatMillis;
    private List<String> messages = List.of();
    private List<String> repeatMessages = List.of();

    public Reminders(RoyalVotesPlugin plugin) {
        this.plugin = plugin;
    }

    public void reload(FileConfiguration config) {
        enabled = config.getBoolean("reminder.enabled", true);
        repeatMillis = Math.max(0, config.getLong("reminder.repeat-minutes", 0)) * 60_000L;
        messages = List.copyOf(config.getStringList("reminder.messages"));
        repeatMessages = List.copyOf(config.getStringList("reminder.repeat-messages"));
    }

    /** @param votesWaiting whether votes of today are about to be paid to the player */
    public void joined(Player player, boolean votesWaiting) {
        last.put(player.getUniqueId(), System.currentTimeMillis());
        PlayerStats stats = plugin.store().peek(player.getUniqueId());
        if (enabled && !votesWaiting && !plugin.votes().votedToday(stats)) {
            send(player, stats, messages);
        }
    }

    /** Once a minute. */
    public void tick() {
        last.keySet().removeIf(uuid -> Bukkit.getPlayer(uuid) == null);
        if (!enabled || repeatMillis == 0) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Player player : Bukkit.getOnlinePlayers()) {
            Long reminded = last.putIfAbsent(player.getUniqueId(), now);
            // half a minute early rather than a whole one late
            if (reminded == null || now - reminded < repeatMillis - 30_000L) {
                continue;
            }
            PlayerStats stats = plugin.store().peek(player.getUniqueId());
            // a vote of today may be waiting for the player to switch profiles
            if (plugin.votes().canVote(stats) && !plugin.votes().queuedToday(player.getName())) {
                last.put(player.getUniqueId(), now);
                // without site timers this only runs for players who have not voted today, as on joining
                send(player, stats, plugin.sites().anyTracked() ? repeatMessages : messages);
            }
        }
    }

    private void send(Player player, PlayerStats stats, List<String> lines) {
        List<VoteSite> ready = plugin.sites().ready(stats, System.currentTimeMillis());
        String names = ready.stream().map(VoteSite::name).collect(Collectors.joining(", "));
        for (String line : lines) {
            player.sendMessage(Text.chat(Text.fill(line, "sites", names, "sites_ready", String.valueOf(ready.size()))));
        }
    }
}
