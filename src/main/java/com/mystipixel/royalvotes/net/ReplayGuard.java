package com.mystipixel.royalvotes.net;

import com.vexsoftware.votifier.model.Vote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.LongSupplier;

/**
 * Remembers recent votes so the same one arriving twice counts once. v1 has no challenge, so anyone who
 * captured a v1 packet could otherwise send it again for another reward; v2 is already bound to the
 * connection's challenge, but a site resending a vote it thinks was lost is caught here too.
 *
 * <p>Remembering alone leaves two gaps for v1, which this closes. A packet older than the window was
 * forgotten and worked again, so a v1 vote whose own timestamp is outside the window is refused. And a
 * packet with no usable timestamp could not be told from a new vote at all, so those are limited to one
 * per site and player per cooldown. The memory can be saved and restored, so a restart does not clear it.
 *
 * <p>Bounded: entries leave when they expire, and past {@code maxEntries} the oldest go first.
 */
public final class ReplayGuard {

    public static final int DEFAULT_MAX_ENTRIES = 10_000;

    // a timestamp is only believed if it lands in this range; anything else is "no usable timestamp"
    private static final long PLAUSIBLE_FROM = Instant.parse("2005-01-01T00:00:00Z").toEpochMilli();
    private static final long PLAUSIBLE_UNTIL = Instant.parse("2100-01-01T00:00:00Z").toEpochMilli();

    /** What to do with a vote that has just arrived. */
    public enum Verdict {
        /** not seen before: count it */
        NEW,
        /** the same vote was already counted */
        REPEAT,
        /** v1 only: the vote's own timestamp is further from now than the window */
        STALE,
        /** v1 only: no usable timestamp, and this site already sent a vote for this player within the cooldown */
        TOO_SOON
    }

    private volatile long windowMillis;
    private volatile long cooldownMillis;
    private final int maxEntries;
    private final LongSupplier clock;
    // hashed key to the time it may be forgotten, oldest arrival first
    private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>();
    private boolean changed;

    public ReplayGuard(long windowMillis, int maxEntries) {
        this(windowMillis, 0, maxEntries);
    }

    /**
     * @param cooldownMillis for v1 votes with no usable timestamp: the time before the same site may
     *                       send another vote for the same player; 0 counts every such vote
     */
    public ReplayGuard(long windowMillis, long cooldownMillis, int maxEntries) {
        // wall clock: the window is compared with timestamps from vote sites and survives restarts
        this(windowMillis, cooldownMillis, maxEntries, System::currentTimeMillis);
    }

    ReplayGuard(long windowMillis, int maxEntries, LongSupplier clockMillis) {
        this(windowMillis, 0, maxEntries, clockMillis);
    }

    ReplayGuard(long windowMillis, long cooldownMillis, int maxEntries, LongSupplier clockMillis) {
        this.windowMillis = windowMillis;
        this.cooldownMillis = Math.max(0, cooldownMillis);
        this.maxEntries = Math.max(1, maxEntries);
        this.clock = clockMillis;
    }

    public long windowMillis() {
        return windowMillis;
    }

    public long cooldownMillis() {
        return cooldownMillis;
    }

    /** New settings for votes from now on; what is already remembered keeps the expiry it was given. */
    public void configure(long windowMillis, long cooldownMillis) {
        this.windowMillis = windowMillis;
        this.cooldownMillis = Math.max(0, cooldownMillis);
    }

    /** The identity of a vote: same site, same player, same timestamp is the same vote. */
    public static String key(Vote vote) {
        return String.valueOf(vote.getServiceName()) + '\n'
                + String.valueOf(vote.getUsername()).trim().toLowerCase(Locale.ROOT) + '\n'
                + vote.getTimeStamp();
    }

    /**
     * When the site says the vote was cast, in epoch milliseconds: epoch seconds, epoch milliseconds or
     * an ISO-8601 date-time. Empty for blank, "0" (which some sites send), or anything else.
     */
    static OptionalLong sentAt(String timestamp) {
        String text = timestamp == null ? "" : timestamp.trim();
        if (text.isEmpty()) {
            return OptionalLong.empty();
        }
        long millis;
        if (text.length() <= 15 && text.chars().allMatch(c -> c >= '0' && c <= '9')) {
            long number = Long.parseLong(text);
            millis = plausible(number) ? number : number * 1000;
        } else {
            try {
                millis = (text.endsWith("Z") ? Instant.parse(text) : OffsetDateTime.parse(text).toInstant())
                        .toEpochMilli();
            } catch (DateTimeException unknownFormat) {
                return OptionalLong.empty();
            }
        }
        return plausible(millis) ? OptionalLong.of(millis) : OptionalLong.empty();
    }

    private static boolean plausible(long millis) {
        return millis >= PLAUSIBLE_FROM && millis < PLAUSIBLE_UNTIL;
    }

    /**
     * Decide whether a vote counts, and remember it if it does.
     *
     * @param v1 whether it arrived over the v1 protocol, which is the one a captured packet replays on
     */
    public Verdict check(Vote vote, boolean v1) {
        String timestamp = vote.getTimeStamp() == null ? "" : vote.getTimeStamp().trim();
        long now = clock.getAsLong();
        long window = windowMillis;
        if (!v1) {
            // A v2 vote cannot be a captured packet; this only catches a site sending one vote twice. With
            // no timestamp (blank or "0") there is nothing to tell two real votes apart, so both count.
            if (timestamp.isEmpty() || timestamp.equals("0")) {
                return Verdict.NEW;
            }
            return remember(key(vote), now, now + window) ? Verdict.NEW : Verdict.REPEAT;
        }
        OptionalLong sent = sentAt(timestamp);
        if (sent.isPresent()) {
            if (Math.abs(now - sent.getAsLong()) > window) {
                return Verdict.STALE;
            }
            // kept until the timestamp itself is too old to be accepted again
            long forgetAt = Math.max(now, sent.getAsLong()) + window;
            return remember(key(vote), now, forgetAt) ? Verdict.NEW : Verdict.REPEAT;
        }
        long cooldown = cooldownMillis;
        if (cooldown > 0) {
            String key = "no-timestamp\n" + vote.getServiceName() + '\n'
                    + String.valueOf(vote.getUsername()).trim().toLowerCase(Locale.ROOT);
            return remember(key, now, now + cooldown) ? Verdict.NEW : Verdict.TOO_SOON;
        }
        if (timestamp.isEmpty() || timestamp.equals("0")) {
            return Verdict.NEW;
        }
        return remember(key(vote), now, now + window) ? Verdict.NEW : Verdict.REPEAT;
    }

    /** True the first time a key is seen within the window; false for a repeat. */
    public boolean firstSeen(String key) {
        long now = clock.getAsLong();
        return remember(key, now, now + windowMillis);
    }

    private synchronized boolean remember(String key, long now, long forgetAt) {
        seen.values().removeIf(expiry -> expiry <= now);
        String hashed = hash(key);
        if (seen.containsKey(hashed)) {
            return false;
        }
        seen.put(hashed, forgetAt);
        changed = true;
        if (seen.size() > maxEntries) {
            Iterator<String> eldest = seen.keySet().iterator();
            eldest.next();
            eldest.remove();
        }
        return true;
    }

    // Keys hold whatever a site sent as its name; a hash is safe to write to a file one per line.
    private static String hash(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required of every JVM", impossible);
        }
    }

    /** True once after anything new was remembered, so the caller knows a save is worth doing. */
    public synchronized boolean takeChanged() {
        boolean was = changed;
        changed = false;
        return was;
    }

    /** What is remembered, one {@code <forget-at-millis> <hash>} line per vote, for {@link #restore}. */
    public synchronized List<String> snapshot() {
        long now = clock.getAsLong();
        List<String> lines = new ArrayList<>(seen.size());
        for (Map.Entry<String, Long> entry : seen.entrySet()) {
            if (entry.getValue() > now) {
                lines.add(entry.getValue() + " " + entry.getKey());
            }
        }
        return lines;
    }

    /** Take back what {@link #snapshot} produced; expired and unreadable lines are skipped. */
    public synchronized void restore(List<String> lines) {
        long now = clock.getAsLong();
        for (String line : lines) {
            int space = line.indexOf(' ');
            if (space <= 0) {
                continue;
            }
            String hashed = line.substring(space + 1).trim();
            long forgetAt;
            try {
                forgetAt = Long.parseLong(line.substring(0, space));
            } catch (NumberFormatException unreadable) {
                continue;
            }
            if (forgetAt > now && hashed.matches("[0-9a-f]{32}") && seen.size() < maxEntries) {
                seen.putIfAbsent(hashed, forgetAt);
            }
        }
    }

    synchronized int size() {
        return seen.size();
    }
}
