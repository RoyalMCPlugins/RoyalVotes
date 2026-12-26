package com.mystipixel.royalvotes;

import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalvotes.api.event.RoyalVoteEvent;
import com.mystipixel.royalvotes.api.event.VoteStreakEvent;
import com.mystipixel.royalvotes.board.Leaderboards;
import com.mystipixel.royalvotes.data.PaidVote;
import com.mystipixel.royalvotes.data.PendingVote;
import com.mystipixel.royalvotes.data.Period;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.data.StatsEdit;
import com.mystipixel.royalvotes.data.Prize;
import com.mystipixel.royalvotes.data.VoteRules;
import com.mystipixel.royalvotes.data.VoteStore;
import com.mystipixel.royalvotes.hook.BedrockNames;
import com.mystipixel.royalvotes.hook.RewardCoins;
import com.mystipixel.royalvotes.hook.SkyblockProfiles;
import com.mystipixel.royalvotes.hook.SkyblockProfiles.Payout;
import com.mystipixel.royalvotes.network.Network;
import com.mystipixel.royalvotes.party.VoteParty;
import com.mystipixel.royalvotes.reward.Reward;
import com.mystipixel.royalvotes.reward.Thresholds;
import com.mystipixel.royalvotes.util.Text;
import com.vexsoftware.votifier.model.Vote;
import com.vexsoftware.votifier.model.VotifierEvent;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * What happens to a vote once it has arrived. Main-thread only. The party counter counts on arrival;
 * totals, streak, rewards and the {@link VotifierEvent} wait until the player is online, because reward
 * commands fail for offline players and libreforge's trigger ignores them.
 */
public final class VoteService {

    private static final Pattern UNSAFE_SERVICE = Pattern.compile("[^A-Za-z0-9._-]");

    private record Bonus(String id, double chance, Reward reward) {
    }

    private final RoyalVotesPlugin plugin;
    private final VoteStore store;
    private final SkyblockSave skyblock;
    private final SkyblockProfiles profiles;
    private final RewardCoins coins;
    private final VoteParty party;
    private final Leaderboards boards;
    // null while votes are kept in data.yml
    private Network network;

    private VoteRules rules = new VoteRules(ZoneId.systemDefault(), 0);
    private String bedrockSetting = BedrockNames.AUTO;
    private BedrockNames bedrock = BedrockNames.OFF;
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
    private Thresholds streakRewards = new Thresholds();
    private Thresholds milestoneRewards = new Thresholds();

    public VoteService(RoyalVotesPlugin plugin, VoteStore store, SkyblockProfiles profiles) {
        this.plugin = plugin;
        this.store = store;
        this.profiles = profiles;
        this.skyblock = SkyblockSave.register(plugin);
        this.coins = new RewardCoins(plugin, profiles);
        this.party = new VoteParty(plugin, store, coins);
        this.boards = new Leaderboards(plugin, store, coins);
        // on the first tick: EconGuard may enable after RoyalVotes. Not a softdepend, since EconGuard loads after
        // EcoBits, that can load after libreforge, and libreforge after "Votifier", which this plugin provides.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (coins.active()) {
                plugin.getLogger().info("EconGuard detected: coins paid by vote rewards are reported to it.");
            }
            // Floodgate may enable after RoyalVotes too
            readBedrockPrefix();
        });
    }

    public void reload(FileConfiguration config) {
        String zoneName = config.getString("settings.timezone", "");
        ZoneId zone = ZoneId.systemDefault();
        if (zoneName != null && !zoneName.isBlank()) {
            try {
                zone = ZoneId.of(zoneName);
            } catch (DateTimeException unknown) {
                plugin.getLogger().warning("settings.timezone '" + zoneName + "' is not a timezone id"
                        + " (expected e.g. America/Chicago); using the server's.");
            }
        }
        rules = new VoteRules(zone, Math.max(0, config.getInt("streaks.grace-days", 0)));
        bedrockSetting = config.getString("settings.bedrock-prefix", BedrockNames.AUTO);
        readBedrockPrefix();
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
        streakRewards = Thresholds.load(config.getConfigurationSection("streaks.rewards"),
                "streaks.rewards", plugin.getLogger());
        milestoneRewards = Thresholds.load(config.getConfigurationSection("milestones"),
                "milestones", plugin.getLogger());

        party.reload(config);
        boards.reload(config);
    }

    private void readBedrockPrefix() {
        bedrock = BedrockNames.of(bedrockSetting);
    }

    /** What {@link #receive} did with a vote. */
    public enum Received {
        /** paid to the player, who is online */
        DELIVERED,
        /** stored until the player joins */
        QUEUED,
        /** stored until the online player's RoyalSkyblock profile can take the reward */
        HELD,
        /** handed to the database, for the server the player is on */
        SHARED,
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
        String voted = vote.getUsername() == null ? "" : vote.getUsername().trim();
        // on a network the name stays as it was typed: only the database knows who has been on the other servers
        String username = bedrock.resolve(voted, network == null ? this::isKnown : name -> true);
        if (!bedrock.valid(username)) {
            plugin.getLogger().warning("Ignored a vote from " + sanitiseService(vote.getServiceName())
                    + " for an impossible username (" + voted.length() + " characters).");
            return Received.INVALID_USERNAME;
        }
        String service = sanitiseService(vote.getServiceName());
        if (plugin.debug()) {
            plugin.getLogger().info("Vote: " + username + " via " + service);
        }

        PendingVote pending = new PendingVote(service, username,
                vote.getAddress() == null ? "" : vote.getAddress(), System.currentTimeMillis());
        if (network != null) {
            network.submit(pending);
            return Received.SHARED;
        }

        party.count(username, payouts);

        Player player = Bukkit.getPlayerExact(username);
        // A player still inside the join delay is treated as offline: the plugins the delay waits for
        // may not have their data loaded yet. The join task pays the vote with the rest of the queue.
        boolean joiningNow = player != null && !isReady(player);
        Payout payout = player == null ? Payout.LATER : profiles.payout(player.getUniqueId());
        if (player != null && !joiningNow && payout == Payout.NOW) {
            payouts.execute(() -> deliverLive(player, pending));
            return Received.DELIVERED;
        }
        // held votes are paid within a second; one that overtook them could break the streak
        if (player != null && (payout == Payout.LATER
                || payout == Payout.NOW && profiles.isHeld(player.getUniqueId()))) {
            hold(player, pending);
            return Received.HELD;
        }
        if (!store.enqueue(pending, maxQueued)) {
            if (joiningNow && payout == Payout.NOW) {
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
        if (player == null || joiningNow) {
            return Received.QUEUED;
        }
        profiles.hold(player.getUniqueId());
        return Received.HELD;
    }

    // not limited by offline.max-per-player: they are online, so without RoyalSkyblock this vote would have been paid
    private void hold(Player player, PendingVote vote) {
        store.requeue(List.of(vote));
        store.saveIfDirty(true);
        profiles.hold(player.getUniqueId());
    }

    /** A player has joined. */
    public void seen(String name) {
        if (network != null) {
            network.seen(name);
        }
    }

    // whether somebody of exactly this name has been on this server
    private boolean isKnown(String username) {
        if (network != null && network.isTaken(username)) {
            return true;
        }
        if (Bukkit.getPlayerExact(username) != null || store.findByName(username) != null) {
            return true;
        }
        // the cache also has names that were only looked up, for a whitelist for example
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(username);
        return cached != null && cached.hasPlayedBefore();
    }

    /** Whether a name from a vote is this player's: their own, or the one a Bedrock player types on vote sites. */
    public boolean isNameOf(String voted, String player) {
        return voted.equalsIgnoreCase(player) || bedrock.isFor(voted, player, this::isKnown);
    }

    /**
     * The names votes for this player may be stored under: their own, and for a Bedrock player the plain name
     * they typed on the vote site, unless it belongs to a Java player.
     */
    public List<String> queueNames(String player) {
        return namesOf(player, network != null ? network.waitingNames() : store.queuedNames());
    }

    /** The player's own name, and those of the lowercase names in {@code waiting} that are also theirs. */
    public List<String> namesOf(String player, Collection<String> waiting) {
        List<String> names = new ArrayList<>();
        names.add(player);
        for (String queued : bedrock.candidates(player, waiting)) {
            if (!queued.equalsIgnoreCase(player) && isNameOf(queued, player)) {
                names.add(queued);
            }
        }
        return names;
    }

    /** The votes waiting for a player, under any of {@link #queueNames}; null when the database failed. */
    public void queued(String player, Consumer<List<PendingVote>> done) {
        if (network != null) {
            network.queued(queueNames(player), done);
        } else {
            done.accept(queued(player));
        }
    }

    private List<PendingVote> queued(String player) {
        return queueNames(player).stream().flatMap(name -> store.queued(name).stream())
                .sorted(Comparator.comparingLong(PendingVote::receivedAt)).toList();
    }

    /** How many votes are waiting for a player. Any thread. */
    public int queuedCount(String player) {
        return queueNames(player).stream().mapToInt(name -> network != null ? network.waitingCount(name)
                : store.pendingCount(name)).sum();
    }

    /** Drop the votes waiting for a player, and say how many there were; null when the database failed. */
    public void clearQueued(String player, Consumer<Integer> done) {
        if (network != null) {
            network.clearQueued(queueNames(player), done);
            return;
        }
        int cleared = queueNames(player).stream().mapToInt(name -> store.drain(name).size()).sum();
        store.saveIfDirty(true);
        done.accept(cleared);
    }

    /** From join until {@link #joinDelayOver}: votes that arrive in between wait for the join task. */
    public void joinDelayStarted(UUID uuid) {
        joining.merge(uuid, 1, Integer::sum);
    }

    public void joinDelayOver(UUID uuid) {
        joining.computeIfPresent(uuid, (id, tasks) -> tasks <= 1 ? null : tasks - 1);
    }

    /** Whether the join delay of an online player is over. */
    public boolean isReady(Player player) {
        return !joining.containsKey(player.getUniqueId());
    }

    /** Whether a reward given to this online player now would reach them. */
    public boolean canBePaid(Player player) {
        return isReady(player) && profiles.payout(player.getUniqueId()) == Payout.NOW;
    }

    /**
     * As {@link #canBePaid}, for a player who has something waiting: if they can't be paid it is held for them, and
     * they are told when that is because of their profile.
     */
    public boolean canBePaidOrHold(Player player) {
        UUID uuid = player.getUniqueId();
        if (!isReady(player)) {
            return false;   // the join task looks again
        }
        Payout payout = profiles.payout(uuid);
        if (payout == Payout.NOW) {
            return true;
        }
        profiles.hold(uuid);
        if (payout == Payout.BLOCKED && profiles.firstTimeBlocked(uuid)) {
            tell(player, plugin.message("rewards-blocked", "days", String.valueOf(expireMillis / 86_400_000L)));
        }
        return false;
    }

    /** Whether something was held for this player, who can be paid now. */
    public boolean release(Player player) {
        return profiles.release(player.getUniqueId());
    }

    // on a network, looking for changes does this
    private void payHeld() {
        for (UUID uuid : profiles.held()) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null) {
                profiles.release(uuid);
            } else if (canBePaidOrHold(player)) {
                profiles.release(uuid);
                deliverQueued(player);
            }
        }
    }

    /** Whether a vote of today waits for this online player's profile. */
    public boolean votedButHeld(Player player) {
        return profiles.inUse() && queuedToday(player.getName());
    }

    public void left(UUID uuid) {
        profiles.release(uuid);
    }

    private static void tell(Player player, String message) {
        if (!message.isEmpty()) {
            player.sendMessage(Text.chat(message));
        }
    }

    /** Whether a vote received today is waiting in the player's queue, i.e. is about to be paid. */
    public boolean queuedToday(String username) {
        long today = today();
        if (network != null) {
            return queueNames(username).stream()
                    .anyMatch(name -> rules.dayOf(network.newestWaiting(name)).toEpochDay() == today);
        }
        for (PendingVote vote : queued(username)) {
            if (rules.dayOf(vote.receivedAt()).toEpochDay() == today) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pay out what is queued for a player, votes and prizes. The emptied queue is written to disk first and the rewards
     * follow on the next tick, so a crash right after the payout cannot restore the queue and pay it a
     * second time. A batch the player is no longer online for, or that the shutdown catches, goes back
     * in the queue.
     */
    public void deliverQueued(Player player) {
        if (network != null) {
            network.claim(player, true);
            return;
        }
        UUID uuid = player.getUniqueId();
        List<String> names = queueNames(player.getName());
        if (names.stream().allMatch(name -> store.pendingCount(name) == 0)
                && !store.hasPrize(uuid, name -> isNameOf(name, player.getName())) || !canBePaidOrHold(player)) {
            return;
        }
        List<PendingVote> votes = names.stream().flatMap(name -> store.drain(name).stream())
                .sorted(Comparator.comparingLong(PendingVote::receivedAt)).toList();
        List<Prize> prizes = store.takePrizes(uuid, name -> isNameOf(name, player.getName()));
        QueuedBatch batch = new QueuedBatch(votes, prizes);
        inFlight.add(batch);
        store.saveThen(saved -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (saved) {
                        payBatch(uuid, batch);
                    } else {
                        // data.yml still holds these votes, so paying now could pay them twice after a crash
                        plugin.getLogger().warning("Kept " + batch.votes().size() + " queued vote(s) and "
                                + batch.prizes().size() + " prize(s) for "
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
            requeue(batch);
            store.saveIfDirty(true);
        }
    }

    private void requeue(QueuedBatch batch) {
        store.requeue(batch.votes());
        store.addPrizes(batch.prizes());
    }

    private void payBatch(UUID uuid, QueuedBatch batch) {
        Player player = Bukkit.getPlayer(uuid);
        if (player == null || !player.isOnline() || !canBePaidOrHold(player)) {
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
                    deliver(player, vote, true);
                }
            }
            for (Prize prize : batch.prizes()) {
                payPrize(player, prize);
            }
        } finally {
            if (delivered > 0 || !batch.prizes().isEmpty()) {
                savePayout(player);
            }
        }
        tellDelivered(player, delivered);
    }

    private void tellDelivered(Player player, int votes) {
        if (votes == 0) {
            return;
        }
        String amount = String.valueOf(votes);
        tell(player, profiles.inUse() ? plugin.message("queued-delivered-profile", "amount", amount)
                : plugin.message("queued-delivered", "amount", amount));
    }

    /** Pay votes and prizes that the database has already counted and handed to this server. */
    public void payClaim(Player player, List<PaidVote> votes, List<Prize> prizes, boolean queued) {
        try {
            votes.forEach(vote -> pay(player, vote, queued));
            prizes.forEach(prize -> payPrize(player, prize));
        } finally {
            savePayout(player);
        }
        if (queued) {
            tellDelivered(player, votes.size());
        }
    }

    /**
     * Change a player's numbers by hand.
     *
     * @param done gets the numbers afterwards, or null when the database failed
     */
    public void edit(UUID uuid, String name, StatsEdit edit, Consumer<PlayerStats> done) {
        if (network != null) {
            network.edit(uuid, name, edit, done);
            return;
        }
        // a week or month that has just ended must be closed before its votes are changed
        closeFinishedPeriods();
        PlayerStats stats = store.stats(uuid, name);
        edit.apply(stats, store::period);
        store.markDirty();
        store.saveIfDirty(true);
        done.accept(stats);
    }

    private void payPrize(Player player, Prize prize) {
        if (prize.kind() != Prize.Kind.PARTY) {
            boards.reward(player, prize);
            return;
        }
        // by UUID: they were at the party, but could not be paid yet
        if (prize.uuid() == null) {
            tell(player, plugin.message("party-missed"));
        }
        party.reward(player);
    }

    /** On disable, before the store closes: unpaid batches go back in the queue so the final save keeps them. */
    public void requeueInFlight() {
        for (QueuedBatch batch : List.copyOf(inFlight)) {
            if (batch.claim()) {
                requeue(batch);
            }
        }
        inFlight.clear();
    }

    private static final class QueuedBatch {
        private final List<PendingVote> votes;
        private final List<Prize> prizes;
        private final AtomicBoolean claimed = new AtomicBoolean();

        QueuedBatch(List<PendingVote> votes, List<Prize> prizes) {
            this.votes = votes;
            this.prizes = prizes;
        }

        List<Prize> prizes() {
            return prizes;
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
        if (profiles.payout(player.getUniqueId()) != Payout.NOW) {
            hold(player, vote);
            return;
        }
        try {
            deliver(player, vote, false);
        } finally {
            savePayout(player);
        }
    }

    /**
     * Save the profiles that a vote party has just paid into, since the party is not held again after a crash. In the
     * same tick: RoyalSkyblock does the writing on its own thread.
     */
    public void saveAfterParty(List<Player> paid) {
        if (profiles.inUse()) {
            skyblock.saveNow(paid.stream().map(Player::getUniqueId).toArray(UUID[]::new));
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

    private void deliver(Player player, PendingVote vote, boolean queued) {
        PlayerStats stats = store.stats(player.getUniqueId(), player.getName());
        closeFinishedPeriods();
        PaidVote paid = rules.apply(stats, vote, store.period(Period.WEEK), store.period(Period.MONTH));
        store.markDirty();
        pay(player, paid, queued);
    }

    private void pay(Player player, PaidVote paid, boolean queued) {
        PendingVote vote = paid.vote();
        RoyalVoteEvent rewarding = new RoyalVoteEvent(player, vote.service(), paid.total(), paid.streak(), queued,
                Instant.ofEpochMilli(vote.receivedAt()));
        Bukkit.getPluginManager().callEvent(rewarding);
        if (!rewarding.isCancelled()) {
            coins.measure(player, "reward", vote.service(),
                    () -> payRewards(player, paid, rewarding.getRewardMultiplier()));
        }

        // Last, so a listener that throws cannot cost the player the rewards above.
        if (streaksEnabled && paid.newStreakDay()) {
            Bukkit.getPluginManager().callEvent(new VoteStreakEvent(player, paid.streak(), paid.previousStreak(),
                    paid.bestStreak()));
        }
        Vote event = new Vote(vote.service(), player.getName(), vote.address(),
                String.valueOf(vote.receivedAt() / 1000));
        Bukkit.getPluginManager().callEvent(new VotifierEvent(event));
        plugin.forwardToLibreforge(event);
    }

    private void payRewards(Player player, PaidVote paid, int times) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("player", player.getName());
        values.put("service", paid.vote().service());
        values.put("total", String.valueOf(paid.total()));
        values.put("streak", String.valueOf(paid.streak()));
        values.put("best_streak", String.valueOf(paid.bestStreak()));

        for (int i = 0; i < times; i++) {
            serviceRewards.getOrDefault(paid.vote().service().toLowerCase(), voteReward).give(player, values);
            for (Bonus bonus : bonuses) {
                if (ThreadLocalRandom.current().nextDouble(100) < bonus.chance()) {
                    bonus.reward().give(player, values);
                }
            }
        }
        // Once per day, not once per site: five sites on day 7 must not pay the day-7 reward five times.
        if (streaksEnabled && paid.newStreakDay()) {
            for (Reward reward : streakRewards.matching(paid.streak())) {
                reward.give(player, values);
            }
        }
        for (Reward reward : milestoneRewards.matching(paid.total())) {
            reward.give(player, values);
        }
    }

    /** Every few seconds, and before a vote is counted: pay the winners of a week or month that is over. */
    public void closeFinishedPeriods() {
        // on a network whichever server notices first does this
        if (network == null && boards.closeFinished(rules)) {
            // on the next tick, because this may run in the middle of paying a vote
            nextTick(() -> {
                for (Player player : List.copyOf(Bukkit.getOnlinePlayers())) {
                    if (isReady(player)) {
                        deliverQueued(player);
                    }
                }
            });
        }
    }

    /** Once a second. */
    public void tickParty() {
        if (network != null) {
            network.tick();
        } else {
            party.tick();
            payHeld();
        }
    }

    /** For {@code /royalvotes party start}; on the next tick for the reason in {@link #receiveFromCommand}. */
    public void startPartyFromCommand() {
        if (network != null) {
            network.startParty();
        } else {
            party.startFromCommand(this::nextTick);
        }
    }

    public void setPartyCount(int count) {
        if (network != null) {
            network.setPartyCount(count);
        } else {
            store.partyCount(count);
        }
    }

    /** Share votes through a database from now on. */
    public void join(Network network) {
        this.network = network;
    }

    public VoteParty party() {
        return party;
    }

    public Leaderboards boards() {
        return boards;
    }

    public VoteRules rules() {
        return rules;
    }

    public long expireMillis() {
        return expireMillis;
    }

    /** The week or month of today. */
    public long currentKey(Period period) {
        return period.keyOf(rules.dayOf(System.currentTimeMillis()));
    }

    public void expireQueue() {
        if (network != null) {
            return;
        }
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
        return today() - stats.lastVoteDay() <= 1L + rules.graceDays() ? stats.streak() : 0;
    }

    /** Whether any site is ready for this player, or, without site timers, whether they have yet to vote today. */
    public boolean canVote(PlayerStats stats) {
        return plugin.sites().anyTracked() ? !plugin.sites().ready(stats, System.currentTimeMillis()).isEmpty()
                : !votedToday(stats);
    }

    /** Today's date, as an epoch day in the configured timezone. */
    public long today() {
        return rules.dayOf(System.currentTimeMillis()).toEpochDay();
    }

    public ZoneId zone() {
        return rules.zone();
    }

    public boolean partyEnabled() {
        return party.enabled();
    }

    public int partyRequired() {
        return party.required();
    }

    public int maxQueued() {
        return maxQueued;
    }

    public int rewardCount() {
        return 1 + serviceRewards.size() + bonuses.size() + streakRewards.size() + milestoneRewards.size()
                + boards.rewardCount();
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
