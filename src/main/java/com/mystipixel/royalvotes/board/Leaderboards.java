package com.mystipixel.royalvotes.board;

import com.mystipixel.royalvotes.RoyalVotesPlugin;
import com.mystipixel.royalvotes.data.Period;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.data.Prize;
import com.mystipixel.royalvotes.data.VoteRules;
import com.mystipixel.royalvotes.data.VoteStore;
import com.mystipixel.royalvotes.hook.RewardCoins;
import com.mystipixel.royalvotes.reward.Reward;
import com.mystipixel.royalvotes.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Weekly and monthly top voters. When a period ends its winners get a {@link Prize}, paid at once if they are
 * online and otherwise when they join, and the next period starts from zero. Main thread.
 */
public final class Leaderboards {

    private static final Pattern PLACE = Pattern.compile("%(player|votes)_(\\d{1,3})%");

    private record Board(Map<Integer, Reward> rewards, List<String> broadcast) {
        static final Board NONE = new Board(Map.of(), List.of());
    }

    private final RoyalVotesPlugin plugin;
    private final VoteStore store;
    private final RewardCoins coins;
    private final Map<Period, Board> boards = new EnumMap<>(Period.class);

    public Leaderboards(RoyalVotesPlugin plugin, VoteStore store, RewardCoins coins) {
        this.plugin = plugin;
        this.store = store;
        this.coins = coins;
    }

    public void reload(FileConfiguration config) {
        for (Period period : Period.values()) {
            String path = "leaderboards." + period.id();
            Map<Integer, Reward> rewards = new LinkedHashMap<>();
            ConfigurationSection places = config.getConfigurationSection(path + ".rewards");
            if (places != null) {
                for (String place : places.getKeys(false)) {
                    if (place.matches("[1-9]\\d{0,2}")) {
                        rewards.put(Integer.parseInt(place), Reward.load(places.getConfigurationSection(place)));
                    } else {
                        plugin.getLogger().warning(path + ".rewards." + place + ": expected a place such as 1;"
                                + " skipped.");
                    }
                }
            }
            boards.put(period, new Board(rewards, List.copyOf(config.getStringList(path + ".broadcast"))));
        }
    }

    /**
     * Close every period that is over. Called before each vote is counted, so no vote of the new period can
     * land in the old one.
     *
     * @return whether anybody won something
     */
    public boolean closeFinished(VoteRules rules) {
        boolean won = false;
        for (Period period : Period.values()) {
            long now = period.keyOf(rules.dayOf(System.currentTimeMillis()));
            long open = store.period(period);
            if (open == now) {
                continue;
            }
            long steps = open == Period.UNSET ? 0 : period.steps(open, now);
            if (steps > 0) {
                won |= close(period, open);
            } else if (steps == -1) {
                // the timezone setting or the clock moved back across the boundary: this period is paid already
                continue;
            }
            store.period(period, now);
            store.saveIfDirty(true);
        }
        return won;
    }

    private boolean close(Period period, long key) {
        Board board = boards.getOrDefault(period, Board.NONE);
        List<PlayerStats> standing = store.standing(period);
        if (standing.isEmpty()) {
            return false;
        }
        String label = period.label(key);
        long now = System.currentTimeMillis();
        List<String> winners = new ArrayList<>();
        for (int place = 1; place <= standing.size(); place++) {
            Reward reward = board.rewards().get(place);
            if (reward != null && !reward.isEmpty()) {
                PlayerStats winner = standing.get(place - 1);
                store.addPrize(new Prize(Prize.kindOf(period), winner.uuid(), winner.name(), place,
                        winner.votes(period, key), label, now));
                winners.add(place + ". " + winner.name() + " (" + winner.votes(period, key) + ")");
            }
        }
        for (String line : board.broadcast()) {
            Bukkit.broadcast(Text.chat(fill(line, period, key, label, standing)));
        }
        // a clock that jumps ahead and is set back opens this period again, and must not pay it again
        standing.forEach(entry -> entry.votes(period, key, 0));
        if (!winners.isEmpty()) {
            plugin.getLogger().info("Top voters of " + period.id() + " " + label + ": "
                    + String.join(", ", winners) + ". Rewards are given when they are online.");
        }
        return !winners.isEmpty();
    }

    private static String fill(String line, Period period, long key, String label, List<PlayerStats> standing) {
        return PLACE.matcher(line.replace("%period%", label)).replaceAll(found -> {
            int place = Integer.parseInt(found.group(2));
            boolean name = found.group(1).equals("player");
            if (place < 1 || place > standing.size()) {
                return name ? "-" : "0";
            }
            PlayerStats entry = standing.get(place - 1);
            return Matcher.quoteReplacement(name ? entry.name() : String.valueOf(entry.votes(period, key)));
        });
    }

    /** The reward for a place, as config.yml has it now. */
    public void reward(Player player, Prize prize) {
        Period period = prize.kind() == Prize.Kind.WEEK ? Period.WEEK : Period.MONTH;
        Reward reward = boards.getOrDefault(period, Board.NONE).rewards().get(prize.rank());
        if (reward == null) {
            plugin.getLogger().warning(player.getName() + " won place " + prize.rank() + " of " + period.id() + " "
                    + prize.period() + ", but leaderboards." + period.id() + ".rewards." + prize.rank()
                    + " is no longer in config.yml; nothing was given.");
            return;
        }
        coins.measure(player, "top-voter-reward", period.id(), () -> reward.give(player, Map.of(
                "player", player.getName(),
                "place", String.valueOf(prize.rank()),
                "votes", String.valueOf(prize.votes()),
                "period", prize.period())));
    }

    public int rewardCount() {
        return boards.values().stream().mapToInt(board -> board.rewards().size()).sum();
    }
}
