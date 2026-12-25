package com.mystipixel.royalvotes.network;

import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalcommon.storage.DatabaseSettings;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.MainQueue;
import com.mystipixel.royalvotes.RoyalVotesPlugin;
import com.mystipixel.royalvotes.VoteService;
import com.mystipixel.royalvotes.board.Leaderboards;
import com.mystipixel.royalvotes.data.PaidVote;
import com.mystipixel.royalvotes.data.PendingVote;
import com.mystipixel.royalvotes.data.Period;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.data.VoteStore;
import com.mystipixel.royalvotes.party.VoteParty;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Keeps this server in step with the others that use the same database. Once a second it looks for changes: it
 * copies them into the {@link VoteStore}, which answers commands and placeholders, pays players who are here and
 * have something waiting, and holds the vote parties that have started. Main thread, unless a method says otherwise.
 */
public final class Network {

    /** What {@link #importFile} did. */
    public enum Imported { DONE, ALREADY_IMPORTED, NO_FILE, UNREADABLE, FAILED }

    private static final String TABLE_PREFIX = "royalvotes";
    private static final String UNSENT_FILE = "unsent-votes.yml";
    private static final int BEAT_SECONDS = 5;
    private static final int RESEND_SECONDS = 15;
    private static final long UNSENT_SAVE_MILLIS = 2_000;
    private static final long SLOW_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final int EXPIRE_SECONDS = 3600;
    private static final long FAILURE_LOG_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    // longer than the ten seconds a statement may wait for a lock
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(15);

    private record Look(SqlStore.Update update, int online) {
    }

    private final RoyalVotesPlugin plugin;
    private final VoteService votes;
    private final VoteStore store;
    private final Database database;
    private final SqlStore sql;
    private final MainQueue main;
    private final DbExecutor db;
    // one per start: a server that crashed is forgotten by itself, and no two servers can share a name by mistake
    private final String server = UUID.randomUUID().toString();
    // votes the database has not confirmed; they go to a file when that takes longer than a moment
    private final VoteStore unsent;
    private final List<PendingVote> sending = new ArrayList<>();

    // also read by async placeholders
    private volatile Map<String, SqlStore.Waiting> waitingVotes = Map.of();
    private List<SqlStore.PrizeOwner> waitingPrizes = List.of();
    private SqlStore.State state;
    private long lastParty;
    private long clockOffset;
    private boolean payHere = true;
    private int seconds;
    private boolean looking;
    private long lookingSince;
    // whether the file has votes in it
    private boolean unsentSaved;
    private boolean closing;
    private boolean saidWaiting;
    private long lastCountdown = -1;
    private final Set<UUID> claiming = new HashSet<>();
    private volatile long lastFailureLog;
    private volatile boolean failing;

    private Network(RoyalVotesPlugin plugin, VoteService votes, VoteStore store, Database database) {
        this.plugin = plugin;
        this.votes = votes;
        this.store = store;
        this.database = database;
        this.sql = new SqlStore(database.tx(), TABLE_PREFIX);
        this.main = MainQueue.bukkit(plugin);
        this.db = new DbExecutor("RoyalVotes", main, plugin.getLogger());
        this.unsent = new VoteStore(plugin, UNSENT_FILE);
    }

    /** Connect and read everything. Blocks, which is fine while the server is starting. */
    public static Network open(RoyalVotesPlugin plugin, VoteService votes, VoteStore store) throws SQLException {
        DatabaseSettings settings = DatabaseSettings.from(plugin.getConfig().getConfigurationSection("storage"))
                .poolName("RoyalVotes").mysqlDatabase("royalvotes").mysqlPoolSize(3).build();
        Database database = Database.open(settings, plugin.getDataFolder(), plugin.getLogger());
        try {
            Network network = new Network(plugin, votes, store, database);
            network.sql.createTables();
            network.lastParty = network.sql.lastParty();
            store.share();
            network.apply(network.sql.poll(null, network.lastParty));
            if (network.unsent.load() == VoteStore.Loaded.UNREADABLE) {
                plugin.getLogger().severe("The votes in " + UNSENT_FILE + " are not sent until it is repaired.");
            }
            network.unsentSaved = !network.unsent.allQueued().isEmpty();
            return network;
        } catch (SQLException | RuntimeException failed) {
            database.close();
            throw failed;
        }
    }

    public void reload(FileConfiguration config) {
        payHere = config.getBoolean("storage.pay-here", true);
    }

    /** Call in onDisable, after the listener has stopped. */
    public void close() {
        closing = true;
        run("leave the network", () -> {
            sql.leave(server);
            return null;
        }, done -> { }, () -> { });
        main.finish(db, SHUTDOWN_TIMEOUT);
        if (unsent.allQueued().isEmpty() && !unsentSaved) {
            // no reason to leave an empty file behind
            unsent.share();
        }
        unsent.close();
        database.close();
    }

    // ---- votes

    /** Queue a vote for the whole network. It is paid by the server its player is on, this one included. */
    public void submit(PendingVote vote) {
        unsent.enqueue(vote, Integer.MAX_VALUE);
        send(vote);
    }

    private void send(PendingVote vote) {
        int max = votes.maxQueued();
        SqlStore.PartyRule rule = partyRule();
        sending.add(vote);
        run("store a vote", () -> sql.submit(vote, max, rule), room -> {
            sending.remove(vote);
            unsent.removeQueued(vote);
            if (!room) {
                plugin.getLogger().warning(vote.username() + " already has " + max + " votes queued; dropped one from "
                        + vote.service() + ".");
            }
            look();
        }, () -> sending.remove(vote));
    }

    private SqlStore.PartyRule partyRule() {
        VoteParty party = votes.party();
        return new SqlStore.PartyRule(party.enabled(), party.required(), party.rewardsOfflineVoters(),
                party.maxVoters());
    }

    private void resend() {
        // one at a time: while the database is away, each one can take seconds to fail
        if (!sending.isEmpty()) {
            return;
        }
        List<PendingVote> waiting = unsent.allQueued();
        if (failing) {
            waiting = waiting.subList(0, Math.min(1, waiting.size()));
        }
        waiting.forEach(this::send);
    }

    // a vote that is stored right away never touches the disk
    private void saveUnsent() {
        long moment = System.currentTimeMillis() - UNSENT_SAVE_MILLIS;
        List<PendingVote> waiting = unsent.allQueued();
        if (waiting.isEmpty() ? unsentSaved : waiting.stream().anyMatch(vote -> vote.receivedAt() < moment)) {
            unsent.saveIfDirty(true);
            unsentSaved = !waiting.isEmpty();
        }
    }

    /**
     * Take what is waiting for a player and pay it here.
     *
     * @param joined whether they have just joined, so that they are told about votes from while they were away
     */
    public void claim(Player player, boolean joined) {
        UUID uuid = player.getUniqueId();
        if (!payHere || closing || !claiming.add(uuid)) {
            return;
        }
        String name = player.getName();
        Set<String> names = new HashSet<>();
        votes.queueNames(name).forEach(queued -> names.add(queued.toLowerCase(Locale.ROOT)));
        for (SqlStore.PrizeOwner prize : waitingPrizes) {
            if (prize.uuid() == null && votes.isNameOf(prize.name(), name)) {
                names.add(prize.name());
            }
        }
        SqlStore.Counting counting = counting();
        run("take waiting votes", () -> sql.claim(uuid, name, names, counting), claim -> {
            claiming.remove(uuid);
            if (claim.isEmpty()) {
                return;
            }
            store.mirror(claim.stats());
            Player here = Bukkit.getPlayer(uuid);
            if (closing || here == null || !here.isOnline()) {
                run("return votes that could not be paid", () -> {
                    sql.putBack(uuid, claim.votes(), claim.prizes());
                    return null;
                }, done -> { }, () -> plugin.getLogger().severe(name + " left before " + claim.votes().size()
                        + " vote(s) and " + claim.prizes().size() + " prize(s) could be paid, and they could not be"
                        + " returned to the database: " + claim.votes().stream().map(PaidVote::vote).toList()));
                return;
            }
            votes.payClaim(here, claim.votes(), claim.prizes().stream().map(SqlStore.ClaimedPrize::prize).toList(),
                    joined);
        }, () -> claiming.remove(uuid));
    }

    private SqlStore.Counting counting() {
        long now = System.currentTimeMillis();
        return new SqlStore.Counting(votes.rules(), votes.boards().rewardedPlaces(), now - votes.expireMillis(), now);
    }

    /** Lowercase names with votes waiting. Any thread. */
    public Collection<String> waitingNames() {
        return waitingVotes.keySet();
    }

    /** Any thread. */
    public int waitingCount(String name) {
        SqlStore.Waiting waiting = waitingVotes.get(name.toLowerCase(Locale.ROOT));
        return waiting == null ? 0 : waiting.votes();
    }

    /** When the newest vote waiting under this name arrived, or 0. */
    public long newestWaiting(String name) {
        SqlStore.Waiting waiting = waitingVotes.get(name.toLowerCase(Locale.ROOT));
        return waiting == null ? 0 : waiting.newest();
    }

    // ---- for the staff commands; each callback gets null when the database failed

    public void queued(Collection<String> names, Consumer<List<PendingVote>> done) {
        List<String> keys = lowercase(names);
        run("list waiting votes", () -> sql.queued(keys), done, () -> done.accept(null));
    }

    public void clearQueued(Collection<String> names, Consumer<Integer> done) {
        List<String> keys = lowercase(names);
        run("drop waiting votes", () -> sql.clearQueued(keys), done, () -> done.accept(null));
    }

    private static List<String> lowercase(Collection<String> names) {
        return names.stream().map(name -> name.toLowerCase(Locale.ROOT)).toList();
    }

    /** @param edit runs on the database thread, possibly more than once */
    public void edit(UUID uuid, String name, Consumer<PlayerStats> edit, Consumer<PlayerStats> done) {
        SqlStore.Counting counting = counting();
        run("change a player's votes", () -> sql.edit(uuid, name, counting, edit), stats -> {
            store.mirror(stats);
            done.accept(stats);
        }, () -> done.accept(null));
    }

    public void setPartyCount(int count) {
        run("set the party counter", () -> {
            sql.setPartyCount(count);
            return null;
        }, done -> look(), () -> { });
    }

    public void startParty() {
        long countdown = votes.party().countdownMillis();
        run("start a vote party", () -> {
            sql.requestParty(countdown);
            return null;
        }, done -> look(), () -> { });
    }

    /** Add the data.yml of this server to the database, and set the file aside. */
    public void importFile(Consumer<Imported> done) {
        Path file = plugin.getDataFolder().toPath().resolve(VoteStore.FILE);
        if (!Files.isRegularFile(file)) {
            done.accept(Imported.NO_FILE);
            return;
        }
        VoteStore old = new VoteStore(plugin, VoteStore.FILE);
        String fingerprint;
        try {
            fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (IOException | NoSuchAlgorithmException unreadable) {
            plugin.getLogger().log(Level.SEVERE, "Could not read data.yml", unreadable);
            done.accept(Imported.UNREADABLE);
            return;
        }
        if (old.load() != VoteStore.Loaded.OK) {
            done.accept(Imported.UNREADABLE);
            return;
        }
        SqlStore.Counting counting = counting();
        run("import data.yml", () -> sql.add(fingerprint, old.all(), old.allQueued(), old.allPrizes(), counting), added -> {
            try {
                Files.move(file, file.resolveSibling(VoteStore.FILE + ".imported-" + System.currentTimeMillis()));
            } catch (IOException inTheWay) {
                // harmless: the database refuses the same file a second time
                plugin.getLogger().warning("data.yml was imported but could not be renamed: " + inTheWay);
            }
            look();
            done.accept(added ? Imported.DONE : Imported.ALREADY_IMPORTED);
        }, () -> done.accept(Imported.FAILED));
    }

    // ---- keeping up

    /** Once a second. */
    public void tick() {
        seconds++;
        saveUnsent();
        if (seconds % RESEND_SECONDS == 0) {
            resend();
        }
        if (seconds % EXPIRE_SECONDS == 0) {
            long cutoff = System.currentTimeMillis() - votes.expireMillis();
            run("drop expired votes", () -> {
                sql.expire(cutoff);
                return null;
            }, done -> { }, () -> { });
        }
        countDown();
        look();
    }

    private void look() {
        if (looking || closing) {
            return;
        }
        looking = true;
        lookingSince = System.nanoTime();
        VoteParty party = votes.party();
        SqlStore.State before = state;
        long since = lastParty;
        int here = payHere ? (int) Bukkit.getOnlinePlayers().stream().filter(votes::isReady).count() : 0;
        boolean beat = seconds % BEAT_SECONDS == 0 || before.partyPending();
        boolean advance = before.partyPending() && party.enabled() || before.partyStartsAt() != 0;
        long now = clock();
        boolean over = false;
        for (Period period : Period.values()) {
            over |= Leaderboards.turn(period, before.period(period), votes.currentKey(period)) != Leaderboards.Turn.STAY;
        }
        boolean close = over;
        int minOnline = party.minOnline();
        long countdown = party.countdownMillis();
        int required = party.required();
        SqlStore.Counting counting = counting();
        run("look for changes", () -> {
            if (beat) {
                sql.beat(server, here);
            }
            if (close) {
                sql.closeFinished(counting);
            }
            int online = 0;
            if (advance) {
                online = sql.online();
                // looked at first, because every change makes all servers read again
                if (before.partyStartsAt() == 0 ? online >= Math.max(1, minOnline) : now >= before.partyStartsAt()) {
                    sql.advanceParty(minOnline, countdown, required);
                }
            }
            return new Look(sql.poll(before, since), online);
        }, look -> {
            looking = false;
            if (look.update() != null) {
                apply(look.update());
            }
            announceWaiting(look.online());
            payPresent();
        }, () -> looking = false);
    }

    private void apply(SqlStore.Update update) {
        SqlStore.State before = state;
        state = update.state();
        clockOffset = update.databaseTime() - System.currentTimeMillis();
        waitingVotes = Map.copyOf(update.votes());
        waitingPrizes = update.prizes();
        store.mirror(state.partyCount(), state.partyPending(), state.week(), state.month());
        update.players().forEach(store::mirror);
        if (before == null) {
            return;
        }
        update.finished().forEach((period, finished) ->
                votes.boards().announce(period, finished.key(), finished.places()));
        if (!state.partyPending()) {
            saidWaiting = false;
        }
        votes.party().announceProgress(before.partyCount(), state.partyCount());
        countDown();
        for (long party : update.parties()) {
            lastParty = party;
            hold(party);
        }
    }

    private void payPresent() {
        if (!payHere || waitingVotes.isEmpty() && waitingPrizes.isEmpty()) {
            return;
        }
        for (Player player : List.copyOf(Bukkit.getOnlinePlayers())) {
            if (votes.isReady(player) && isWaiting(player)) {
                claim(player, false);
            }
        }
    }

    private boolean isWaiting(Player player) {
        return votes.queuedCount(player.getName()) > 0 || waitingPrizes.stream().anyMatch(prize ->
                prize.uuid() != null ? prize.uuid().equals(player.getUniqueId())
                        : votes.isNameOf(prize.name(), player.getName()));
    }

    // ---- vote parties

    private void announceWaiting(int online) {
        if (state.partyPending() && state.partyStartsAt() == 0 && !saidWaiting && online > 0
                && online < votes.party().minOnline()) {
            saidWaiting = true;
            votes.party().announceWaiting(online);
        }
    }

    private void countDown() {
        long startsAt = state.partyStartsAt();
        if (startsAt == 0) {
            lastCountdown = -1;
            return;
        }
        long left = (startsAt - clock() + 999) / 1000;
        if (left > 0 && left != lastCountdown) {
            votes.party().announceCountdown((int) left, lastCountdown < 0);
            lastCountdown = left;
        }
    }

    // the database's clock, which all servers share
    private long clock() {
        return System.currentTimeMillis() + clockOffset;
    }

    private void hold(long id) {
        VoteParty party = votes.party();
        List<UUID> ready = new ArrayList<>();
        Map<UUID, String> later = new HashMap<>();
        List<Player> players = payHere ? List.copyOf(Bukkit.getOnlinePlayers()) : List.of();
        for (Player player : players) {
            if (votes.isReady(player)) {
                ready.add(player.getUniqueId());
            } else {
                later.put(player.getUniqueId(), player.getName());
            }
        }
        party.begin(players);
        if (!party.hasReward() || players.isEmpty()) {
            return;
        }
        Map<UUID, String> names = new HashMap<>();
        players.forEach(player -> names.put(player.getUniqueId(), player.getName()));
        run("pay a vote party", () -> {
            if (!later.isEmpty()) {
                sql.keepPartyPrizes(id, later, false);
            }
            return sql.claimParty(id, ready);
        }, unpaid -> {
            Map<UUID, String> left = new HashMap<>();
            for (UUID uuid : unpaid) {
                Player player = Bukkit.getPlayer(uuid);
                if (closing || player == null || !player.isOnline()) {
                    left.put(uuid, names.get(uuid));
                } else {
                    party.reward(player);
                }
            }
            if (!left.isEmpty()) {
                run("keep party rewards for later", () -> {
                    sql.keepPartyPrizes(id, left, true);
                    return null;
                }, done -> { }, () -> { });
            }
        }, () -> plugin.getLogger().severe("The database failed while a vote party was being paid; players here did"
                + " not get its reward: " + names.values()));
    }

    // ---- plumbing

    /** Whether the last thing asked of the database failed, or it is not answering. */
    public boolean isFailing() {
        return failing || looking && System.nanoTime() - lookingSince > SLOW_NANOS;
    }

    // exactly one of done and failed runs, on the main thread, in the order the work was handed in
    private <T> void run(String what, Callable<T> work, Consumer<T> done, Runnable failed) {
        db.submit(what, () -> {
            try {
                T result = work.call();
                if (failing) {
                    failing = false;
                    lastFailureLog = 0;
                    plugin.getLogger().info("The database is back.");
                }
                main.execute(() -> done.accept(result));
            } catch (Exception broken) {
                failing = true;
                long now = System.nanoTime();
                if (lastFailureLog == 0 || now - lastFailureLog >= FAILURE_LOG_INTERVAL_NANOS) {
                    lastFailureLog = now;
                    plugin.getLogger().log(Level.SEVERE, "Database problem (" + what + "). New votes are kept in "
                            + UNSENT_FILE + " and nothing is paid until it is back", broken);
                }
                main.execute(failed);
            }
        });
    }

    /** Votes that still have to be stored because the database was away. */
    public int unsentCount() {
        return unsent.allQueued().size();
    }
}
