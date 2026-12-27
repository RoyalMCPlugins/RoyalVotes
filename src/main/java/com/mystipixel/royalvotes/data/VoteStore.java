package com.mystipixel.royalvotes.data;

import com.mystipixel.royalvotes.config.ConfigFiles;
import com.mystipixel.royalvotes.util.AtomicFiles;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Player totals, the offline queue, prizes waiting for their winner and the party counter, in one {@code data.yml}. Changes are main-thread
 * only; {@link #peek}, {@link #pendingCount} and {@link #top} may also be read by async placeholders.
 * Saves copy the data into a plain snapshot on the main thread, then build the YAML and write it through
 * a temp file on one writer thread, so a crash mid-write cannot truncate the data file and writes land
 * in order. The file each write replaces is kept as {@code data.yml.bak}.
 */
public final class VoteStore {

    public static final String FILE = "data.yml";

    // repeating a failed write every few seconds must not repeat the stack trace that often
    private static final long FAILURE_LOG_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final String FORMAT_KEY = "format";
    private static final String COMPLETE_KEY = "complete";
    private static final DateTimeFormatter BROKEN_SUFFIX = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** What {@link #load} found on disk. */
    public enum Loaded {
        /** data.yml was read, or there is none yet */
        OK,
        /** data.yml was unreadable and set aside; the previous save, data.yml.bak, was loaded instead */
        FROM_BACKUP,
        /** data.yml is unreadable and there is no usable backup; nothing was loaded and nothing will be saved */
        UNREADABLE
    }

    // null in tests, which never touch the leaderboard cache
    private final JavaPlugin plugin;
    private final Logger logger;
    private final File file;
    // false after an unreadable data.yml: saving then would replace the owner's file with an empty one
    private boolean usable = true;
    private volatile boolean writeFailed;
    private long lastFailureLog;
    private final Map<UUID, PlayerStats> stats = new ConcurrentHashMap<>();
    // lowercase username to queued votes; keyed by name because that is all a vote carries
    private final Map<String, List<PendingVote>> pending = new ConcurrentHashMap<>();
    private final List<Prize> prizes = new CopyOnWriteArrayList<>();
    private volatile int partyCount;
    // the counter has filled, but the party has not started: it waits for players or counts down
    private volatile boolean partyPending;
    // lowercase username to username: who voted towards the next party, and towards the pending one
    private final Map<String, String> partyVoters = new LinkedHashMap<>();
    private final Map<String, String> pendingPartyVoters = new LinkedHashMap<>();
    private volatile long week = Period.UNSET;
    private volatile long month = Period.UNSET;
    private boolean dirty;
    // rebuilt on the main thread only; async readers get the last published lists
    private volatile Tops topCache = Tops.EMPTY;
    private volatile boolean topStale = true;
    private final AtomicBoolean topRebuildQueued = new AtomicBoolean();
    private final Object writeLock = new Object();
    private long saveSequence;
    private long writtenSequence;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "RoyalVotes data writer");
        thread.setDaemon(true);
        return thread;
    });

    private record StatsRow(UUID uuid, String name, int total, int streak, int bestStreak,
                            long lastVoteDay, long lastVote, List<String> sites, long week, int weekVotes,
                            long month, int monthVotes) {
    }

    private record Snapshot(int partyCount, boolean partyPending, List<String> partyVoters,
                            List<String> pendingPartyVoters, long week, long month, List<StatsRow> stats,
                            Map<String, List<PendingVote>> pending, List<Prize> prizes) {
    }

    private record Tops(List<PlayerStats> all, List<PlayerStats> week, List<PlayerStats> month) {
        static final Tops EMPTY = new Tops(List.of(), List.of(), List.of());
    }

    public VoteStore(JavaPlugin plugin) {
        this(plugin, FILE);
    }

    /** One that keeps its data in another file of the plugin folder. */
    public VoteStore(JavaPlugin plugin, String fileName) {
        this(plugin, plugin.getDataFolder(), plugin.getLogger(), fileName);
    }

    VoteStore(JavaPlugin plugin, File folder, Logger logger) {
        this(plugin, folder, logger, FILE);
    }

    private VoteStore(JavaPlugin plugin, File folder, Logger logger, String fileName) {
        this.plugin = plugin;
        this.logger = logger;
        this.file = new File(folder, fileName);
    }

    /**
     * Read data.yml. A file that is not valid YAML is never treated as "no data": it is set aside as
     * {@code data.yml.broken-<time>} and the previous save is loaded from {@code data.yml.bak}, or, with
     * no usable backup, the file stays where it is and the store refuses to save over it.
     */
    public Loaded load() {
        clear();
        topStale = true;
        usable = true;
        if (!file.isFile()) {
            return Loaded.OK;
        }
        try {
            YamlConfiguration yaml = ConfigFiles.parse(file);
            String cutShort = cutShort(yaml);
            if (cutShort != null) {
                return recover(cutShort);
            }
            read(yaml);
            return Loaded.OK;
        } catch (IOException | InvalidConfigurationException | RuntimeException broken) {
            return recover(describe(broken));
        }
    }

    /**
     * A file can be valid YAML and still not be what was saved: empty, or cut off at a line boundary.
     * Loading that as the data would wipe or shrink everything at the next save. Files written since
     * the markers exist say so at the top and are complete only with the last line present; a file with
     * nothing in it is never something this plugin wrote. Null when the file looks whole.
     */
    private static String cutShort(YamlConfiguration yaml) {
        if (yaml.getKeys(false).isEmpty()) {
            return "the file is empty";
        }
        if (yaml.getInt(FORMAT_KEY, 1) >= 2 && !yaml.getBoolean(COMPLETE_KEY, false)) {
            return "the file is cut off before its last line";
        }
        return null;
    }

    private Loaded recover(String problem) {
        File backup = AtomicFiles.backupOf(file.toPath()).toFile();
        YamlConfiguration previous = null;
        if (backup.isFile()) {
            try {
                previous = ConfigFiles.parse(backup);
                String cutShort = cutShort(previous);
                if (cutShort != null) {
                    previous = null;
                    logger.severe(file.getName() + ".bak cannot be used either (" + cutShort + ").");
                }
            } catch (IOException | InvalidConfigurationException | RuntimeException alsoBroken) {
                logger.severe(file.getName() + ".bak cannot be read either (" + describe(alsoBroken) + ").");
            }
        }
        if (previous == null) {
            usable = false;
            logger.severe(file.getName() + " cannot be read (" + problem + ") and there is no usable " + file.getName() + ".bak."
                    + " Vote totals, streaks and queued votes were NOT loaded, and nothing will be saved,"
                    + " so the file is not overwritten. Repair it (or delete it to start from"
                    + " nothing) and restart.");
            return Loaded.UNREADABLE;
        }
        Path broken = file.toPath().resolveSibling(file.getName() + ".broken-" + LocalDateTime.now().format(BROKEN_SUFFIX));
        try {
            Files.copy(file.toPath(), broken, StandardCopyOption.REPLACE_EXISTING);
            // the failed read may have got part of the way
            clear();
            read(previous);
            // data.yml must hold the recovered state before anything else happens: were the broken file
            // still in place at the next start, with a newer backup, this recovery could not be repeated
            dirty = false;
            AtomicFiles.write(file.toPath(), serialise(snapshot()), false);
        } catch (IOException | RuntimeException failed) {
            clear();
            usable = false;
            logger.log(Level.SEVERE, file.getName() + " cannot be read (" + problem + ") and restoring its .bak"
                    + " failed. Nothing was loaded and nothing will be saved. Repair it and restart.",
                    failed);
            return Loaded.UNREADABLE;
        }
        logger.severe(file.getName() + " could not be read (" + problem + "). It was kept as " + broken.getFileName()
                + " and the previous save was loaded instead. Votes received after that"
                + " save may be missing.");
        return Loaded.FROM_BACKUP;
    }

    /** From now on this only mirrors a database: it is changed by {@code mirror} and never saved. */
    public void share() {
        usable = false;
    }

    public void mirror(int partyCount, boolean partyPending, long week, long month) {
        this.partyCount = partyCount;
        this.partyPending = partyPending;
        this.week = week;
        this.month = month;
        topStale = true;
    }

    public void mirror(PlayerStats changed) {
        stats.put(changed.uuid(), changed);
        topStale = true;
    }

    public Collection<PlayerStats> all() {
        return List.copyOf(stats.values());
    }

    public List<PendingVote> allQueued() {
        return pending.values().stream().flatMap(List::stream).toList();
    }

    public List<Prize> allPrizes() {
        return List.copyOf(prizes);
    }

    private void clear() {
        stats.clear();
        pending.clear();
        prizes.clear();
        partyCount = 0;
        partyPending = false;
        partyVoters.clear();
        pendingPartyVoters.clear();
        week = Period.UNSET;
        month = Period.UNSET;
    }

    private static String describe(Exception broken) {
        return broken instanceof InvalidConfigurationException invalid
                ? ConfigFiles.describe(invalid) : String.valueOf(broken.getMessage());
    }

    private void read(YamlConfiguration yaml) {
        partyCount = yaml.getInt("party.count", 0);
        partyPending = yaml.getBoolean("party.pending", false);
        yaml.getStringList("party.voters").forEach(name -> partyVoters.put(key(name), name));
        yaml.getStringList("party.pending-voters").forEach(name -> pendingPartyVoters.put(key(name), name));
        week = yaml.getLong("periods.week", Period.UNSET);
        month = yaml.getLong("periods.month", Period.UNSET);

        ConfigurationSection players = yaml.getConfigurationSection("players");
        if (players != null) {
            for (String key : players.getKeys(false)) {
                ConfigurationSection entry = players.getConfigurationSection(key);
                UUID uuid;
                try {
                    uuid = UUID.fromString(key);
                } catch (IllegalArgumentException notUuid) {
                    continue;
                }
                if (entry == null) {
                    continue;
                }
                PlayerStats loaded = new PlayerStats(uuid, entry.getString("name", "?"));
                loaded.total(entry.getInt("total"));
                loaded.streak(entry.getInt("streak"));
                loaded.bestStreak(entry.getInt("best-streak"));
                loaded.lastVoteDay(entry.getLong("last-vote-day", PlayerStats.NEVER));
                loaded.lastVote(entry.getLong("last-vote"));
                for (String site : entry.getStringList("sites")) {
                    int split = site.lastIndexOf('=');
                    try {
                        loaded.votedOn(site.substring(0, Math.max(0, split)), Long.parseLong(site.substring(split + 1)));
                    } catch (NumberFormatException edited) {
                        logger.warning("data.yml: '" + site + "' under players." + key + ".sites is not"
                                + " <site>=<time>; skipped.");
                    }
                }
                for (Period period : Period.values()) {
                    if (entry.isInt(period.id() + ".votes")) {
                        loaded.votes(period, entry.getLong(period.id() + ".key"), entry.getInt(period.id() + ".votes"));
                    }
                }
                stats.put(uuid, loaded);
            }
        }

        ConfigurationSection queued = yaml.getConfigurationSection("pending");
        if (queued != null) {
            for (String name : queued.getKeys(false)) {
                List<PendingVote> votes = new ArrayList<>();
                for (Map<?, ?> raw : queued.getMapList(name)) {
                    Object service = raw.get("service");
                    Object received = raw.get("received");
                    if (service == null || !(received instanceof Number time)) {
                        continue;
                    }
                    Object username = raw.get("username");
                    Object address = raw.get("address");
                    votes.add(new PendingVote(service.toString(),
                            username == null ? name : username.toString(),
                            address == null ? "" : address.toString(), time.longValue()));
                }
                if (!votes.isEmpty()) {
                    pending.put(key(votes.get(0).username()), votes);
                }
            }
        }

        for (Map<?, ?> raw : yaml.getMapList("prizes")) {
            try {
                Object uuid = raw.get("uuid");
                prizes.add(new Prize(Prize.Kind.valueOf(String.valueOf(raw.get("kind"))),
                        uuid == null ? null : UUID.fromString(uuid.toString()),
                        String.valueOf(raw.get("username")), ((Number) raw.get("rank")).intValue(),
                        ((Number) raw.get("votes")).intValue(), String.valueOf(raw.get("period")),
                        ((Number) raw.get("created")).longValue()));
            } catch (IllegalArgumentException | NullPointerException | ClassCastException edited) {
                logger.warning("data.yml: skipped an entry under prizes that cannot be read: " + raw);
            }
        }
    }

    private static String key(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    public PlayerStats stats(UUID uuid, String name) {
        PlayerStats found = stats.computeIfAbsent(uuid, id -> new PlayerStats(id, name));
        if (!name.equals(found.name())) {
            found.name(name);
            markDirty();
        }
        return found;
    }

    /** Stats if this player has ever voted; never creates an entry. */
    public PlayerStats peek(UUID uuid) {
        return stats.get(uuid);
    }

    public PlayerStats findByName(String name) {
        for (PlayerStats entry : stats.values()) {
            if (entry.name().equalsIgnoreCase(name)) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Most votes of all time first. Cached until the next change, since placeholders ask for it every tick
     * or so. Off the main thread this is the last list built there, and a rebuild is queued if it is stale.
     */
    public List<PlayerStats> top() {
        return tops().all();
    }

    /** Most votes in the period that is open now, first. Cached like {@link #top()}. */
    public List<PlayerStats> top(Period period) {
        return period == Period.WEEK ? tops().week() : tops().month();
    }

    private Tops tops() {
        if (topStale) {
            if (plugin == null) {
                return topCache;
            }
            if (plugin.getServer().isPrimaryThread()) {
                topStale = false;
                topCache = new Tops(sorted(entry -> entry.total(), false),
                        standing(Period.WEEK), standing(Period.MONTH));
            } else if (plugin.isEnabled() && topRebuildQueued.compareAndSet(false, true)) {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    topRebuildQueued.set(false);
                    tops();
                });
            }
        }
        return topCache;
    }

    /** As {@link #top(Period)}, built now. Between players with equally many votes, who got there first leads. */
    public List<PlayerStats> standing(Period period) {
        long key = period(period);
        return sorted(entry -> entry.votes(period, key), true);
    }

    private List<PlayerStats> sorted(ToIntFunction<PlayerStats> votes, boolean earliestFirst) {
        // counted once per player, so the order cannot change under the sort
        record Row(PlayerStats entry, int votes) {
        }
        Comparator<Row> order = Comparator.comparingInt(Row::votes).reversed();
        if (earliestFirst) {
            order = order.thenComparingLong(row -> row.entry().lastVote());
        }
        order = order.thenComparing(row -> row.entry().name(), String.CASE_INSENSITIVE_ORDER);
        return stats.values().stream()
                .map(entry -> new Row(entry, votes.applyAsInt(entry)))
                .filter(row -> row.votes() > 0)
                .sorted(order)
                .map(Row::entry)
                .toList();
    }

    /** The leaderboard period that is open, or {@link Period#UNSET} before the first one. */
    public long period(Period period) {
        return period == Period.WEEK ? week : month;
    }

    public void period(Period period, long key) {
        if (period == Period.WEEK) {
            week = key;
        } else {
            month = key;
        }
        markDirty();
    }

    /**
     * Queue a vote for an offline player.
     *
     * @return false when their queue is full and the vote was dropped
     */
    public boolean enqueue(PendingVote vote, int maxPerPlayer) {
        List<PendingVote> votes = pending.computeIfAbsent(key(vote.username()),
                name -> new ArrayList<>());
        if (votes.size() >= maxPerPlayer) {
            return false;
        }
        votes.add(vote);
        markDirty();
        return true;
    }

    /** Remove and return everything queued for a name, oldest first. */
    public List<PendingVote> drain(String username) {
        List<PendingVote> votes = pending.remove(key(username));
        if (votes == null) {
            return List.of();
        }
        markDirty();
        votes.sort(Comparator.comparingLong(PendingVote::receivedAt));
        return votes;
    }

    /** Put drained votes back, for a batch that could not be paid. Ignores the per-player cap. */
    public void requeue(List<PendingVote> votes) {
        for (PendingVote vote : votes) {
            pending.computeIfAbsent(key(vote.username()), name -> new ArrayList<>()).add(vote);
        }
        if (!votes.isEmpty()) {
            markDirty();
        }
    }

    /** Take one queued vote out. */
    public void removeQueued(PendingVote vote) {
        List<PendingVote> votes = pending.get(key(vote.username()));
        if (votes != null && votes.remove(vote)) {
            if (votes.isEmpty()) {
                pending.remove(key(vote.username()));
            }
            markDirty();
        }
    }

    /** A copy of what is queued for a name, in no particular order. */
    public List<PendingVote> queued(String username) {
        List<PendingVote> votes = pending.get(key(username));
        return votes == null ? List.of() : List.copyOf(votes);
    }

    /** The names votes are waiting for, in lower case. */
    public Set<String> queuedNames() {
        return Set.copyOf(pending.keySet());
    }

    public void addPrize(Prize prize) {
        addPrizes(List.of(prize));
    }

    public void addPrizes(List<Prize> added) {
        prizes.addAll(added);
        markDirty();
    }

    /** Whether {@link #takePrizes} would find anything. */
    public boolean hasPrize(UUID uuid, Predicate<String> isName) {
        return prizes.stream().anyMatch(prize -> isFor(prize, uuid, isName));
    }

    private static boolean isFor(Prize prize, UUID uuid, Predicate<String> isName) {
        return prize.uuid() != null ? prize.uuid().equals(uuid) : isName.test(prize.username());
    }

    /**
     * Remove and return the prizes of this player: by UUID, or by name where no UUID was known. A Bedrock player
     * can be on the list of one vote party under two spellings; that is still one prize.
     */
    public List<Prize> takePrizes(UUID uuid, Predicate<String> isName) {
        List<Prize> taken = prizes.stream().filter(prize -> isFor(prize, uuid, isName)).toList();
        if (taken.isEmpty()) {
            return taken;
        }
        prizes.removeAll(taken);
        markDirty();
        Set<Long> parties = new HashSet<>();
        return taken.stream().filter(prize -> prize.kind() != Prize.Kind.PARTY || parties.add(prize.createdAt()))
                .toList();
    }

    public int pendingCount(String username) {
        List<PendingVote> votes = pending.get(key(username));
        return votes == null ? 0 : votes.size();
    }

    /** Drop queued votes older than the cutoff; mistyped usernames would otherwise sit here forever. */
    public int expire(long cutoffMillis) {
        int removed = 0;
        var iterator = pending.values().iterator();
        while (iterator.hasNext()) {
            List<PendingVote> votes = iterator.next();
            int before = votes.size();
            votes.removeIf(vote -> vote.receivedAt() < cutoffMillis);
            removed += before - votes.size();
            if (votes.isEmpty()) {
                iterator.remove();
            }
        }
        // leaderboard prizes stay: there are only a few, and they were won, not sent by a stranger
        boolean prizesExpired = prizes.removeIf(prize -> prize.kind() == Prize.Kind.PARTY
                && prize.createdAt() < cutoffMillis);
        if (removed > 0 || prizesExpired) {
            markDirty();
        }
        return removed;
    }

    public int partyCount() {
        return partyCount;
    }

    public void partyCount(int partyCount) {
        this.partyCount = Math.max(0, partyCount);
        markDirty();
    }

    public boolean partyPending() {
        return partyPending;
    }

    /** @param max how many names to remember; more are left out */
    public void addPartyVoter(String username, int max) {
        if (partyVoters.size() < max) {
            partyVoters.put(key(username), username);
            markDirty();
        }
    }

    /** The counter is full: from here on votes, and the players casting them, count towards the party after. */
    public void partyPending(int nextCount) {
        partyPending = true;
        pendingPartyVoters.putAll(partyVoters);
        partyVoters.clear();
        partyCount(nextCount);
    }

    /** The pending party starts now. Returns who voted for it. */
    public List<String> startPendingParty() {
        List<String> voters = List.copyOf(pendingPartyVoters.values());
        pendingPartyVoters.clear();
        partyPending = false;
        markDirty();
        return voters;
    }

    public void markDirty() {
        dirty = true;
        topStale = true;
    }

    public void saveIfDirty(boolean async) {
        // a write that failed is tried again here, on the save timer and at shutdown, until one lands
        if (!usable || (!dirty && !writeFailed)) {
            return;
        }
        dirty = false;
        Snapshot snapshot = snapshot();
        long sequence = ++saveSequence;
        if (async) {
            try {
                writer.execute(() -> write(serialise(snapshot), sequence));
                return;
            } catch (RejectedExecutionException closed) {
                // writer already shut down; fall through and write here
            }
        }
        write(serialise(snapshot), sequence);
    }

    /**
     * Save now, and run {@code afterWrite} on the writer thread once the write is done, with true when
     * the file on disk holds this state. Used before paying queued votes, so a crash after the payout
     * cannot bring the queue back and pay it twice. When the writer is already shut down this writes
     * here and runs {@code afterWrite} straight away.
     */
    public void saveThen(Consumer<Boolean> afterWrite) {
        if (!usable) {
            afterWrite.accept(false);
            return;
        }
        dirty = false;
        Snapshot snapshot = snapshot();
        long sequence = ++saveSequence;
        try {
            writer.execute(() -> afterWrite.accept(write(serialise(snapshot), sequence)));
            return;
        } catch (RejectedExecutionException closed) {
            // fall through
        }
        afterWrite.accept(write(serialise(snapshot), sequence));
    }

    /** Finish queued writes, then write whatever is still dirty on this thread. Call on disable. */
    public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(30, TimeUnit.SECONDS)) {
                logger.warning(file.getName() + " writer did not finish in 30s; saving anyway.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        saveIfDirty(false);
    }

    // field copies only, so the main thread never pays for the YAML
    private Snapshot snapshot() {
        List<StatsRow> rows = new ArrayList<>(stats.size());
        for (PlayerStats entry : stats.values()) {
            rows.add(new StatsRow(entry.uuid(), entry.name(), entry.total(), entry.streak(),
                    entry.bestStreak(), entry.lastVoteDay(), entry.lastVote(),
                    entry.sites().entrySet().stream().map(site -> site.getKey() + "=" + site.getValue()).toList(),
                    entry.periodKey(Period.WEEK), entry.votes(Period.WEEK, entry.periodKey(Period.WEEK)),
                    entry.periodKey(Period.MONTH), entry.votes(Period.MONTH, entry.periodKey(Period.MONTH))));
        }
        Map<String, List<PendingVote>> queued = new LinkedHashMap<>();
        for (Map.Entry<String, List<PendingVote>> entry : pending.entrySet()) {
            queued.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return new Snapshot(partyCount, partyPending, List.copyOf(partyVoters.values()),
                List.copyOf(pendingPartyVoters.values()), week, month, rows, queued, List.copyOf(prizes));
    }

    private static String serialise(Snapshot snapshot) {
        YamlConfiguration yaml = new YamlConfiguration();
        // first and last key: see cutShort()
        yaml.set(FORMAT_KEY, 2);
        yaml.set("party.count", snapshot.partyCount());
        if (snapshot.partyPending()) {
            yaml.set("party.pending", true);
            yaml.set("party.pending-voters", snapshot.pendingPartyVoters());
        }
        if (!snapshot.partyVoters().isEmpty()) {
            yaml.set("party.voters", snapshot.partyVoters());
        }
        if (snapshot.week() != Period.UNSET) {
            yaml.set("periods.week", snapshot.week());
        }
        if (snapshot.month() != Period.UNSET) {
            yaml.set("periods.month", snapshot.month());
        }
        for (StatsRow entry : snapshot.stats()) {
            String base = "players." + entry.uuid();
            yaml.set(base + ".name", entry.name());
            yaml.set(base + ".total", entry.total());
            yaml.set(base + ".streak", entry.streak());
            yaml.set(base + ".best-streak", entry.bestStreak());
            yaml.set(base + ".last-vote-day", entry.lastVoteDay());
            yaml.set(base + ".last-vote", entry.lastVote());
            if (!entry.sites().isEmpty()) {
                yaml.set(base + ".sites", entry.sites());
            }
            if (entry.week() != Period.UNSET) {
                yaml.set(base + ".week.key", entry.week());
                yaml.set(base + ".week.votes", entry.weekVotes());
            }
            if (entry.month() != Period.UNSET) {
                yaml.set(base + ".month.key", entry.month());
                yaml.set(base + ".month.votes", entry.monthVotes());
            }
        }
        // Bedrock-style names can start with '.', which is YamlConfiguration's path separator, so the
        // key is made path-safe with a character no username can contain ('_' would merge ".steve"
        // with "_steve"). Loading never reads the key back: each vote carries its username.
        ConfigurationSection queued = yaml.createSection("pending");
        for (Map.Entry<String, List<PendingVote>> entry : snapshot.pending().entrySet()) {
            List<Map<String, Object>> votes = new ArrayList<>();
            for (PendingVote vote : entry.getValue()) {
                Map<String, Object> raw = new LinkedHashMap<>();
                raw.put("service", vote.service());
                raw.put("username", vote.username());
                raw.put("address", vote.address());
                raw.put("received", vote.receivedAt());
                votes.add(raw);
            }
            queued.set(entry.getKey().replace('.', '~'), votes);
        }
        if (!snapshot.prizes().isEmpty()) {
            List<Map<String, Object>> waiting = new ArrayList<>();
            for (Prize prize : snapshot.prizes()) {
                Map<String, Object> raw = new LinkedHashMap<>();
                raw.put("kind", prize.kind().name());
                if (prize.uuid() != null) {
                    raw.put("uuid", prize.uuid().toString());
                }
                raw.put("username", prize.username());
                raw.put("rank", prize.rank());
                raw.put("votes", prize.votes());
                raw.put("period", prize.period());
                raw.put("created", prize.createdAt());
                waiting.add(raw);
            }
            yaml.set("prizes", waiting);
        }
        yaml.set(COMPLETE_KEY, true);
        return yaml.saveToString();
    }

    // true when the file now holds this snapshot or a newer one
    private boolean write(String serialised, long sequence) {
        synchronized (writeLock) {
            // the shutdown write can race a queued one; never let an older snapshot replace a newer one
            if (sequence <= writtenSequence) {
                return true;
            }
            try {
                AtomicFiles.write(file.toPath(), serialised, true);
                writtenSequence = sequence;
                writeFailed = false;
                return true;
            } catch (IOException | RuntimeException failed) {
                writeFailed = true;
                long now = System.nanoTime();
                if (lastFailureLog == 0 || now - lastFailureLog >= FAILURE_LOG_INTERVAL_NANOS) {
                    lastFailureLog = now;
                    logger.log(Level.SEVERE, "Could not save " + file.getName() + "; trying again every few seconds and"
                            + " at shutdown. Vote totals since the last successful save are lost if the"
                            + " server stops before a save succeeds", failed);
                }
                return false;
            }
        }
    }
}
