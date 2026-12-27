package com.mystipixel.royalvotes.party;

import com.mystipixel.royalvotes.RoyalVotesPlugin;
import com.mystipixel.royalvotes.api.event.VotePartyEvent;
import com.mystipixel.royalvotes.data.Prize;
import com.mystipixel.royalvotes.data.VoteStore;
import com.mystipixel.royalvotes.hook.RewardCoins;
import com.mystipixel.royalvotes.reward.Reward;
import com.mystipixel.royalvotes.util.ConsoleCommands;
import com.mystipixel.royalvotes.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * The server-wide vote counter and the party it starts. A full counter makes a party "pending", which the
 * store remembers across restarts; it starts at once, or first waits for enough players and counts down.
 * Votes arriving meanwhile count towards the next one. Main thread.
 */
public final class VoteParty {

    private static final int NOT_COUNTING = -1;
    // anybody with the public key can send votes with made-up names
    private static final int MAX_VOTERS = 1000;

    private final RoyalVotesPlugin plugin;
    private final VoteStore store;
    private final RewardCoins coins;

    private boolean enabled;
    private int required;
    private final Set<Integer> announceAt = new HashSet<>();
    private String announce = "";
    private Reward playerReward = Reward.NONE;
    private List<String> globalCommands = List.of();
    private boolean commandsOnce;
    private String broadcast = "";
    private int minOnline;
    private String waitingMessage = "";
    private int countdownSeconds;
    private final Set<Integer> countdownAt = new HashSet<>();
    private String countdownMessage = "";
    private boolean rewardOfflineVoters;

    private int countdown = NOT_COUNTING;
    private boolean saidWaiting;
    // left over from before a restart: nobody is online yet, so it must not start before somebody is
    private boolean leftOver;

    public VoteParty(RoyalVotesPlugin plugin, VoteStore store, RewardCoins coins) {
        this.plugin = plugin;
        this.store = store;
        this.coins = coins;
        this.leftOver = store.partyPending();
    }

    public void reload(FileConfiguration config) {
        enabled = config.getBoolean("party.enabled", true);
        required = Math.max(1, config.getInt("party.required", 50));
        announceAt.clear();
        announceAt.addAll(config.getIntegerList("party.announce-remaining"));
        announce = config.getString("party.announce-message", "");
        playerReward = Reward.load(config.getConfigurationSection("party.player-reward"));
        globalCommands = List.copyOf(config.getStringList("party.global-commands"));
        // a config.yml from before this setting ran them on every server of a network, so without it that stays
        commandsOnce = config.getBoolean("party.global-commands-once", false);
        broadcast = config.getString("party.broadcast", "");
        minOnline = Math.max(0, config.getInt("party.min-online", 0));
        waitingMessage = config.getString("party.waiting-message");
        countdownSeconds = Math.max(0, config.getInt("party.countdown-seconds", 0));
        countdownAt.clear();
        countdownAt.addAll(config.getIntegerList("party.countdown-announce"));
        countdownMessage = config.getString("party.countdown-message");
        rewardOfflineVoters = config.getBoolean("party.reward-offline-voters", false);
        saidWaiting = false;
        countdown = Math.min(countdown, countdownSeconds);
    }

    /** Count a vote that has just arrived, whether or not its player is online. */
    public void count(String voter, Executor payouts) {
        if (!enabled) {
            return;
        }
        if (rewardOfflineVoters) {
            store.addPartyVoter(voter, maxVoters());
        }
        int count = store.partyCount() + 1;
        if (count >= required && !store.partyPending()) {
            fill(0);
            advance(payouts);
            return;
        }
        store.partyCount(count);
        announceProgress(count - 1, count);
    }

    /** Announce how many votes are left, if the counter came past a number that is announced. */
    public void announceProgress(int before, int count) {
        if (!enabled || announce.isEmpty()) {
            return;
        }
        for (int now = Math.min(count, required - 1); now > before; now--) {
            int remaining = required - now;
            if (announceAt.contains(remaining)) {
                Bukkit.broadcast(Text.chat(announce
                        .replace("%remaining%", String.valueOf(remaining))
                        .replace("%required%", String.valueOf(required))));
                return;
            }
        }
    }

    /** For {@code /royalvotes party start}: does not wait for players, but does count down. */
    public void startFromCommand(Executor payouts) {
        if (!store.partyPending()) {
            fill(0);
        }
        if (countdownSeconds > 0 && countdown == NOT_COUNTING) {
            beginCountdown();
        } else if (countdownSeconds == 0) {
            payouts.execute(this::start);
        }
    }

    /** Once a second: a pending party that waits for players, or counts down. */
    public void tick() {
        if (!enabled && countdown == NOT_COUNTING || !store.partyPending()) {
            return;
        }
        if (countdown == NOT_COUNTING) {
            advance(Runnable::run);
            return;
        }
        countdown--;
        if (countdown <= 0) {
            start();
        } else {
            announceCountdown(countdown, false);
        }
    }

    private void fill(int nextCount) {
        store.partyPending(nextCount);
        saidWaiting = false;
        countdown = NOT_COUNTING;
    }

    private void advance(Executor payouts) {
        int online = (int) Bukkit.getOnlinePlayers().stream().filter(plugin.votes()::isReady).count();
        if (online < Math.max(minOnline, leftOver ? 1 : 0)) {
            if (!saidWaiting && online > 0) {
                announceWaiting(online);
            }
            saidWaiting |= online > 0;
        } else if (countdownSeconds > 0) {
            beginCountdown();
        } else {
            payouts.execute(this::start);
        }
    }

    private void beginCountdown() {
        countdown = countdownSeconds;
        announceCountdown(countdown, true);
    }

    /** @param first whether the countdown begins with this, which is always announced */
    public void announceCountdown(int seconds, boolean first) {
        if (!countdownMessage.isEmpty() && (first || countdownAt.contains(seconds))) {
            Bukkit.broadcast(Text.chat(countdownMessage.replace("%seconds%", String.valueOf(seconds))));
        }
    }

    public void announceWaiting(int online) {
        if (!waitingMessage.isEmpty()) {
            Bukkit.broadcast(Text.chat(waitingMessage
                    .replace("%needed%", String.valueOf(minOnline))
                    .replace("%online%", String.valueOf(online))));
        }
    }

    private void start() {
        if (!store.partyPending()) {
            return;
        }
        countdown = NOT_COUNTING;
        leftOver = false;
        List<Player> players = List.copyOf(Bukkit.getOnlinePlayers());
        List<Player> payable = players.stream().filter(plugin.votes()::canBePaid).toList();
        queueForAbsent(store.startPendingParty(), players, payable);
        if (store.partyCount() >= required) {
            // filled again while this one was waiting
            fill(store.partyCount() - required);
        }
        // before anything is paid, so a crash cannot hold the same party again
        store.saveIfDirty(true);

        begin(players);
        runGlobalCommands();
        if (!playerReward.isEmpty()) {
            payable.forEach(this::reward);
            plugin.votes().saveAfterParty(payable);
        }
        for (Player player : players) {
            if (!payable.contains(player)) {
                plugin.votes().deliverQueued(player);
            }
        }
    }

    /** Tells this server that a party has started: the broadcast and the event. */
    public void begin(List<Player> players) {
        if (!broadcast.isEmpty()) {
            Bukkit.broadcast(Text.chat(broadcast));
        }
        Bukkit.getPluginManager().callEvent(new VotePartyEvent(players));
    }

    public void runGlobalCommands() {
        globalCommands.forEach(ConsoleCommands::run);
    }

    // offline voters, players who joined a moment ago, whose data other plugins may still be loading, and those whose
    // RoyalSkyblock profile can't take the reward
    private void queueForAbsent(List<String> voters, List<Player> online, List<Player> payable) {
        if (playerReward.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<Prize> prizes = new ArrayList<>();
        for (Player player : online) {
            if (!payable.contains(player)) {
                prizes.add(new Prize(Prize.Kind.PARTY, player.getUniqueId(), player.getName(), 0, 0, "", now));
            }
        }
        if (!rewardOfflineVoters) {
            voters = List.of();
        }
        for (String voter : voters) {
            if (online.stream().noneMatch(player -> plugin.votes().isNameOf(voter, player.getName()))) {
                prizes.add(new Prize(Prize.Kind.PARTY, null, voter, 0, 0, "", now));
            }
        }
        store.addPrizes(prizes);
    }

    /** The party reward, for a player at the party or one who voted for it and joined later. */
    public void reward(Player player) {
        coins.measure(player, "party-reward", null,
                () -> playerReward.give(player, Map.of("player", player.getName())));
    }

    public boolean enabled() {
        return enabled;
    }

    public int required() {
        return required;
    }

    public int minOnline() {
        return minOnline;
    }

    public long countdownMillis() {
        return countdownSeconds * 1000L;
    }

    public boolean rewardsOfflineVoters() {
        return rewardOfflineVoters && !playerReward.isEmpty();
    }

    public boolean hasGlobalCommands() {
        return !globalCommands.isEmpty();
    }

    /** With servers sharing a database: whether one of them runs the commands, instead of each its own. */
    public boolean commandsOnce() {
        return commandsOnce;
    }

    public boolean hasReward() {
        return !playerReward.isEmpty();
    }

    /** How many names to remember per party. */
    public int maxVoters() {
        return Math.max(MAX_VOTERS, 2 * required);
    }
}
