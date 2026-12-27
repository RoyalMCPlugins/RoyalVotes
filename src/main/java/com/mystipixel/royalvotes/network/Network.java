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
import com.mystipixel.royalvotes.data.Prize;
import com.mystipixel.royalvotes.data.StatsEdit;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final int MAX_UNSENT = SqlStore.MAX_WAITING;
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

    /** The players who were here when a party started and have not had its reward yet. */
    private record Owed(long party, Map<UUID, String> ready, Map<UUID, String> later) {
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
    private VoteStore unsent;
    private final List<PendingVote> sending = new ArrayList<>();

    // also read by async placeholders
    private volatile Map<String, SqlStore.Waiting> waitingVotes = Map.of();
    // names of other players, as the database told
    private final Set<String> taken = ConcurrentHashMap.newKeySet();
    private Set<UUID> prizeOwners = Set.of();
    private Set<String> prizeNames = Set.of();
    private final Deque<Owed> owed = new ArrayDeque<>();
    private boolean payingParty;
    // parties whose global-commands this server would run, if it is the first to ask
    private final Deque<Long> commandParties = new ArrayDeque<>();
    private boolean claimingCommands;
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
            network.loadUnsent();
            network.unsentSaved = !network.unsent.allQueued().isEmpty();
            return network;
        } catch (SQLException | RuntimeException failed) {
            database.close();
            throw failed;
        }
    }

    private void loadUnsent() throws SQLException {
        if (unsent.load() != VoteStore.Loaded.UNREADABLE) {
            return;
        }
        Path file = plugin.getDataFolder().toPath().resolve(UNSENT_FILE);
        Path aside = file.resolveSibling(UNSENT_FILE + ".broken-" + System.currentTimeMillis());
        try {
            Files.move(file, aside);
        } catch (IOException stuck) {
            throw new SQLException("Could not move the unreadable " + UNSENT_FILE + " aside", stuck);
        }
        plugin.getLogger().severe("The votes in " + aside.getFileName() + " were not sent.");
        unsent.close();
        unsent = new VoteStore(plugin, UNSENT_FILE);
        unsent.load();
    }

    public void reload(FileConfiguration config) {
        payHere = config.getBoolean("storage.pay-here", true);
        if (votes.party().hasGlobalCommands() && votes.party().commandsOnce() && !payHere) {
            plugin.getLogger().warning("party.global-commands never run on this server, because it has"
                    + " storage.pay-here: false. Put them on a server that pays, or set party.global-commands-once to"
                    + " false here.");
        }
        if (votes.party().hasGlobalCommands() && payHere && !config.isSet("party.global-commands-once")) {
            plugin.getLogger().info("party.global-commands run on every server that shares this database and has"
                    + " them. Add \"global-commands-once: true\" under party in config.yml on each server to run them"
                    + " on one server only.");
        }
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
        if (unsent.allQueued().size() >= MAX_UNSENT) {
            plugin.getLogger().warning("Dropped a vote for " + vote.username() + ": " + MAX_UNSENT
                    + " votes are waiting for the database already.");
            return;
        }
        unsent.enqueue(vote, Integer.MAX_VALUE);
        if (!isFailing()) {
            send(vote);
        }
    }

    private void send(PendingVote vote) {
        int max = votes.maxQueued();
        SqlStore.PartyRule rule = partyRule();
        sending.add(vote);
        run("store a vote", () -> sql.submit(vote, max, rule), stored -> {
            sending.remove(vote);
            unsent.removeQueued(vote);
            if (stored != SqlStore.Stored.YES) {
                plugin.getLogger().warning((stored == SqlStore.Stored.FULL ? SqlStore.MAX_WAITING + " votes are waiting"
                        : vote.username() + " already has " + max + " votes queued") + "; dropped one from "
                        + vote.service() + " for " + vote.username() + ".");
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
        if (!payHere || closing || claiming.contains(uuid)
                || !(isWaiting(player) ? votes.canBePaidOrHold(player) : votes.canBePaid(player))) {
            return;
        }
        claiming.add(uuid);
        boolean waited = votes.release(player) || joined;
        String name = player.getName();
        Set<String> names = new HashSet<>();
        votes.queueNames(name).forEach(queued -> names.add(queued.toLowerCase(Locale.ROOT)));
        votes.namesOf(name, prizeNames).forEach(owner -> names.add(owner.toLowerCase(Locale.ROOT)));
        SqlStore.Counting counting = counting();
        run("take waiting votes", () -> sql.claim(uuid, name, names, counting), claim -> {
            claiming.remove(uuid);
            taken.addAll(claim.taken());
            if (claim.isEmpty()) {
                return;
            }
            store.mirror(claim.stats());
            Player here = Bukkit.getPlayer(uuid);
            if (closing || here == null || !here.isOnline() || !votes.canBePaidOrHold(here)) {
                run("return votes that could not be paid", () -> {
                    sql.putBack(uuid, claim.votes(), claim.prizes());
                    return null;
                }, done -> { }, () -> plugin.getLogger().severe(name + " left, or changed profile, before "
                        + claim.votes().size() + " vote(s) and " + claim.prizes().size() + " prize(s) could be paid, and they could not be"
                        + " returned to the database. Votes from: " + claim.votes().stream()
                        .map(vote -> vote.vote().service()).toList() + "; prizes: " + claim.prizes().stream()
                        .map(prize -> prize.prize().kind() + " " + prize.prize().period()).toList()));
                return;
            }
            votes.payClaim(here, claim.votes(), claim.prizes().stream().map(SqlStore.ClaimedPrize::prize).toList(),
                    waited);
        }, () -> claiming.remove(uuid));
    }

    private SqlStore.Counting counting() {
        long now = System.currentTimeMillis();
        return new SqlStore.Counting(votes.rules(), votes.boards().rewardedPlaces(), now - votes.expireMillis(), now);
    }

    /** Whether a player of this name is known to have been on one of the servers. Any thread. */
    public boolean isTaken(String name) {
        return taken.contains(name.toLowerCase(Locale.ROOT));
    }

    public void seen(String name) {
        run("remember a name", () -> {
            sql.seen(name);
            return null;
        }, done -> { }, () -> { });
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

    public void edit(UUID uuid, String name, StatsEdit edit, Consumer<PlayerStats> done) {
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
        List<Prize> prizes = new ArrayList<>(old.allPrizes());
        for (Period period : Period.values()) {
            prizes.addAll(wonBeforeImport(old, period, counting));
        }
        run("import data.yml", () -> sql.add(fingerprint, old.all(), old.allQueued(), prizes, counting), added -> {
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

    // a week that ended after this server last ran with the file
    private List<Prize> wonBeforeImport(VoteStore old, Period period, SqlStore.Counting counting) {
        long key = old.period(period);
        if (Leaderboards.turn(period, key, votes.currentKey(period)) != Leaderboards.Turn.CLOSE) {
            return List.of();
        }
        List<Prize> won = new ArrayList<>();
        List<PlayerStats> standing = old.standing(period);
        for (int place : counting.rewardedPlaces().getOrDefault(period, Set.of())) {
            if (place >= 1 && place <= standing.size() && standing.get(place - 1).votes(period, key) > 0) {
                PlayerStats winner = standing.get(place - 1);
                won.add(new Prize(Prize.kindOf(period), winner.uuid(), winner.name(), place, winner.votes(period, key),
                        period.label(key), counting.now()));
            }
        }
        return won;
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
        payParty();
        claimCommands();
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
        int here = (int) Bukkit.getOnlinePlayers().stream().filter(votes::isReady).count();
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
        waitingVotes = Collections.unmodifiableMap(update.votes());
        prizeOwners = new HashSet<>();
        prizeNames = new HashSet<>();
        for (SqlStore.PrizeOwner prize : update.prizes()) {
            if (prize.uuid() != null) {
                prizeOwners.add(prize.uuid());
            } else {
                prizeNames.add(prize.name());
            }
        }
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
        if (!payHere || waitingVotes.isEmpty() && prizeOwners.isEmpty() && prizeNames.isEmpty()) {
            return;
        }
        for (Player player : List.copyOf(Bukkit.getOnlinePlayers())) {
            if (votes.isReady(player) && isWaiting(player)) {
                claim(player, false);
            }
        }
    }

    private boolean isWaiting(Player player) {
        return prizeOwners.contains(player.getUniqueId()) || votes.queuedCount(player.getName()) > 0
                || votes.namesOf(player.getName(), prizeNames).stream()
                .anyMatch(name -> prizeNames.contains(name.toLowerCase(Locale.ROOT)));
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

    private void hold(long party) {
        List<Player> players = List.copyOf(Bukkit.getOnlinePlayers());
        votes.party().begin(players);
        if (votes.party().hasGlobalCommands()) {
            if (votes.party().commandsOnce()) {
                // a lobby must not take them from the servers that can pay
                if (payHere) {
                    commandParties.add(party);
                    claimCommands();
                }
            } else {
                votes.party().runGlobalCommands();
            }
        }
        if (players.isEmpty() || !votes.party().hasReward()) {
            return;
        }
        Map<UUID, String> ready = new HashMap<>();
        // on a lobby, and for those who are still joining
        Map<UUID, String> later = new HashMap<>();
        for (Player player : players) {
            (payHere && votes.canBePaid(player) ? ready : later).put(player.getUniqueId(), player.getName());
        }
        owed.add(new Owed(party, ready, later));
        payParty();
    }

    // tried again every second until the database has answered
    private void claimCommands() {
        Long party = commandParties.peek();
        if (party == null || claimingCommands) {
            return;
        }
        claimingCommands = true;
        run("run the vote party's commands", () -> sql.claimPartyCommands(party), first -> {
            claimingCommands = false;
            commandParties.remove(party);
            if (first) {
                votes.party().runGlobalCommands();
            }
        }, () -> claimingCommands = false);
    }

    // tried again every second until the database has taken it
    private void payParty() {
        Owed next = owed.peek();
        if (next == null || payingParty) {
            return;
        }
        payingParty = true;
        run("pay a vote party", () -> sql.claimParty(next.party(), next.ready().keySet(), next.later()), unpaid -> {
            payingParty = false;
            owed.remove(next);
            Map<UUID, String> left = new HashMap<>();
            List<Player> paid = new ArrayList<>();
            for (UUID uuid : unpaid) {
                Player player = Bukkit.getPlayer(uuid);
                if (closing || player == null || !player.isOnline() || !votes.canBePaid(player)) {
                    left.put(uuid, next.ready().get(uuid));
                } else {
                    votes.party().reward(player);
                    paid.add(player);
                }
            }
            votes.saveAfterParty(paid);
            if (!left.isEmpty()) {
                run("keep party rewards for later", () -> {
                    sql.keepPartyPrizes(next.party(), left);
                    return null;
                }, done -> { }, () -> plugin.getLogger().severe("These players left, or changed profile, before they"
                        + " got the reward of a vote party, and it could not be kept for them: " + left.values()));
            }
        }, () -> {
            payingParty = false;
            if (closing) {
                plugin.getLogger().severe("The server stopped before the database could record who gets the reward of a"
                        + " vote party. Not paid: " + next.ready().values() + " " + next.later().values());
            }
        });
    }

    // ---- plumbing

    /** Whether the last thing asked of the database failed, or it is not answering. */
    public boolean isFailing() {
        return failing || looking && System.nanoTime() - lookingSince > SLOW_NANOS;
    }

    // exactly one of done and failed runs, on the main thread, in the order the work was handed in
    private <T> void run(String what, Callable<T> work, Consumer<T> done, Runnable failed) {
        CompletableFuture<Runnable> next = db.submit(what, () -> {
            try {
                T result = work.call();
                if (failing) {
                    failing = false;
                    lastFailureLog = 0;
                    plugin.getLogger().info("The database is back.");
                }
                return () -> done.accept(result);
            } catch (Exception | Error broken) {
                failing = true;
                long now = System.nanoTime();
                if (lastFailureLog == 0 || now - lastFailureLog >= FAILURE_LOG_INTERVAL_NANOS) {
                    lastFailureLog = now;
                    plugin.getLogger().log(Level.SEVERE, "Database problem (" + what + "). New votes are kept in "
                            + UNSENT_FILE + " and nothing is paid until it is back", broken);
                }
                return failed;
            }
        });
        // without a next step when the server stops before it is this one's turn
        next.whenComplete((step, dropped) -> main.execute(step != null ? step : failed));
    }

    /** Votes that still have to be stored because the database was away. */
    public int unsentCount() {
        return unsent.allQueued().size();
    }
}
