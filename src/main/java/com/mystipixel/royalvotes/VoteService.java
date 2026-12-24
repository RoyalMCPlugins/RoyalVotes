package com.mystipixel.royalvotes;

import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalvotes.data.PendingVote;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.data.Streaks;
import com.mystipixel.royalvotes.data.VoteStore;
import com.mystipixel.royalvotes.hook.RewardCoins;
import com.mystipixel.royalvotes.reward.Reward;
import com.mystipixel.royalvotes.reward.Thresholds;
import com.mystipixel.royalvotes.util.Text;
import com.vexsoftware.votifier.model.Vote;
import com.vexsoftware.votifier.model.VotifierEvent;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * What happens to a vote once it has arrived. Main-thread only. The party counter counts on arrival;
 * totals, streak, rewards and the {@link VotifierEvent} wait until the player is online, because reward
 * commands fail for offline players and libreforge's trigger ignores them.
 */
public final class VoteService {

    // Java names, plus the '.' or '*' prefix Geyser/Floodgate servers put on Bedrock players
    private static final Pattern USERNAME = Pattern.compile("[.*]?[A-Za-z0-9_]{1,16}");
    private static final Pattern UNSAFE_SERVICE = Pattern.compile("[^A-Za-z0-9._-]");

    private record Bonus(String id, double chance, Reward reward) {
    }

    private final RoyalVotesPlugin plugin;
    private final VoteStore store;
    private final SkyblockSave skyblock;
    private final RewardCoins coins;

    private ZoneId zone = ZoneId.systemDefault();
    private int maxQueued;
    private final Set<QueuedBatch> inFlight = ConcurrentHashMap.newKeySet();
    // joined, but offline.join-delay-ticks have not passed yet
    // counted, not a set: a quit and rejoin inside the delay leaves two join tasks running
    private final Map<UUID, Integer> joining = new HashMap<>();
    private long expireMillis;
    private Reward voteReward = Reward.NONE;
    private final Map<String, Reward> serviceRewards = new LinkedHashMap<>();
    private final List<Bonus> bonuses = new ArrayList<>();
    private boolean streaksEnabled;
    private int graceDays;
    private Thresholds streakRewards = new Thresholds();
    private Thresholds milestoneRewards = new Thresholds();
    private boolean partyEnabled;
    private int partyRequired;
    private final Set<Integer> partyAnnounceAt = new HashSet<>();
    private String partyAnnounce = "";
    private Reward partyPlayerReward = Reward.NONE;
    private List<String> partyGlobalCommands = List.of();
    private String partyBroadcast = "";

    public VoteService(RoyalVotesPlugin plugin, VoteStore store) {
        this.plugin = plugin;
        this.store = store;
        this.skyblock = SkyblockSave.register(plugin);
        this.coins = new RewardCoins(plugin);
        // on the first tick: EconGuard may enable after RoyalVotes. Not a softdepend, since EconGuard loads after
        // EcoBits, that can load after libreforge, and libreforge after "Votifier", which this plugin provides.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (coins.active()) {
                plugin.getLogger().info("EconGuard detected: coins paid by vote rewards are reported to it.");
            }
        });
    }

    public void reload(FileConfiguration config) {
        String zoneName = config.getString("settings.timezone", "");
        zone = ZoneId.systemDefault();
        if (zoneName != null && !zoneName.isBlank()) {
            try {
                zone = ZoneId.of(zoneName);
            } catch (DateTimeException unknown) {
                plugin.getLogger().warning("settings.timezone '" + zoneName + "' is not a timezone id"
                        + " (expected e.g. America/Chicago); using the server's.");
            }
        }
        maxQueued = Math.max(1, config.getInt("offline.max-per-player", 20));
        expireMillis = Math.max(1, config.getInt("offline.expire-days", 7)) * 86_400_000L;

        voteReward = Reward.load(config.getConfigurationSection("rewards.vote"));
        serviceRewards.clear();
        ConfigurationSection services = config.getConfigurationSection("rewards.services");
        if (services != null) {
            // Keyed by an id with the site's name inside, because real service names contain dots
            // ("PlanetMinecraft.com") and a dot in a YAML key is a path separator to Bukkit.
            for (String id : services.getKeys(false)) {
                ConfigurationSection entry = services.getConfigurationSection(id);
                String service = entry == null ? null : entry.getString("service");
                if (service == null || service.isBlank()) {
                    plugin.getLogger().warning("rewards.services." + id + ": missing 'service'; skipped.");
                    continue;
                }
                serviceRewards.put(sanitiseService(service).toLowerCase(), Reward.load(entry));
            }
        }
        bonuses.clear();
        ConfigurationSection bonus = config.getConfigurationSection("rewards.bonus");
        if (bonus != null) {
            for (String id : bonus.getKeys(false)) {
                ConfigurationSection entry = bonus.getConfigurationSection(id);
                if (entry != null) {
                    bonuses.add(new Bonus(id, entry.getDouble("chance", 0), Reward.load(entry)));
                }
            }
        }

        streaksEnabled = config.getBoolean("streaks.enabled", true);
        graceDays = Math.max(0, config.getInt("streaks.grace-days", 0));
        streakRewards = Thresholds.load(config.getConfigurationSection("streaks.rewards"),
                "streaks.rewards", plugin.getLogger());
        milestoneRewards = Thresholds.load(config.getConfigurationSection("milestones"),
                "milestones", plugin.getLogger());

        partyEnabled = config.getBoolean("party.enabled", true);
        partyRequired = Math.max(1, config.getInt("party.required", 50));
        partyAnnounceAt.clear();
        partyAnnounceAt.addAll(config.getIntegerList("party.announce-remaining"));
        partyAnnounce = config.getString("party.announce-message", "");
        partyPlayerReward = Reward.load(config.getConfigurationSection("party.player-reward"));
        partyGlobalCommands = List.copyOf(config.getStringList("party.global-commands"));
        partyBroadcast = config.getString("party.broadcast", "");
    }

    /** What {@link #receive} did with a vote. */
    public enum Received {
        /** paid to the player, who is online */
        DELIVERED,
        /** stored until the player joins */
        QUEUED,
        /** ignored: the player already has offline.max-per-player votes waiting */
        QUEUE_FULL,
        /** ignored: not a name a Java or Bedrock player can have */
        INVALID_USERNAME
    }

    /** Entry point for real votes. */
    public Received receive(Vote vote) {
        return receive(vote, Runnable::run);
    }

    /**
     * Entry point for {@code /royalvotes fakevote}. The server holds commands dispatched inside a command until
     * that command ends, so the rewards are paid on the next tick: otherwise the player is saved, and their coins
     * are counted for EconGuard, before the reward commands have run.
     */
    public Received receiveFromCommand(Vote vote) {
        return receive(vote, this::nextTick);
    }

    private void nextTick(Runnable payout) {
        Bukkit.getScheduler().runTask(plugin, payout);
    }

    private Received receive(Vote vote, Executor payouts) {
        String username = vote.getUsername() == null ? "" : vote.getUsername().trim();
        if (!USERNAME.matcher(username).matches()) {
            plugin.getLogger().warning("Ignored a vote from " + vote.getServiceName()
                    + " for an impossible username (" + username.length() + " characters).");
            return Received.INVALID_USERNAME;
        }
        String service = sanitiseService(vote.getServiceName());
        if (plugin.debug()) {
            plugin.getLogger().info("Vote: " + username + " via " + service);
        }

        countTowardsParty(payouts);

        PendingVote pending = new PendingVote(service, username,
                vote.getAddress() == null ? "" : vote.getAddress(), System.currentTimeMillis());
        Player player = Bukkit.getPlayerExact(username);
        // A player still inside the join delay is treated as offline: the plugins the delay waits for
        // may not have their data loaded yet. The join task pays the vote with the rest of the queue.
        boolean joiningNow = player != null && joining.containsKey(player.getUniqueId());
        if (player != null && !joiningNow) {
            payouts.execute(() -> deliverLive(player, pending));
            return Received.DELIVERED;
        }
        if (!store.enqueue(pending, maxQueued)) {
            if (joiningNow) {
                // they are online, so paying a moment early beats dropping the vote
                payouts.execute(() -> deliverLive(player, pending));
                return Received.DELIVERED;
            }
            plugin.getLogger().warning(username + " already has " + maxQueued + " votes queued;"
                    + " dropped one from " + service + ".");
            return Received.QUEUE_FULL;
        }
        // written now rather than on the save timer, so a crash does not lose a vote that was just queued
        store.saveIfDirty(true);
        return Received.QUEUED;
    }

    /** From join until {@link #joinDelayOver}: votes that arrive in between wait for the join task. */
    public void joinDelayStarted(UUID uuid) {
        joining.merge(uuid, 1, Integer::sum);
    }

    public void joinDelayOver(UUID uuid) {
        joining.computeIfPresent(uuid, (id, tasks) -> tasks <= 1 ? null : tasks - 1);
    }

    /** Whether a vote received today is waiting in the player's queue, i.e. is about to be paid. */
    public boolean queuedToday(String username) {
        long today = today();
        for (PendingVote vote : store.queued(username)) {
            if (Instant.ofEpochMilli(vote.receivedAt()).atZone(zone).toLocalDate().toEpochDay() == today) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pay out what is queued for a player. The emptied queue is written to disk first and the rewards
     * follow on the next tick, so a crash right after the payout cannot restore the queue and pay it a
     * second time. A batch the player is no longer online for, or that the shutdown catches, goes back
     * in the queue.
     */
    public void deliverQueued(Player player) {
        List<PendingVote> votes = store.drain(player.getName());
        if (votes.isEmpty()) {
            return;
        }
        UUID uuid = player.getUniqueId();
        QueuedBatch batch = new QueuedBatch(votes);
        inFlight.add(batch);
        store.saveThen(saved -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (saved) {
                        payBatch(uuid, batch);
                    } else {
                        // data.yml still holds these votes, so paying now could pay them twice after a crash
                        plugin.getLogger().warning("Kept " + batch.votes().size() + " queued vote(s) for "
                                + player.getName() + " until data.yml can be saved.");
                        putBack(batch);
                    }
                });
            } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                // shutting down: requeueInFlight() puts the batch back before the final save
            }
        });
    }

    private void putBack(QueuedBatch batch) {
        if (batch.claim()) {
            inFlight.remove(batch);
            store.requeue(batch.votes());
            store.saveIfDirty(true);
        }
    }

    private void payBatch(UUID uuid, QueuedBatch batch) {
        Player player = Bukkit.getPlayer(uuid);
        if (player == null || !player.isOnline()) {
            putBack(batch);
            return;
        }
        if (!batch.claim()) {
            return;
        }
        inFlight.remove(batch);
        long cutoff = System.currentTimeMillis() - expireMillis;
        int delivered = 0;
        try {
            for (PendingVote vote : batch.votes()) {
                if (vote.receivedAt() >= cutoff) {
                    delivered++;
                    deliver(player, vote);
                }
            }
        } finally {
            if (delivered > 0) {
                savePayout(player);
            }
        }
        if (delivered > 0) {
            String message = plugin.message("queued-delivered", "amount", String.valueOf(delivered));
            if (!message.isEmpty()) {
                player.sendMessage(Text.chat(message));
            }
        }
    }

    /** On disable, before the store closes: unpaid batches go back in the queue so the final save keeps them. */
    public void requeueInFlight() {
        for (QueuedBatch batch : List.copyOf(inFlight)) {
            if (batch.claim()) {
                store.requeue(batch.votes());
            }
        }
        inFlight.clear();
    }

    private static final class QueuedBatch {
        private final List<PendingVote> votes;
        private final AtomicBoolean claimed = new AtomicBoolean();

        QueuedBatch(List<PendingVote> votes) {
            this.votes = votes;
        }

        List<PendingVote> votes() {
            return votes;
        }

        // paid or put back exactly once, whichever gets there first
        boolean claim() {
            return claimed.compareAndSet(false, true);
        }
    }

    private void deliverLive(Player player, PendingVote vote) {
        if (!player.isOnline()) {
            // left in the tick between a fakevote and its payout
            store.enqueue(vote, maxQueued);
            store.saveIfDirty(true);
            return;
        }
        try {
            deliver(player, vote);
        } finally {
            savePayout(player);
        }
    }

    /**
     * Write both halves of a payout now: what the player received, then the totals that say it was paid.
     * Saving only the totals loses the reward in a crash; saving neither pays milestones and streaks twice.
     */
    private void savePayout(Player player) {
        // the server itself only saves player files every few minutes
        player.saveData();
        // a RoyalSkyblock server restores inventories from the profile, not from the player file
        skyblock.saveNow(player.getUniqueId());
        store.saveIfDirty(true);
    }

    private void deliver(Player player, PendingVote vote) {
        PlayerStats stats = store.stats(player.getUniqueId(), player.getName());
        long voteDay = Instant.ofEpochMilli(vote.receivedAt()).atZone(zone).toLocalDate().toEpochDay();

        int previousStreak = stats.streak();
        boolean newStreakDay = stats.lastVoteDay() == PlayerStats.NEVER || voteDay > stats.lastVoteDay();
        stats.total(stats.total() + 1);
        stats.streak(Streaks.next(previousStreak, stats.lastVoteDay(), voteDay, graceDays));
        stats.lastVoteDay(Math.max(stats.lastVoteDay(), voteDay));
        stats.lastVote(Math.max(stats.lastVote(), vote.receivedAt()));
        store.markDirty();

        Map<String, String> values = new LinkedHashMap<>();
        values.put("player", player.getName());
        values.put("service", vote.service());
        values.put("total", String.valueOf(stats.total()));
        values.put("streak", String.valueOf(stats.streak()));
        values.put("best_streak", String.valueOf(stats.bestStreak()));

        coins.measure(player, "reward", vote.service(), () -> payRewards(player, vote, stats, newStreakDay, values));

        // Last, so a listener that throws cannot cost the player the rewards above.
        Vote event = new Vote(vote.service(), player.getName(), vote.address(),
                String.valueOf(vote.receivedAt() / 1000));
        Bukkit.getPluginManager().callEvent(new VotifierEvent(event));
        plugin.forwardToLibreforge(event);
    }

    private void payRewards(Player player, PendingVote vote, PlayerStats stats, boolean newStreakDay,
                            Map<String, String> values) {
        serviceRewards.getOrDefault(vote.service().toLowerCase(), voteReward).give(player, values);
        for (Bonus bonus : bonuses) {
            if (ThreadLocalRandom.current().nextDouble(100) < bonus.chance()) {
                bonus.reward().give(player, values);
            }
        }
        // Once per day, not once per site: five sites on day 7 must not pay the day-7 reward five times.
        if (streaksEnabled && newStreakDay) {
            for (Reward reward : streakRewards.matching(stats.streak())) {
                reward.give(player, values);
            }
        }
        for (Reward reward : milestoneRewards.matching(stats.total())) {
            reward.give(player, values);
        }
    }

    private void countTowardsParty(Executor payouts) {
        if (!partyEnabled) {
            return;
        }
        int count = store.partyCount() + 1;
        if (count < partyRequired) {
            store.partyCount(count);
            int remaining = partyRequired - count;
            if (partyAnnounceAt.contains(remaining) && !partyAnnounce.isEmpty()) {
                Bukkit.broadcast(Text.chat(partyAnnounce
                        .replace("%remaining%", String.valueOf(remaining))
                        .replace("%required%", String.valueOf(partyRequired))));
            }
            return;
        }
        store.partyCount(0);
        payouts.execute(this::startParty);
    }

    /** For {@code /royalvotes party start}; on the next tick for the reason in {@link #receiveFromCommand}. */
    public void startPartyFromCommand() {
        nextTick(this::startParty);
    }

    private void startParty() {
        if (!partyBroadcast.isEmpty()) {
            Bukkit.broadcast(Text.chat(partyBroadcast));
        }
        for (String command : partyGlobalCommands) {
            if (!command.isBlank()) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                        command.startsWith("/") ? command.substring(1) : command);
            }
        }
        for (Player online : List.copyOf(Bukkit.getOnlinePlayers())) {
            coins.measure(online, "party-reward", null,
                    () -> partyPlayerReward.give(online, Map.of("player", online.getName())));
        }
    }

    public void expireQueue() {
        int removed = store.expire(System.currentTimeMillis() - expireMillis);
        if (removed > 0 && plugin.debug()) {
            plugin.getLogger().info("Expired " + removed + " queued vote(s).");
        }
    }

    public boolean votedToday(PlayerStats stats) {
        return stats != null && stats.lastVoteDay() == today();
    }

    /** The streak as it stands now: a stored streak the player has since let lapse reads as 0. */
    public int liveStreak(PlayerStats stats) {
        if (stats == null || stats.lastVoteDay() == PlayerStats.NEVER) {
            return 0;
        }
        return today() - stats.lastVoteDay() <= 1L + graceDays ? stats.streak() : 0;
    }

    private long today() {
        return Instant.now().atZone(zone).toLocalDate().toEpochDay();
    }

    public boolean partyEnabled() {
        return partyEnabled;
    }

    public int partyRequired() {
        return partyRequired;
    }

    public int maxQueued() {
        return maxQueued;
    }

    public int rewardCount() {
        return 1 + serviceRewards.size() + bonuses.size() + streakRewards.size() + milestoneRewards.size();
    }

    // service names end up inside console commands, so strip anything that could break one
    static String sanitiseService(String service) {
        if (service == null || service.isBlank()) {
            return "unknown";
        }
        String clean = UNSAFE_SERVICE.matcher(service.trim()).replaceAll("");
        return clean.isEmpty() ? "unknown" : clean;
    }
}
