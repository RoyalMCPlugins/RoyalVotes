package com.mystipixel.royalvotes.hook;

import com.mystipixel.royalcommon.config.Durations;
import com.mystipixel.royalvotes.RoyalVotesPlugin;
import com.mystipixel.royalvotes.data.Period;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.site.VoteSite;
import com.mystipixel.royalvotes.site.VoteSites;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code %royalvotes_...%}. Only ever loaded once PlaceholderAPI is confirmed present, so the plugin
 * itself never links against it.
 */
public final class VotesExpansion extends PlaceholderExpansion {

    private static final Pattern RANKED = Pattern.compile("top_(?:(week|month)_)?(name|votes)_(\\d+)");

    private final RoyalVotesPlugin plugin;

    public VotesExpansion(RoyalVotesPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String getIdentifier() {
        return "royalvotes";
    }

    @Override
    public String getAuthor() {
        return "Mystipixel";
    }

    @Override
    public String getVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    @Override
    public boolean persist() {
        return true;                             // survive /papi reload
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        switch (params) {
            case "party_current":
                return String.valueOf(plugin.store().partyCount());
            case "party_required":
                return String.valueOf(plugin.votes().partyRequired());
            case "party_remaining":
                return String.valueOf(Math.max(0, plugin.votes().partyRequired() - plugin.store().partyCount()));
            case "party_waiting":
                return String.valueOf(plugin.store().partyPending());
            case "sites_total":
                return String.valueOf(plugin.sites().trackedCount());
            default:
                break;
        }
        Matcher ranked = RANKED.matcher(params);
        if (ranked.matches()) {
            Period period = ranked.group(1) == null ? null
                    : ranked.group(1).equals("week") ? Period.WEEK : Period.MONTH;
            boolean name = ranked.group(2).equals("name");
            int rank;
            try {
                rank = Integer.parseInt(ranked.group(3));
            } catch (NumberFormatException notNumber) {
                return null;
            }
            List<PlayerStats> top = period == null ? plugin.store().top() : plugin.store().top(period);
            if (rank < 1 || rank > top.size()) {
                return name ? "-" : "0";
            }
            PlayerStats entry = top.get(rank - 1);
            return name ? entry.name() : String.valueOf(period == null ? entry.total()
                    : entry.votes(period, plugin.store().period(period)));
        }

        if (player == null) {
            return "";
        }
        PlayerStats stats = plugin.store().peek(player.getUniqueId());
        long now = System.currentTimeMillis();
        if (params.startsWith("next_")) {
            VoteSite site = plugin.sites().find(params.substring("next_".length()));
            return site == null || !site.tracked() ? "" : time(VoteSites.waitMillis(site, stats, now));
        }
        return switch (params) {
            case "week" -> String.valueOf(stats == null ? 0
                    : stats.votes(Period.WEEK, plugin.store().period(Period.WEEK)));
            case "month" -> String.valueOf(stats == null ? 0
                    : stats.votes(Period.MONTH, plugin.store().period(Period.MONTH)));
            case "can_vote" -> String.valueOf(plugin.votes().canVote(stats));
            case "sites_ready" -> String.valueOf(plugin.sites().ready(stats, now).size());
            case "next" -> plugin.sites().anyTracked() ? time(plugin.sites().nextWaitMillis(stats, now)) : "";
            case "total" -> String.valueOf(stats == null ? 0 : stats.total());
            case "streak" -> String.valueOf(plugin.votes().liveStreak(stats));
            case "best_streak" -> String.valueOf(stats == null ? 0 : stats.bestStreak());
            case "voted_today" -> String.valueOf(plugin.votes().votedToday(stats));
            case "pending" -> player.getName() == null ? "0"
                    : String.valueOf(plugin.votes().queued(player.getName()).size());
            default -> null;
        };
    }

    private String time(long waitMillis) {
        return waitMillis == 0 ? plugin.message("site.now") : Durations.format(waitMillis);
    }
}
