package com.mystipixel.royalvotes.network;

import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalvotes.board.Leaderboards;
import com.mystipixel.royalvotes.data.PendingVote;
import com.mystipixel.royalvotes.data.Period;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.data.Prize;
import com.mystipixel.royalvotes.data.VoteRules;
import com.mysql.cj.jdbc.MysqlDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs on SQLite, and on MySQL when ROYALVOTES_TEST_MYSQL_URL names a database (user root, no password). */
class SqlStoreTest {

    private static final UUID STEVE = new UUID(0, 1);
    private static final UUID ALEX = new UUID(0, 2);
    private static final SqlStore.PartyRule NO_PARTY = new SqlStore.PartyRule(false, 50, false, 10);
    private static final long NOW = System.currentTimeMillis();

    @TempDir
    Path folder;

    private SqlStore first;
    private SqlStore second;

    @BeforeEach
    void open() throws Exception {
        String prefix = "t" + Long.toString(System.nanoTime(), 36);
        first = new SqlStore(Database.of(source()).tx(), prefix);
        second = new SqlStore(Database.of(source()).tx(), prefix);
        first.createTables();
        second.createTables();
        first.closeFinished(counting(Set.of()));
    }

    private DataSource source() {
        String url = System.getenv("ROYALVOTES_TEST_MYSQL_URL");
        if (url == null) {
            SQLiteDataSource sqlite = new SQLiteDataSource();
            sqlite.setUrl("jdbc:sqlite:" + folder.resolve("test.db"));
            return sqlite;
        }
        MysqlDataSource mysql = new MysqlDataSource();
        mysql.setUrl(url);
        mysql.setUser("root");
        return mysql;
    }

    private static SqlStore.Counting counting(Set<Integer> weekPlaces) {
        return new SqlStore.Counting(new VoteRules(ZoneOffset.UTC, 0), Map.of(Period.WEEK, weekPlaces), NOW - 1000,
                NOW);
    }

    private static PendingVote vote(String name, String service) {
        return new PendingVote(service, name, "1.2.3.4", NOW);
    }

    private SqlStore.Claim claim(SqlStore store, UUID uuid, String name) throws Exception {
        return store.claim(uuid, name, Set.of(name.toLowerCase()), counting(Set.of()));
    }

    @Test
    void aVoteIsCountedOnceAndSeenByTheOtherServer() throws Exception {
        SqlStore.State before = second.poll(null, 0).state();
        assertNull(second.poll(before, 0));
        assertEquals(SqlStore.Stored.YES, first.submit(vote("Steve", "Site.com"), 20, NO_PARTY));
        assertEquals(1, second.poll(before, 0).votes().get("steve").votes());

        SqlStore.Claim claim = claim(second, STEVE, "Steve");
        assertEquals(1, claim.votes().size());
        assertEquals(1, claim.votes().get(0).total());
        assertTrue(claim.votes().get(0).newStreakDay());
        assertTrue(claim(first, STEVE, "Steve").isEmpty());

        SqlStore.Update update = first.poll(before, 0);
        assertTrue(update.votes().isEmpty());
        PlayerStats stats = update.players().get(0);
        assertEquals(1, stats.total());
        assertEquals(1, stats.votes(Period.WEEK, update.state().week()));
        assertEquals(NOW, stats.lastVoteOn("site.com"));
    }

    @Test
    void aClaimThatIsPutBackIsPaidLaterWithTheSameNumbers() throws Exception {
        first.submit(vote("Steve", "A"), 20, NO_PARTY);
        SqlStore.Claim claim = claim(first, STEVE, "Steve");
        first.putBack(STEVE, claim.votes(), claim.prizes());
        first.submit(vote("Steve", "B"), 20, NO_PARTY);
        SqlStore.Claim again = claim(second, STEVE, "Steve");
        assertEquals(List.of(1, 2), again.votes().stream().map(paid -> paid.total()).toList());
        assertEquals(claim.votes().get(0), again.votes().get(0));
        assertEquals(2, again.stats().total());
    }

    @Test
    void aVoteThatIsSentTwiceCountsOnce() throws Exception {
        SqlStore.PartyRule rule = new SqlStore.PartyRule(true, 10, false, 10);
        first.submit(vote("Steve", "A"), 20, rule);
        assertEquals(1, claim(first, STEVE, "Steve").votes().size());
        assertEquals(SqlStore.Stored.YES, first.submit(vote("Steve", "A"), 20, rule));
        assertTrue(claim(first, STEVE, "Steve").isEmpty());
        assertEquals(1, first.poll(null, 0).state().partyCount());
    }

    @Test
    void aBedrockPlayerGetsVotesUnderThePlainNameUnlessAnotherPlayerHasIt() throws Exception {
        first.submit(vote("Alex", "A"), 20, NO_PARTY);
        second.seen("Alex");
        second.seen("Alex");
        SqlStore.Claim claim = first.claim(STEVE, ".Alex", Set.of(".alex", "alex"), counting(Set.of()));
        assertTrue(claim.isEmpty());
        assertEquals(Set.of("alex"), claim.taken());
        assertEquals(1, claim(first, ALEX, "Alex").votes().size());

        first.submit(vote("Bob", "A"), 20, NO_PARTY);
        first.seen(".Bob");
        assertEquals(1, first.claim(STEVE, ".Bob", Set.of(".bob", "bob"), counting(Set.of())).votes().size());
    }

    @Test
    void aPartyRewardIsKeptForWhoCannotTakeItNow() throws Exception {
        SqlStore.State before = first.poll(null, 0).state();
        first.requestParty(0);
        first.advanceParty(0, 0, 5);
        long party = first.poll(before, 0).parties().get(0);
        assertEquals(Set.of(STEVE), first.claimParty(party, Set.of(STEVE), Map.of(ALEX, "Alex")));
        first.keepPartyPrizes(party, Map.of(STEVE, "Steve"));
        assertEquals(1, claim(second, STEVE, "Steve").prizes().size());
        assertEquals(1, claim(second, ALEX, "Alex").prizes().size());
        assertTrue(claim(second, ALEX, "Alex").isEmpty());
    }

    @Test
    void theQueueHasALimitAndExpires() throws Exception {
        assertEquals(SqlStore.Stored.YES, first.submit(vote("Steve", "A"), 1, NO_PARTY));
        assertEquals(SqlStore.Stored.PLAYER_FULL, first.submit(vote("STEVE", "B"), 1, NO_PARTY));
        assertEquals(1, first.queued(List.of("steve")).size());
        first.expire(NOW + 1);
        assertEquals(0, first.queued(List.of("steve")).size());
        first.submit(new PendingVote("A", "Steve", "", NOW - 5000), 5, NO_PARTY);
        assertTrue(claim(first, STEVE, "Steve").isEmpty());
        first.submit(vote("Steve", "C"), 5, NO_PARTY);
        assertEquals(1, first.clearQueued(List.of("steve", "nobody")));
    }

    @Test
    void namesAndServicesOfAnyLengthAreStored() throws Exception {
        first.submit(new PendingVote("s".repeat(3000), "Steve", "a".repeat(3000), NOW), 5, NO_PARTY);
        assertEquals(1, claim(first, STEVE, "Steve").votes().size());
    }

    @Test
    void onePartyIsHeldForEverybodyExactlyOnce() throws Exception {
        SqlStore.PartyRule rule = new SqlStore.PartyRule(true, 2, true, 10);
        SqlStore.State before = first.poll(null, 0).state();
        first.submit(vote("Steve", "A"), 20, rule);
        second.submit(vote("Alex", "A"), 20, rule);
        first.advanceParty(2, 0, 2);
        assertTrue(first.poll(before, 0).state().partyPending());
        // enough players only when both servers are counted
        first.beat("one", 1);
        second.beat("two", 1);
        assertEquals(2, first.online());
        first.advanceParty(2, 0, 2);
        second.advanceParty(2, 0, 2);
        SqlStore.Update update = second.poll(before, 0);
        assertEquals(1, update.parties().size());
        assertFalse(update.state().partyPending());
        assertEquals(0, update.state().partyCount());

        long party = update.parties().get(0);
        assertEquals(Set.of(STEVE), first.claimParty(party, Set.of(STEVE), Map.of()));
        assertEquals(Set.of(), second.claimParty(party, Set.of(STEVE), Map.of()));
        assertEquals(List.of(), claim(first, STEVE, "Steve").prizes());
        SqlStore.Claim offline = claim(second, ALEX, "Alex");
        assertEquals(1, offline.prizes().size());
        assertEquals(Set.of(), first.claimParty(party, Set.of(ALEX), Map.of()));
        // put back, it can be had again, but still once
        second.putBack(ALEX, List.of(), offline.prizes());
        assertEquals(1, claim(first, ALEX, "Alex").prizes().size());
        assertEquals(0, claim(first, ALEX, "Alex").prizes().size());
        // the commands of a party are one server's, and don't touch what the players get
        assertTrue(second.claimPartyCommands(party));
        assertFalse(first.claimPartyCommands(party));
        assertFalse(second.claimPartyCommands(party));
        assertTrue(first.claimPartyCommands(party + 1));
    }

    @Test
    void aPartyCountsDownOnTheDatabaseClockAndKeepsVotesForTheNext() throws Exception {
        SqlStore.PartyRule rule = new SqlStore.PartyRule(true, 1, false, 10);
        SqlStore.State before = first.poll(null, 0).state();
        first.submit(vote("Steve", "A"), 20, rule);
        first.beat("one", 1);
        first.advanceParty(0, 60_000, 1);
        SqlStore.Update waiting = first.poll(before, 0);
        assertTrue(waiting.state().partyStartsAt() > waiting.databaseTime());
        first.submit(vote("Alex", "A"), 20, rule);
        first.submit(vote("Alex", "B"), 20, rule);
        first.advanceParty(0, 60_000, 1);
        assertEquals(2, first.poll(before, 0).state().partyCount());
        assertEquals(List.of(), first.poll(before, 0).parties());
        first.requestParty(0);
        assertEquals(waiting.state().partyStartsAt(), first.poll(before, 0).state().partyStartsAt());
    }

    @Test
    void aWeekIsClosedOnceAndPaysItsPlaces() throws Exception {
        for (int i = 0; i < 2; i++) {
            first.submit(vote("Steve", "A" + i), 20, NO_PARTY);
        }
        first.submit(vote("Alex", "A"), 20, NO_PARTY);
        claim(first, STEVE, "Steve");
        claim(first, ALEX, "Alex");
        SqlStore.State before = first.poll(null, 0).state();
        long nextWeek = NOW + 7 * 86_400_000L;
        SqlStore.Counting later = new SqlStore.Counting(new VoteRules(ZoneOffset.UTC, 0),
                Map.of(Period.WEEK, Set.of(1, 3)), 0, nextWeek);
        first.closeFinished(later);
        second.closeFinished(later);

        SqlStore.Update update = second.poll(before, 0);
        assertEquals(before.week() + 7, update.state().week());
        assertEquals(before.week(), update.finished().get(Period.WEEK).key());
        assertEquals(List.of(new Leaderboards.Place("Steve", 2), new Leaderboards.Place("Alex", 1)),
                update.finished().get(Period.WEEK).places());
        List<Prize> won = new ArrayList<>();
        first.claim(STEVE, "Renamed", Set.of("renamed"), later).prizes().forEach(claimed -> won.add(claimed.prize()));
        assertEquals(1, won.size());
        assertEquals(1, won.get(0).rank());
        assertEquals(2, won.get(0).votes());
        assertTrue(first.claim(ALEX, "Alex", Set.of("alex"), later).isEmpty());
        assertEquals(2, first.edit(STEVE, "Steve", later, (stats, open) -> { }).total());
        // set back, the same week does not pay again
        first.closeFinished(new SqlStore.Counting(later.rules(), later.rewardedPlaces(), 0, NOW - 30 * 86_400_000L));
        first.closeFinished(counting(Set.of(1)));
        first.closeFinished(later);
        assertTrue(first.claim(STEVE, "Steve", Set.of("steve"), later).isEmpty());
    }

    @Test
    void serversWorkingAtTheSameTimeLoseNothing() throws Exception {
        SqlStore.PartyRule rule = new SqlStore.PartyRule(true, 1000, true, 1000);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<Integer>> work = new ArrayList<>();
        for (SqlStore store : List.of(first, second)) {
            work.add(pool.submit(() -> {
                for (int i = 0; i < 40; i++) {
                    store.submit(vote("Steve", (store == first ? "A" : "B") + i), 1000, rule);
                }
                return 0;
            }));
            work.add(pool.submit(() -> {
                int claimed = 0;
                for (int i = 0; i < 25; i++) {
                    claimed += claim(store, STEVE, "Steve").votes().size();
                }
                return claimed;
            }));
        }
        int claimed = 0;
        for (Future<Integer> done : work) {
            claimed += done.get();
        }
        pool.shutdown();
        claimed += claim(first, STEVE, "Steve").votes().size();
        assertEquals(80, claimed);
        SqlStore.Update all = first.poll(null, 0);
        assertEquals(80, all.players().get(0).total());
        assertEquals(80, all.state().partyCount());
    }

    @Test
    void aDataFileIsAddedOnce() throws Exception {
        first.submit(vote("Steve", "A"), 20, NO_PARTY);
        claim(first, STEVE, "Steve");
        long today = NOW / 86_400_000L;
        PlayerStats old = new PlayerStats(STEVE, "Steve");
        old.total(10);
        old.streak(4);
        old.bestStreak(9);
        old.lastVoteDay(today - 1);
        PlayerStats alex = new PlayerStats(ALEX, "Alex");
        alex.total(3);
        Prize prize = new Prize(Prize.Kind.WEEK, ALEX, "Alex", 1, 3, "2026-12-14", NOW);
        assertTrue(first.add("abc", List.of(old, alex), List.of(vote("Alex", "B")), List.of(prize), counting(Set.of())));
        assertFalse(second.add("abc", List.of(old), List.of(), List.of(), counting(Set.of())));
        PlayerStats steve = first.edit(STEVE, "Steve", counting(Set.of()), (stats, open) -> { });
        assertEquals(11, steve.total());
        assertEquals(1, steve.streak());
        assertEquals(9, steve.bestStreak());
        SqlStore.Claim claim = claim(second, ALEX, "Alex");
        assertEquals(4, claim.votes().get(0).total());
        assertEquals(1, claim.prizes().size());
    }
}
