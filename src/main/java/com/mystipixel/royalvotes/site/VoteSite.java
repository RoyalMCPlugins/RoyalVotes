package com.mystipixel.royalvotes.site;

import org.bukkit.Material;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * One entry of links.sites.
 *
 * @param service        the name the site sends with its votes, or null when the entry has none: then nothing
 *                       tells when the player voted there, and the site counts as neither ready nor waiting
 * @param cooldownMillis how long after a vote the site takes the next one; unused when it resets daily
 * @param resetsAt       the time of day at which the site opens for everybody again, or null
 * @param icon           the item in the vote menu, or null for the usual one
 * @param slot           the slot in the vote menu, or -1 for the next free one
 */
public record VoteSite(String name, String url, String service, long cooldownMillis, LocalTime resetsAt,
                       ZoneId resetZone, Material icon, int slot) {

    public boolean tracked() {
        return service != null;
    }

    /** Whether the url can be clicked: a config typo must not turn into some other click action. */
    public boolean isWebLink() {
        return url.startsWith("https://") || url.startsWith("http://");
    }

    /** When the site takes a vote again after one at {@code lastVote}, in epoch millis. */
    public long opensAfter(long lastVote) {
        if (resetsAt == null) {
            return lastVote + cooldownMillis;
        }
        ZonedDateTime voted = Instant.ofEpochMilli(lastVote).atZone(resetZone);
        ZonedDateTime reset = voted.with(resetsAt);
        return (reset.isAfter(voted) ? reset : voted.plusDays(1).with(resetsAt)).toInstant().toEpochMilli();
    }
}
