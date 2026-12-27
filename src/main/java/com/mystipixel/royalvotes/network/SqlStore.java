package com.mystipixel.royalvotes.network;

import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.SchemaVersion;
import com.mystipixel.royalcommon.storage.TxRunner;
import com.mystipixel.royalvotes.board.Leaderboards;
import com.mystipixel.royalvotes.data.PaidVote;
import com.mystipixel.royalvotes.data.PendingVote;
import com.mystipixel.royalvotes.data.Period;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.data.Prize;
import com.mystipixel.royalvotes.data.StatsEdit;
import com.mystipixel.royalvotes.data.VoteRules;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * Votes shared by several servers through one database. A vote is queued here by whichever server received it,
 * and claimed by the server its player is on. Every change first locks the one "change" row, so changes happen one
 * after another across the network and a server that asks for everything after change N misses nothing.
 *
 * <p>All methods block and belong on the database thread.
 */
final class SqlStore {

    private static final int SCHEMA = 1;
    private static final int MAX_NAME = 64;
    private static final int MAX_SERVICE = 190;
    /** A server that has not reported for this long is off. */
    private static final long SERVER_TIMEOUT_MILLIS = 20_000;
    private static final long KEEP_PARTIES_MILLIS = 60L * 86_400_000L;
    /** Votes that can wait in total, so that a flood of made-up names cannot slow every server down. */
    static final int MAX_WAITING = 50_000;
    /** Places kept of a finished week or month, for the announcement on every server. */
    private static final int KEPT_PLACES = 100;

    // stands for a party's global-commands among the players it has paid
    private static final UUID COMMANDS = new UUID(0, 0);
    private static final String CHANGE = "change_no";
    private static final String PARTY_COUNT = "party_count";
    private static final String PARTY_PENDING = "party_pending";
    private static final String PARTY_STARTS_AT = "party_starts_at";

    /** What party a vote counts towards, from config.yml. */
    record PartyRule(boolean enabled, int required, boolean keepVoters, int maxVoters) {
    }

    /** The settings that decide how votes are counted, from config.yml, and the time it is. */
    record Counting(VoteRules rules, Map<Period, Set<Integer>> rewardedPlaces, long oldestVote, long now) {
    }

    /** Everything that is one number for the whole network. */
    record State(long change, int partyCount, boolean partyPending, long partyStartsAt, long week, long month) {
        long period(Period period) {
            return period == Period.WEEK ? week : month;
        }
    }

    enum Stored {
        YES,
        /** its player has too many votes waiting */
        PLAYER_FULL,
        /** too many votes are waiting altogether */
        FULL
    }

    record Waiting(int votes, long newest) {
    }

    record PrizeOwner(UUID uuid, String name) {
    }

    /** A prize taken from the database, with the party it belongs to (0 for a leaderboard). */
    record ClaimedPrize(Prize prize, long party) {
    }

    /**
     * What a server has to pay to one player.
     *
     * @param taken the names asked for that belong to somebody else, whose votes were left alone
     */
    record Claim(List<PaidVote> votes, List<ClaimedPrize> prizes, PlayerStats stats, Set<String> taken) {
        boolean isEmpty() {
            return votes.isEmpty() && prizes.isEmpty();
        }
    }

    /**
     * What changed since the last look.
     *
     * @param finished the standing of a week or month that has closed meanwhile
     * @param parties  the parties that started meanwhile
     */
    record Update(State state, long databaseTime, List<PlayerStats> players, Map<String, Waiting> votes,
                  List<PrizeOwner> prizes, Map<Period, Finished> finished, List<Long> parties) {
    }

    record Finished(long key, List<Leaderboards.Place> places) {
    }

    private interface Change<T> {
        T run(Connection connection, long change) throws SQLException;
    }

    private final TxRunner db;
    private final Dialect dialect;
    private final String prefix;

    SqlStore(TxRunner db, String tablePrefix) {
        this.db = db;
        this.dialect = db.dialect();
        this.prefix = tablePrefix + "_";
    }

    // ---- tables

    void createTables() throws SQLException {
        new SchemaVersion(db, prefix.substring(0, prefix.length() - 1)).ensure(SCHEMA,
                (connection, unused, from, to) -> {
                    String id = dialect == Dialect.MYSQL ? "BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY"
                            : "INTEGER PRIMARY KEY AUTOINCREMENT";
                    String end = dialect == Dialect.MYSQL ? ") ENGINE=InnoDB CHARACTER SET utf8mb4" : ")";
                    try (Statement sql = connection.createStatement()) {
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "state"
                                + " (name VARCHAR(32) NOT NULL PRIMARY KEY, amount BIGINT NOT NULL" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "players"
                                + " (uuid CHAR(36) NOT NULL PRIMARY KEY, name VARCHAR(64) NOT NULL,"
                                + " total INT NOT NULL, streak INT NOT NULL, best_streak INT NOT NULL,"
                                + " last_vote_day BIGINT NOT NULL, last_vote BIGINT NOT NULL, sites TEXT NOT NULL,"
                                + " week_key BIGINT NOT NULL, week_votes INT NOT NULL,"
                                + " month_key BIGINT NOT NULL, month_votes INT NOT NULL,"
                                + " changed BIGINT NOT NULL" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "votes (id " + id
                                + ", name_key VARCHAR(64) NOT NULL, username VARCHAR(64) NOT NULL,"
                                + " service VARCHAR(190) NOT NULL, address VARCHAR(64) NOT NULL,"
                                + " received BIGINT NOT NULL, counted VARCHAR(100)" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "prizes (id " + id
                                + ", kind VARCHAR(16) NOT NULL, uuid CHAR(36), name_key VARCHAR(64) NOT NULL,"
                                + " username VARCHAR(64) NOT NULL, place INT NOT NULL, votes INT NOT NULL,"
                                + " period VARCHAR(16) NOT NULL, created BIGINT NOT NULL, party BIGINT NOT NULL" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "party_voters"
                                + " (pending INT NOT NULL, name_key VARCHAR(64) NOT NULL,"
                                + " username VARCHAR(64) NOT NULL, PRIMARY KEY (pending, name_key)" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "parties (id " + id
                                + ", started BIGINT NOT NULL" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "party_paid"
                                + " (party BIGINT NOT NULL, uuid CHAR(36) NOT NULL, PRIMARY KEY (party, uuid)" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "results"
                                + " (kind VARCHAR(16) NOT NULL, period_key BIGINT NOT NULL, place INT NOT NULL,"
                                + " name VARCHAR(64) NOT NULL, votes INT NOT NULL,"
                                + " PRIMARY KEY (kind, period_key, place)" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "servers"
                                + " (id CHAR(36) NOT NULL PRIMARY KEY, online INT NOT NULL, beat BIGINT NOT NULL"
                                + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "imports"
                                + " (id VARCHAR(64) NOT NULL PRIMARY KEY, created BIGINT NOT NULL" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "received"
                                + " (ref CHAR(36) NOT NULL PRIMARY KEY, received BIGINT NOT NULL" + end);
                        sql.executeUpdate("CREATE TABLE IF NOT EXISTS " + prefix + "names"
                                + " (name_key VARCHAR(64) NOT NULL PRIMARY KEY" + end);
                        index(sql, "received", "received");
                        index(sql, "players", "changed");
                        index(sql, "votes", "name_key");
                        index(sql, "prizes", "name_key");
                        index(sql, "prizes", "uuid");
                        for (Map.Entry<String, Long> row : Map.of(CHANGE, 0L, PARTY_COUNT, 0L, PARTY_PENDING, 0L,
                                PARTY_STARTS_AT, 0L, Period.WEEK.id(), Period.UNSET,
                                Period.MONTH.id(), Period.UNSET).entrySet()) {
                            update(connection, dialect.insertIgnore() + " INTO " + prefix
                                    + "state (name, amount) VALUES (?, ?)", row.getKey(), row.getValue());
                        }
                    }
                });
    }

    // a migration that was cut off has made some of them already
    private void index(Statement sql, String table, String column) throws SQLException {
        String name = prefix + table + "_" + column;
        if (dialect == Dialect.MYSQL) {
            try (ResultSet found = sql.executeQuery("SELECT 1 FROM information_schema.statistics WHERE table_schema"
                    + " = DATABASE() AND table_name = '" + prefix + table + "' AND index_name = '" + name + "'")) {
                if (found.next()) {
                    return;
                }
            }
            sql.executeUpdate("CREATE INDEX " + name + " ON " + prefix + table + " (" + column + ")");
        } else {
            sql.executeUpdate("CREATE INDEX IF NOT EXISTS " + name + " ON " + prefix + table + " (" + column + ")");
        }
    }

    // ---- votes

    /**
     * Queue a vote and count it towards the party. Safe to repeat when it is not known whether it worked: the
     * same vote is stored once.
     */
    Stored submit(PendingVote vote, int maxPerPlayer, PartyRule party) throws SQLException {
        String ref = UUID.nameUUIDFromBytes((vote.receivedAt() + "\n" + vote.username() + "\n" + vote.service() + "\n"
                + vote.address()).getBytes(StandardCharsets.UTF_8)).toString();
        return change((connection, change) -> {
            if (update(connection, dialect.insertIgnore() + " INTO " + prefix + "received (ref, received)"
                    + " VALUES (?, ?)", ref, vote.receivedAt()) == 0) {
                return Stored.YES;
            }
            Stored room = number(connection, "SELECT COUNT(*) FROM " + prefix + "votes WHERE name_key = ?",
                    key(vote.username())) >= maxPerPlayer ? Stored.PLAYER_FULL
                    : number(connection, "SELECT COUNT(*) FROM " + prefix + "votes") >= MAX_WAITING ? Stored.FULL
                    : Stored.YES;
            if (room == Stored.YES) {
                insertVote(connection, vote, null);
            }
            if (party.enabled()) {
                countTowardsParty(connection, vote.username(), party);
            }
            return room;
        });
    }

    private void countTowardsParty(Connection connection, String voter, PartyRule party) throws SQLException {
        if (party.keepVoters() && number(connection, "SELECT COUNT(*) FROM " + prefix
                + "party_voters WHERE pending = 0") < party.maxVoters()) {
            update(connection, dialect.insertIgnore() + " INTO " + prefix
                    + "party_voters (pending, name_key, username) VALUES (0, ?, ?)", key(voter), cut(voter, MAX_NAME));
        }
        State state = state(connection);
        int count = state.partyCount() + 1;
        if (count >= party.required() && !state.partyPending()) {
            fillParty(connection, 0);
        } else {
            set(connection, PARTY_COUNT, count);
        }
    }

    private void insertVote(Connection connection, PendingVote vote, PaidVote counted) throws SQLException {
        update(connection, "INSERT INTO " + prefix + "votes (name_key, username, service, address, received, counted)"
                        + " VALUES (?, ?, ?, ?, ?, ?)", key(vote.username()), cut(vote.username(), MAX_NAME),
                cut(vote.service(), MAX_SERVICE), cut(vote.address(), 64), vote.receivedAt(),
                counted == null ? null : counted.total() + ";" + counted.streak() + ";" + counted.bestStreak() + ";"
                        + counted.previousStreak() + ";" + counted.newStreakDay());
    }

    /**
     * Take everything that is waiting for a player, and count the votes. Once this returns, no other server can
     * get them, so the caller must pay them or call {@link #putBack}.
     *
     * @param names lowercase names the player's votes and prizes may be under. One that is not their own is left
     *              out when a player of that name has been on any of the servers
     */
    Claim claim(UUID uuid, String name, Collection<String> names, Counting counting) throws SQLException {
        return change((connection, change) -> {
            closeFinished(connection, change, counting);
            State state = state(connection);
            Set<String> taken = new HashSet<>();
            for (String other : names) {
                if (!other.equals(key(name)) && number(connection, "SELECT COUNT(*) FROM " + prefix
                        + "names WHERE name_key = ?", other) > 0) {
                    taken.add(other);
                }
            }
            List<Object> keys = new ArrayList<>(names);
            keys.removeAll(taken);
            String in = marks(keys.size());

            PlayerStats stats = player(connection, uuid, name);
            List<PaidVote> votes = new ArrayList<>();
            boolean counted = false;
            try (PreparedStatement sql = prepare(connection, "SELECT username, service, address, received, counted"
                    + " FROM " + prefix + "votes WHERE name_key IN (" + in + ") ORDER BY received, id", keys.toArray());
                 ResultSet row = sql.executeQuery()) {
                while (row.next()) {
                    PendingVote vote = new PendingVote(row.getString(2), row.getString(1), row.getString(3),
                            row.getLong(4));
                    String before = row.getString(5);
                    if (before != null) {
                        votes.add(counted(vote, before));
                    } else if (vote.receivedAt() >= counting.oldestVote()) {
                        votes.add(counting.rules().apply(stats, vote, state.week(), state.month()));
                        counted = true;
                    }
                }
            }
            update(connection, "DELETE FROM " + prefix + "votes WHERE name_key IN (" + in + ")", keys.toArray());
            if (counted) {
                save(connection, stats, change);
            }
            return new Claim(votes, takePrizes(connection, uuid, keys), stats, taken);
        });
    }

    /** Remember that a player of this name exists. */
    void seen(String name) throws SQLException {
        db.inTransaction(tx -> update(tx.connection(), dialect.insertIgnore() + " INTO " + prefix
                + "names (name_key) VALUES (?)", key(name)));
    }

    private List<ClaimedPrize> takePrizes(Connection connection, UUID uuid, List<Object> keys) throws SQLException {
        String where = " WHERE uuid = ? OR (uuid IS NULL AND name_key IN (" + marks(keys.size()) + "))";
        List<Object> owner = new ArrayList<>(keys);
        owner.add(0, uuid.toString());
        List<ClaimedPrize> found = new ArrayList<>();
        try (PreparedStatement sql = prepare(connection, "SELECT kind, uuid, username, place, votes, period, created,"
                + " party FROM " + prefix + "prizes" + where + " ORDER BY id", owner.toArray());
             ResultSet row = sql.executeQuery()) {
            while (row.next()) {
                found.add(new ClaimedPrize(new Prize(Prize.Kind.valueOf(row.getString(1)),
                        row.getString(2) == null ? null : UUID.fromString(row.getString(2)), row.getString(3),
                        row.getInt(4), row.getInt(5), row.getString(6), row.getLong(7)), row.getLong(8)));
            }
        }
        if (found.isEmpty()) {
            return found;
        }
        update(connection, "DELETE FROM " + prefix + "prizes" + where, owner.toArray());
        List<ClaimedPrize> prizes = new ArrayList<>();
        for (ClaimedPrize prize : found) {
            // somebody who was online at the party has had this one
            if (prize.party() == 0 || markPaid(connection, prize.party(), uuid)) {
                prizes.add(prize);
            }
        }
        return prizes;
    }

    private boolean markPaid(Connection connection, long party, UUID uuid) throws SQLException {
        return update(connection, dialect.insertIgnore() + " INTO " + prefix + "party_paid (party, uuid) VALUES (?, ?)",
                party, uuid.toString()) > 0;
    }

    /** Return a claim that could not be paid because the player left. Its votes stay counted. */
    void putBack(UUID uuid, List<PaidVote> votes, List<ClaimedPrize> prizes) throws SQLException {
        change((connection, change) -> {
            for (PaidVote vote : votes) {
                insertVote(connection, vote.vote(), vote);
            }
            for (ClaimedPrize prize : prizes) {
                insertPrize(connection, prize.prize(), prize.party());
                if (prize.party() != 0) {
                    update(connection, "DELETE FROM " + prefix + "party_paid WHERE party = ? AND uuid = ?",
                            prize.party(), uuid.toString());
                }
            }
            return null;
        });
    }

    private static PaidVote counted(PendingVote vote, String text) {
        String[] parts = text.split(";");
        return new PaidVote(vote, Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]),
                Integer.parseInt(parts[3]), Boolean.parseBoolean(parts[4]));
    }

    private void insertPrize(Connection connection, Prize prize, long party) throws SQLException {
        update(connection, "INSERT INTO " + prefix + "prizes (kind, uuid, name_key, username, place, votes, period,"
                        + " created, party) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", prize.kind().name(),
                prize.uuid() == null ? null : prize.uuid().toString(), key(prize.username()),
                cut(prize.username(), MAX_NAME), prize.rank(), prize.votes(), prize.period(), prize.createdAt(), party);
    }

    /** The votes waiting under these names, oldest first. */
    List<PendingVote> queued(Collection<String> names) throws SQLException {
        return db.inTransaction(tx -> {
            List<PendingVote> votes = new ArrayList<>();
            try (PreparedStatement sql = prepare(tx.connection(), "SELECT service, username, address, received FROM "
                    + prefix + "votes WHERE name_key IN (" + marks(names.size()) + ") ORDER BY received", names.toArray());
                 ResultSet row = sql.executeQuery()) {
                while (row.next()) {
                    votes.add(new PendingVote(row.getString(1), row.getString(2), row.getString(3), row.getLong(4)));
                }
            }
            return votes;
        });
    }

    int clearQueued(Collection<String> names) throws SQLException {
        return change((connection, change) -> update(connection, "DELETE FROM " + prefix + "votes WHERE name_key IN ("
                + marks(names.size()) + ")", names.toArray()));
    }

    /** Change one player's numbers. Returns them as they are afterwards. */
    PlayerStats edit(UUID uuid, String name, Counting counting, StatsEdit edit) throws SQLException {
        return change((connection, change) -> {
            closeFinished(connection, change, counting);
            PlayerStats stats = player(connection, uuid, name);
            edit.apply(stats, state(connection)::period);
            save(connection, stats, change);
            return stats;
        });
    }

    /** Drop votes and party prizes nobody came for, and what is left of old parties and stopped servers. */
    void expire(long cutoffMillis) throws SQLException {
        change((connection, change) -> {
            update(connection, "DELETE FROM " + prefix + "votes WHERE received < ?", cutoffMillis);
            update(connection, "DELETE FROM " + prefix + "prizes WHERE kind = ? AND created < ?",
                    Prize.Kind.PARTY.name(), cutoffMillis);
            // after that long the vote would not be paid any more either
            update(connection, "DELETE FROM " + prefix + "received WHERE received < ?", cutoffMillis - 86_400_000L);
            long now = now(connection);
            // a prize can still name a party for as long as offline.expire-days, so keep well past that
            long oldest = Math.min(now - KEEP_PARTIES_MILLIS, cutoffMillis - KEEP_PARTIES_MILLIS);
            update(connection, "DELETE FROM " + prefix + "party_paid WHERE party IN (SELECT id FROM " + prefix
                    + "parties WHERE started < ?)", oldest);
            update(connection, "DELETE FROM " + prefix + "parties WHERE started < ?", oldest);
            update(connection, "DELETE FROM " + prefix + "servers WHERE beat < ?", now - 3_600_000L);
            return null;
        });
    }

    // ---- weeks and months

    /** Close the weeks and months that are over, on whichever server notices first. */
    void closeFinished(Counting counting) throws SQLException {
        change((connection, change) -> {
            closeFinished(connection, change, counting);
            return null;
        });
    }

    private void closeFinished(Connection connection, long change, Counting counting) throws SQLException {
        State state = state(connection);
        long millis = counting.now();
        for (Period period : Period.values()) {
            long open = state.period(period);
            long now = period.keyOf(counting.rules().dayOf(millis));
            Leaderboards.Turn turn = Leaderboards.turn(period, open, now);
            if (turn == Leaderboards.Turn.STAY) {
                continue;
            }
            if (turn == Leaderboards.Turn.CLOSE) {
                close(connection, change, period, open, counting.rewardedPlaces().getOrDefault(period, Set.of()), millis);
            }
            set(connection, period.id(), now);
        }
    }

    private void close(Connection connection, long change, Period period, long key, Set<Integer> rewarded, long now)
            throws SQLException {
        String votes = period.id() + "_votes";
        int places = Math.max(KEPT_PLACES, rewarded.stream().mapToInt(Integer::intValue).max().orElse(0));
        List<PlayerStats> standing = new ArrayList<>();
        try (PreparedStatement sql = prepare(connection, "SELECT " + PLAYER_COLUMNS + " FROM " + prefix + "players WHERE "
                + period.id() + "_key = ? AND " + votes + " > 0 ORDER BY " + votes + " DESC, last_vote, name LIMIT "
                + places, key);
             ResultSet row = sql.executeQuery()) {
            while (row.next()) {
                standing.add(player(row));
            }
        }
        for (int place = 1; place <= standing.size(); place++) {
            PlayerStats winner = standing.get(place - 1);
            update(connection, dialect.insertIgnore() + " INTO " + prefix + "results (kind, period_key, place, name,"
                    + " votes) VALUES (?, ?, ?, ?, ?)", period.id(), key, place, winner.name(), winner.votes(period, key));
            if (rewarded.contains(place)) {
                insertPrize(connection, new Prize(Prize.kindOf(period), winner.uuid(), winner.name(), place,
                        winner.votes(period, key), period.label(key), now), 0);
            }
        }
        // so that the same period cannot be paid again if a clock goes back
        update(connection, "UPDATE " + prefix + "players SET " + votes + " = 0, changed = ? WHERE " + period.id()
                + "_key = ? AND " + votes + " > 0", change, key);
    }

    // ---- vote parties

    void setPartyCount(int count) throws SQLException {
        change((connection, change) -> {
            set(connection, PARTY_COUNT, Math.max(0, count));
            return null;
        });
    }

    /** Start a party for a staff member: without waiting for players, but with the countdown. */
    void requestParty(long countdownMillis) throws SQLException {
        change((connection, change) -> {
            State state = state(connection);
            if (!state.partyPending()) {
                fillParty(connection, 0);
            }
            if (state.partyStartsAt() == 0) {
                set(connection, PARTY_STARTS_AT, now(connection) + countdownMillis);
            }
            return null;
        });
    }

    private void fillParty(Connection connection, int nextCount) throws SQLException {
        set(connection, PARTY_PENDING, 1);
        set(connection, PARTY_STARTS_AT, 0);
        set(connection, PARTY_COUNT, nextCount);
        update(connection, "DELETE FROM " + prefix + "party_voters WHERE pending = 1");
        update(connection, "UPDATE " + prefix + "party_voters SET pending = 1 WHERE pending = 0");
    }

    /**
     * Move a pending party on: begin its countdown once enough players are online on all servers together, and
     * start it when the countdown is over. Any server may do either.
     */
    void advanceParty(int minOnline, long countdownMillis, int required) throws SQLException {
        change((connection, change) -> {
            State state = state(connection);
            if (!state.partyPending()) {
                return null;
            }
            long now = now(connection);
            long startsAt = state.partyStartsAt();
            if (startsAt == 0) {
                if (online(connection, now) < Math.max(1, minOnline)) {
                    return null;
                }
                startsAt = now + countdownMillis;
                set(connection, PARTY_STARTS_AT, startsAt);
            }
            if (now >= startsAt) {
                startParty(connection, state, now, required);
            }
            return null;
        });
    }

    private void startParty(Connection connection, State state, long now, int required) throws SQLException {
        long party;
        try (PreparedStatement sql = connection.prepareStatement("INSERT INTO " + prefix
                + "parties (started) VALUES (?)", Statement.RETURN_GENERATED_KEYS)) {
            sql.setLong(1, now);
            sql.executeUpdate();
            try (ResultSet id = sql.getGeneratedKeys()) {
                id.next();
                party = id.getLong(1);
            }
        }
        // one for every voter: those who are online now are paid for the party itself, and then this one is dropped
        update(connection, "INSERT INTO " + prefix + "prizes (kind, uuid, name_key, username, place, votes, period,"
                + " created, party) SELECT ?, NULL, name_key, username, 0, 0, '', ?, ? FROM " + prefix
                + "party_voters WHERE pending = 1", Prize.Kind.PARTY.name(), System.currentTimeMillis(), party);
        update(connection, "DELETE FROM " + prefix + "party_voters WHERE pending = 1");
        set(connection, PARTY_PENDING, 0);
        set(connection, PARTY_STARTS_AT, 0);
        if (state.partyCount() >= required) {
            // filled again while this one was waiting
            fillParty(connection, state.partyCount() - required);
        }
    }

    /**
     * Of these players, those who have not had the reward of this party yet; from now on they have.
     *
     * @param later players who cannot take it at this moment, for whom it is kept
     */
    Set<UUID> claimParty(long party, Collection<UUID> players, Map<UUID, String> later) throws SQLException {
        return change((connection, change) -> {
            for (Map.Entry<UUID, String> player : later.entrySet()) {
                keep(connection, party, player);
            }
            Set<UUID> unpaid = new HashSet<>();
            for (UUID player : players) {
                if (markPaid(connection, party, player)) {
                    unpaid.add(player);
                }
            }
            return unpaid;
        });
    }

    /** Whether this server is the first to ask for a party's global-commands, and so the one that runs them. */
    boolean claimPartyCommands(long party) throws SQLException {
        return change((connection, change) -> markPaid(connection, party, COMMANDS));
    }

    /** Keep a reward from {@link #claimParty} for players who have left meanwhile. */
    void keepPartyPrizes(long party, Map<UUID, String> players) throws SQLException {
        change((connection, change) -> {
            for (Map.Entry<UUID, String> player : players.entrySet()) {
                keep(connection, party, player);
                update(connection, "DELETE FROM " + prefix + "party_paid WHERE party = ? AND uuid = ?", party,
                        player.getKey().toString());
            }
            return null;
        });
    }

    private void keep(Connection connection, long party, Map.Entry<UUID, String> player) throws SQLException {
        insertPrize(connection, new Prize(Prize.Kind.PARTY, player.getKey(), player.getValue(), 0, 0, "",
                System.currentTimeMillis()), party);
    }

    // ---- looking for changes

    /** Report how many players are on this server. Does not count as a change. */
    void beat(String server, int online) throws SQLException {
        db.inTransaction(tx -> {
            long now = now(tx.connection());
            if (update(tx.connection(), "UPDATE " + prefix + "servers SET online = ?, beat = ? WHERE id = ?", online, now,
                    server) == 0) {
                update(tx.connection(), dialect.insertIgnore() + " INTO " + prefix
                        + "servers (id, online, beat) VALUES (?, ?, ?)", server, online, now);
            }
            return null;
        });
    }

    void leave(String server) throws SQLException {
        db.inTransaction(tx -> update(tx.connection(), "DELETE FROM " + prefix + "servers WHERE id = ?", server));
    }

    int online() throws SQLException {
        return db.inTransaction(tx -> online(tx.connection(), now(tx.connection())));
    }

    private int online(Connection connection, long now) throws SQLException {
        return (int) number(connection, "SELECT COALESCE(SUM(online), 0) FROM " + prefix + "servers WHERE beat > ?",
                now - SERVER_TIMEOUT_MILLIS);
    }

    /**
     * What changed since an earlier look, or everything when there was none.
     *
     * @param before what the last look returned, or null
     * @return null when nothing changed
     */
    Update poll(State before, long lastParty) throws SQLException {
        // one transaction, so that all of it is from the same moment
        return db.inTransaction(tx -> {
            Connection connection = tx.connection();
            State state = state(connection);
            if (before != null && before.change() == state.change()) {
                return null;
            }
            List<PlayerStats> players = new ArrayList<>();
            try (PreparedStatement sql = prepare(connection, "SELECT " + PLAYER_COLUMNS + " FROM " + prefix
                    + "players WHERE changed > ?", before == null ? -1L : before.change());
                 ResultSet row = sql.executeQuery()) {
                while (row.next()) {
                    players.add(player(row));
                }
            }
            Map<String, Waiting> votes = new HashMap<>();
            try (PreparedStatement sql = prepare(connection, "SELECT name_key, COUNT(*), MAX(received) FROM " + prefix
                    + "votes GROUP BY name_key");
                 ResultSet row = sql.executeQuery()) {
                while (row.next()) {
                    votes.put(row.getString(1), new Waiting(row.getInt(2), row.getLong(3)));
                }
            }
            List<PrizeOwner> prizes = new ArrayList<>();
            try (PreparedStatement sql = prepare(connection, "SELECT DISTINCT uuid, name_key FROM " + prefix + "prizes");
                 ResultSet row = sql.executeQuery()) {
                while (row.next()) {
                    prizes.add(new PrizeOwner(row.getString(1) == null ? null : UUID.fromString(row.getString(1)),
                            row.getString(2)));
                }
            }
            Map<Period, Finished> finished = new EnumMap<>(Period.class);
            for (Period period : Period.values()) {
                long was = before == null ? Period.UNSET : before.period(period);
                if (was != Period.UNSET && was != state.period(period)) {
                    finished.put(period, new Finished(was, results(connection, period, was)));
                }
            }
            List<Long> parties = new ArrayList<>();
            if (before != null) {
                try (PreparedStatement sql = prepare(connection, "SELECT id FROM " + prefix
                        + "parties WHERE id > ? ORDER BY id", lastParty);
                     ResultSet row = sql.executeQuery()) {
                    while (row.next()) {
                        parties.add(row.getLong(1));
                    }
                }
            }
            return new Update(state, now(connection), players, votes, prizes, finished, parties);
        });
    }

    long lastParty() throws SQLException {
        return db.inTransaction(tx -> number(tx.connection(), "SELECT COALESCE(MAX(id), 0) FROM " + prefix + "parties"));
    }

    private List<Leaderboards.Place> results(Connection connection, Period period, long key) throws SQLException {
        List<Leaderboards.Place> places = new ArrayList<>();
        try (PreparedStatement sql = prepare(connection, "SELECT name, votes FROM " + prefix
                + "results WHERE kind = ? AND period_key = ? ORDER BY place", period.id(), key);
             ResultSet row = sql.executeQuery()) {
            while (row.next()) {
                places.add(new Leaderboards.Place(row.getString(1), row.getInt(2)));
            }
        }
        return places;
    }

    // ---- moving a data.yml in

    /**
     * Add the contents of a data.yml: totals are added up, and the newer streak wins.
     *
     * @param fingerprint of the file, so that the same one is not added twice
     * @return false when this file is in the database already
     */
    boolean add(String fingerprint, Collection<PlayerStats> players, Collection<PendingVote> votes,
                Collection<Prize> prizes, Counting counting) throws SQLException {
        return change((connection, change) -> {
            if (update(connection, dialect.insertIgnore() + " INTO " + prefix + "imports (id, created) VALUES (?, ?)",
                    fingerprint, System.currentTimeMillis()) == 0) {
                return false;
            }
            closeFinished(connection, change, counting);
            State state = state(connection);
            for (PlayerStats added : players) {
                PlayerStats stats = player(connection, added.uuid(), added.name());
                boolean newer = added.lastVoteDay() > stats.lastVoteDay();
                boolean sameDay = added.lastVoteDay() == stats.lastVoteDay();
                stats.total(stats.total() + added.total());
                int best = Math.max(stats.bestStreak(), added.bestStreak());
                stats.streak(newer ? added.streak() : sameDay ? Math.max(stats.streak(), added.streak()) : stats.streak());
                stats.bestStreak(best);
                stats.lastVoteDay(Math.max(stats.lastVoteDay(), added.lastVoteDay()));
                stats.lastVote(Math.max(stats.lastVote(), added.lastVote()));
                added.sites().forEach(stats::votedOn);
                for (Period period : Period.values()) {
                    long open = state.period(period);
                    stats.votes(period, open, stats.votes(period, open) + added.votes(period, open));
                }
                save(connection, stats, change);
            }
            for (PendingVote vote : votes) {
                insertVote(connection, vote, null);
            }
            for (Prize prize : prizes) {
                insertPrize(connection, prize, 0);
            }
            return true;
        });
    }

    // ---- rows

    private static final String PLAYER_COLUMNS = "uuid, name, total, streak, best_streak, last_vote_day, last_vote,"
            + " sites, week_key, week_votes, month_key, month_votes";

    private PlayerStats player(Connection connection, UUID uuid, String name) throws SQLException {
        try (PreparedStatement sql = prepare(connection, "SELECT " + PLAYER_COLUMNS + " FROM " + prefix
                + "players WHERE uuid = ?", uuid.toString());
             ResultSet row = sql.executeQuery()) {
            PlayerStats stats = row.next() ? player(row) : new PlayerStats(uuid, name);
            stats.name(name);
            return stats;
        }
    }

    private static PlayerStats player(ResultSet row) throws SQLException {
        PlayerStats stats = new PlayerStats(UUID.fromString(row.getString(1)), row.getString(2));
        stats.total(row.getInt(3));
        stats.streak(row.getInt(4));
        stats.bestStreak(row.getInt(5));
        stats.lastVoteDay(row.getLong(6));
        stats.lastVote(row.getLong(7));
        for (String site : row.getString(8).split("\n")) {
            int split = site.lastIndexOf('=');
            if (split > 0) {
                stats.votedOn(site.substring(0, split), Long.parseLong(site.substring(split + 1)));
            }
        }
        stats.votes(Period.WEEK, row.getLong(9), row.getInt(10));
        stats.votes(Period.MONTH, row.getLong(11), row.getInt(12));
        return stats;
    }

    private void save(Connection connection, PlayerStats stats, long change) throws SQLException {
        StringJoiner sites = new StringJoiner("\n");
        stats.sites().forEach((site, when) -> sites.add(site + "=" + when));
        long week = stats.periodKey(Period.WEEK);
        long month = stats.periodKey(Period.MONTH);
        String uuid = stats.uuid().toString();
        if (number(connection, "SELECT COUNT(*) FROM " + prefix + "players WHERE uuid = ?", uuid) == 0) {
            update(connection, "INSERT INTO " + prefix + "players (uuid, name, total, streak, best_streak, last_vote_day,"
                    + " last_vote, sites, week_key, week_votes, month_key, month_votes, changed)"
                    + " VALUES (?, '', 0, 0, 0, 0, 0, '', 0, 0, 0, 0, 0)", uuid);
        }
        update(connection, "UPDATE " + prefix + "players SET name = ?, total = ?, streak = ?, best_streak = ?,"
                        + " last_vote_day = ?, last_vote = ?, sites = ?, week_key = ?, week_votes = ?, month_key = ?,"
                        + " month_votes = ?, changed = ? WHERE uuid = ?", cut(stats.name(), MAX_NAME), stats.total(),
                stats.streak(), stats.bestStreak(), stats.lastVoteDay(), stats.lastVote(), sites.toString(), week,
                stats.votes(Period.WEEK, week), month, stats.votes(Period.MONTH, month), change, uuid);
    }

    private State state(Connection connection) throws SQLException {
        Map<String, Long> rows = new HashMap<>();
        try (PreparedStatement sql = prepare(connection, "SELECT name, amount FROM " + prefix + "state");
             ResultSet row = sql.executeQuery()) {
            while (row.next()) {
                rows.put(row.getString(1), row.getLong(2));
            }
        }
        return new State(rows.get(CHANGE), Math.toIntExact(rows.get(PARTY_COUNT)), rows.get(PARTY_PENDING) != 0,
                rows.get(PARTY_STARTS_AT), rows.get(Period.WEEK.id()), rows.get(Period.MONTH.id()));
    }

    private void set(Connection connection, String name, long amount) throws SQLException {
        update(connection, "UPDATE " + prefix + "state SET amount = ? WHERE name = ?", amount, name);
    }

    // ---- plumbing

    private <T> T change(Change<T> work) throws SQLException {
        return db.inTransaction(tx -> {
            // first thing in the transaction: on MySQL the locking read also makes every later read current
            update(tx.connection(), "UPDATE " + prefix + "state SET amount = amount + 1 WHERE name = ?", CHANGE);
            return work.run(tx.connection(), number(tx.connection(), "SELECT amount FROM " + prefix
                    + "state WHERE name = ?", CHANGE));
        });
    }

    private long now(Connection connection) throws SQLException {
        return number(connection, "SELECT " + dialect.nowMillis());
    }

    private static long number(Connection connection, String query, Object... values) throws SQLException {
        try (PreparedStatement sql = prepare(connection, query, values); ResultSet row = sql.executeQuery()) {
            if (!row.next()) {
                throw new SQLException("No result for: " + query);
            }
            return row.getLong(1);
        }
    }

    private static int update(Connection connection, String statement, Object... values) throws SQLException {
        try (PreparedStatement sql = prepare(connection, statement, values)) {
            return sql.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection connection, String statement, Object... values)
            throws SQLException {
        PreparedStatement sql = connection.prepareStatement(statement);
        try {
            for (int i = 0; i < values.length; i++) {
                sql.setObject(i + 1, values[i]);
            }
            return sql;
        } catch (SQLException failed) {
            sql.close();
            throw failed;
        }
    }

    private static String marks(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    private static String key(String username) {
        return cut(username.toLowerCase(Locale.ROOT), MAX_NAME);
    }

    private static String cut(String text, int length) {
        return text.length() <= length ? text : text.substring(0, length);
    }
}
