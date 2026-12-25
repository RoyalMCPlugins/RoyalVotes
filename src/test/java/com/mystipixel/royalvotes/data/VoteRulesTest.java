package com.mystipixel.royalvotes.data;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoteRulesTest {

    private static final ZoneId ZONE = ZoneId.of("America/Chicago");
    private final VoteRules rules = new VoteRules(ZONE, 0);
    private final PlayerStats stats = new PlayerStats(UUID.randomUUID(), "Steve");

    private static long at(int month, int day, int hour) {
        return ZonedDateTime.of(2026, month, day, hour, 0, 0, 0, ZONE).toInstant().toEpochMilli();
    }

    private PaidVote vote(String service, long when, long week, long month) {
        return rules.apply(stats, new PendingVote(service, "Steve", "", when), week, month);
    }

    @Test
    void weeksStartOnMondayAndMonthsOnTheFirst() {
        long monday = Period.WEEK.keyOf(LocalDate.of(2026, 12, 21));
        assertEquals(monday, Period.WEEK.keyOf(LocalDate.of(2026, 12, 27)));
        assertEquals(1, Period.WEEK.steps(monday, Period.WEEK.keyOf(LocalDate.of(2026, 12, 28))));
        assertEquals("2026-12-21", Period.WEEK.label(monday));
        long december = Period.MONTH.keyOf(LocalDate.of(2026, 12, 31));
        assertEquals(1, Period.MONTH.steps(december, Period.MONTH.keyOf(LocalDate.of(2027, 1, 1))));
        assertEquals("2026-12", Period.MONTH.label(december));
        assertEquals("2027-01", Period.MONTH.label(december + 1));
    }

    @Test
    void aVoteMovesTotalsStreakSitesAndTheOpenPeriods() {
        PaidVote first = vote("A.com", at(12, 21, 10), 1, 1);
        assertTrue(first.newStreakDay());
        PaidVote sameDay = vote("B.com", at(12, 21, 12), 1, 1);
        assertFalse(sameDay.newStreakDay());
        PaidVote nextDay = vote("a.COM", at(12, 22, 1), 1, 1);
        assertEquals(3, nextDay.total());
        assertEquals(2, nextDay.streak());
        assertEquals(1, nextDay.previousStreak());
        assertEquals(3, stats.votes(Period.WEEK, 1));
        assertEquals(at(12, 22, 1), stats.lastVoteOn("A.COM"));
        assertNull(stats.lastVoteOn("c.com"));
    }

    @Test
    void aNewPeriodStartsFromZero() {
        vote("A.com", at(12, 21, 10), 1, 1);
        vote("A.com", at(12, 28, 10), 2, 1);
        assertEquals(1, stats.votes(Period.WEEK, 2));
        assertEquals(0, stats.votes(Period.WEEK, 1));
        assertEquals(2, stats.votes(Period.MONTH, 1));
    }

    @Test
    void theListOfSitesDoesNotGrowForEver() {
        for (int i = 0; i < 200; i++) {
            stats.votedOn("site" + i, i);
        }
        assertEquals(PlayerStats.MAX_SITES, stats.sites().size());
        assertEquals(199L, stats.lastVoteOn("site199"));
        assertNull(stats.lastVoteOn("site0"));
    }
}
