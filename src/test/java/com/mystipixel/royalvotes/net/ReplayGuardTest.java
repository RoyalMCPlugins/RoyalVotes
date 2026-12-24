package com.mystipixel.royalvotes.net;

import com.vexsoftware.votifier.model.Vote;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayGuardTest {

    private final AtomicLong now = new AtomicLong(1_000_000);

    @Test
    void repeatWithinTheWindowIsIgnored() {
        ReplayGuard guard = new ReplayGuard(10_000, 100, now::get);
        assertTrue(guard.firstSeen("a"));
        now.addAndGet(9_999);
        assertFalse(guard.firstSeen("a"));
        assertTrue(guard.firstSeen("b"));
    }

    @Test
    void repeatAfterTheWindowCountsAgain() {
        ReplayGuard guard = new ReplayGuard(10_000, 100, now::get);
        assertTrue(guard.firstSeen("a"));
        now.addAndGet(10_000);
        assertTrue(guard.firstSeen("a"));
        assertFalse(guard.firstSeen("a"));
    }

    @Test
    void memoryIsBounded() {
        ReplayGuard guard = new ReplayGuard(10_000, 3, now::get);
        for (int i = 0; i < 10; i++) {
            assertTrue(guard.firstSeen("vote-" + i));
        }
        assertEquals(3, guard.size());
        assertFalse(guard.firstSeen("vote-9"));
        assertTrue(guard.firstSeen("vote-0"), "the oldest entry should have been evicted");
    }

    @Test
    void expiredEntriesAreDropped() {
        ReplayGuard guard = new ReplayGuard(10_000, 100, now::get);
        for (int i = 0; i < 50; i++) {
            guard.firstSeen("vote-" + i);
        }
        now.addAndGet(20_000);
        guard.firstSeen("fresh");
        assertEquals(1, guard.size());
    }

    // 2026-12-01T00:00:00Z, so votes can carry believable timestamps
    private static final long NOW = 1_796_083_200_000L;
    private static final long HOUR = 3_600_000L;
    private static final long WINDOW = 48 * HOUR;

    private ReplayGuard guardAt(long cooldownMillis) {
        now.set(NOW);
        return new ReplayGuard(WINDOW, cooldownMillis, 100, now::get);
    }

    private static Vote vote(String timestamp) {
        return new Vote("Site", "Steve", "1.2.3.4", timestamp);
    }

    @Test
    void v2VotesWithoutATimestampAreNeverTreatedAsRepeats() {
        ReplayGuard guard = guardAt(12 * HOUR);
        for (String timestamp : new String[] {"", " ", "0"}) {
            assertEquals(ReplayGuard.Verdict.NEW, guard.check(vote(timestamp), false));
            assertEquals(ReplayGuard.Verdict.NEW, guard.check(vote(timestamp), false),
                    "timestamp '" + timestamp + "' was treated as a repeat");
        }
        Vote stamped = vote("100");
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(stamped, false));
        assertEquals(ReplayGuard.Verdict.REPEAT, guard.check(stamped, false));
    }

    @Test
    void v1VoteIsARepeatForAsLongAsItsTimestampIsAccepted() {
        ReplayGuard guard = guardAt(0);
        Vote captured = vote(String.valueOf((NOW - 47 * HOUR) / 1000));
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(captured, true));
        assertEquals(ReplayGuard.Verdict.REPEAT, guard.check(captured, true));
        // The window has passed since the timestamp, though not since arrival. The gap this closes:
        // the guard used to forget a vote and then accept the same packet again.
        now.addAndGet(2 * HOUR);
        assertEquals(ReplayGuard.Verdict.STALE, guard.check(captured, true));
        now.addAndGet(100 * HOUR);
        assertEquals(ReplayGuard.Verdict.STALE, guard.check(captured, true));
    }

    @Test
    void v1VoteOlderThanTheWindowIsRefusedEvenWhenNeverSeen() {
        // i.e. after the memory was lost, which a restart used to guarantee
        ReplayGuard guard = guardAt(0);
        assertEquals(ReplayGuard.Verdict.STALE, guard.check(vote(String.valueOf((NOW - 49 * HOUR) / 1000)), true));
        assertEquals(ReplayGuard.Verdict.STALE, guard.check(vote(String.valueOf(NOW - 49 * HOUR)), true));
        assertEquals(ReplayGuard.Verdict.STALE, guard.check(vote(String.valueOf((NOW + 49 * HOUR) / 1000)), true));
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(vote(String.valueOf((NOW - 47 * HOUR) / 1000)), true));
        // the same old timestamp over v2 is not a replay risk and still counts
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(vote(String.valueOf(NOW - 49 * HOUR)), false));
    }

    @Test
    void v1VoteWithAFutureTimestampStaysRememberedUntilThatTimestampExpires() {
        ReplayGuard guard = guardAt(0);
        Vote ahead = vote(String.valueOf((NOW + 40 * HOUR) / 1000));
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(ahead, true));
        now.addAndGet(60 * HOUR);     // past arrival + window, still inside timestamp + window
        assertEquals(ReplayGuard.Verdict.REPEAT, guard.check(ahead, true));
    }

    @Test
    void v1VotesWithoutAUsableTimestampAreLimitedByTheCooldown() {
        ReplayGuard guard = guardAt(12 * HOUR);
        for (String timestamp : new String[] {"", "0", "yesterday", "20261201120000", "12"}) {
            Vote first = new Vote("Site-" + timestamp, "Steve", "1.2.3.4", timestamp);
            assertEquals(ReplayGuard.Verdict.NEW, guard.check(first, true), timestamp);
            assertEquals(ReplayGuard.Verdict.TOO_SOON, guard.check(first, true), timestamp);
            // another player, or another site, is another vote
            assertEquals(ReplayGuard.Verdict.NEW,
                    guard.check(new Vote("Site-" + timestamp, "Alex", "1.2.3.4", timestamp), true));
        }
        now.addAndGet(12 * HOUR);
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(new Vote("Site-", "Steve", "1.2.3.4", ""), true));
    }

    @Test
    void withoutACooldownV1VotesWithNoTimestampAllCount() {
        ReplayGuard guard = guardAt(0);
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(vote(""), true));
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(vote(""), true));
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(vote("yesterday"), true));
        assertEquals(ReplayGuard.Verdict.REPEAT, guard.check(vote("yesterday"), true));
    }

    @Test
    void timestampsAreReadAsSecondsMillisOrIso() {
        assertEquals(NOW, ReplayGuard.sentAt(String.valueOf(NOW / 1000)).orElseThrow());
        assertEquals(NOW, ReplayGuard.sentAt(" " + NOW + " ").orElseThrow());
        assertEquals(NOW, ReplayGuard.sentAt("2026-12-01T00:00:00Z").orElseThrow());
        assertEquals(NOW, ReplayGuard.sentAt("2026-12-01T01:00:00+01:00").orElseThrow());
        for (String unusable : new String[] {null, "", "0", "12", "-5", "20261201120000", "yesterday",
                "999999999999999999999999", "2026-12-01"}) {
            assertTrue(ReplayGuard.sentAt(unusable).isEmpty(), String.valueOf(unusable));
        }
    }

    @Test
    void memorySurvivesARestart() {
        ReplayGuard before = guardAt(12 * HOUR);
        Vote stamped = vote(String.valueOf(NOW / 1000));
        Vote unstamped = new Vote("Other", "Steve", "1.2.3.4", "");
        assertEquals(ReplayGuard.Verdict.NEW, before.check(stamped, true));
        assertEquals(ReplayGuard.Verdict.NEW, before.check(unstamped, true));
        assertTrue(before.takeChanged());
        assertFalse(before.takeChanged());
        List<String> saved = before.snapshot();
        assertEquals(2, saved.size());
        assertTrue(saved.stream().allMatch(line -> line.matches("\\d+ [0-9a-f]{32}")), saved.toString());

        ReplayGuard after = new ReplayGuard(WINDOW, 12 * HOUR, 100, now::get);
        List<String> withJunk = new ArrayList<>(saved);
        withJunk.add("not a line");
        withJunk.add("5 " + "0".repeat(32));              // expired long ago
        withJunk.add((NOW + HOUR) + " ../../etc/passwd");
        after.restore(withJunk);
        assertEquals(2, after.size());
        assertEquals(ReplayGuard.Verdict.REPEAT, after.check(stamped, true));
        assertEquals(ReplayGuard.Verdict.TOO_SOON, after.check(unstamped, true));
    }

    @Test
    void changedSettingsApplyToLaterVotesOnly() {
        ReplayGuard guard = guardAt(12 * HOUR);
        Vote unstamped = vote("");
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(unstamped, true));
        guard.configure(WINDOW, HOUR);
        now.addAndGet(2 * HOUR);
        assertEquals(ReplayGuard.Verdict.TOO_SOON, guard.check(unstamped, true), "kept its 12 h expiry");
        now.addAndGet(10 * HOUR);
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(unstamped, true));
        now.addAndGet(HOUR);
        assertEquals(ReplayGuard.Verdict.NEW, guard.check(unstamped, true), "the new 1 h cooldown applies");
    }

    @Test
    void keyIgnoresUsernameCaseButNotTimestampOrService() {
        String key = ReplayGuard.key(new Vote("Site", "Steve", "1.2.3.4", "100"));
        assertEquals(key, ReplayGuard.key(new Vote("Site", "steve", "5.6.7.8", "100")));
        assertNotEquals(key, ReplayGuard.key(new Vote("Site", "Steve", "1.2.3.4", "101")));
        assertNotEquals(key, ReplayGuard.key(new Vote("Other", "Steve", "1.2.3.4", "100")));
    }
}
