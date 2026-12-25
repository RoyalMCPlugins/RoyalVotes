package com.mystipixel.royalvotes.site;

import com.mystipixel.royalvotes.data.PlayerStats;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoteSitesTest {

    private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
    private static final long HOUR = 3_600_000L;
    private final List<String> warnings = new ArrayList<>();
    private final PlayerStats stats = new PlayerStats(UUID.randomUUID(), "Steve");

    private VoteSites load(Map<?, ?>... entries) {
        return VoteSites.load(List.of(entries), ZONE, UnaryOperator.identity(), warnings::add);
    }

    @Test
    void aSiteWithoutAServiceHasNoTimer() {
        VoteSites sites = load(Map.of("name", "Old", "url", "https://example.com"), Map.of("name", "no url"));
        assertEquals(1, sites.all().size());
        assertFalse(sites.anyTracked());
        assertTrue(sites.ready(stats, 0).isEmpty());
        assertEquals(0, sites.nextWaitMillis(stats, 0));
    }

    @Test
    void theCooldownRunsFromTheLastVote() {
        VoteSites sites = load(Map.of("name", "A", "url", "https://a", "service", "A.com", "cooldown", "12h"),
                Map.of("name", "B", "url", "https://b", "service", "B.com"));
        long now = 1_000 * HOUR;
        assertEquals(2, sites.ready(null, now).size());
        stats.votedOn("a.com", now - 2 * HOUR);
        stats.votedOn("B.COM", now - 2 * HOUR);
        assertEquals(10 * HOUR, VoteSites.waitMillis(sites.find("a.com"), stats, now));
        assertEquals(22 * HOUR, VoteSites.waitMillis(sites.find("2"), stats, now));
        assertEquals(10 * HOUR, sites.nextWaitMillis(stats, now));
        assertEquals(List.of("A"), sites.ready(stats, now + 10 * HOUR).stream().map(VoteSite::name).toList());
        assertNull(sites.find("3"));
        assertNull(sites.find("C.com"));
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void aDailyResetIsInTheZoneOfTheSite() {
        VoteSites sites = load(Map.of("name", "A", "url", "https://a", "service", "A",
                "resets-at", "00:00 America/New_York"));
        ZoneId newYork = ZoneId.of("America/New_York");
        long voted = ZonedDateTime.of(2026, 12, 24, 23, 0, 0, 0, newYork).toInstant().toEpochMilli();
        assertEquals(voted + HOUR, sites.all().get(0).opensAfter(voted));
        // exactly at the reset counts for the new day
        assertEquals(voted + 25 * HOUR, sites.all().get(0).opensAfter(voted + HOUR));
    }

    @Test
    void valuesThatCannotBeReadAreReportedAndReplaced() {
        VoteSites sites = load(Map.of("name", "A", "url", "u", "service", "A", "cooldown", 24),
                Map.of("name", "B", "url", "u", "service", "B", "resets-at", "midnight"));
        assertEquals(2, warnings.size(), warnings.toString());
        assertEquals(24 * HOUR, sites.all().get(0).opensAfter(0));
        assertEquals(24 * HOUR, sites.all().get(1).opensAfter(0));
        assertFalse(sites.all().get(0).isWebLink());
    }
}
