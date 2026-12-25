package com.mystipixel.royalvotes.data;

import java.util.Collections;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** One player's running totals. Mutable; owned by {@link VoteStore} and changed on the main thread only. */
public final class PlayerStats {

    /** {@link #lastVoteDay} before the first vote. */
    public static final long NEVER = Long.MIN_VALUE;

    // the service name comes from whoever sends the vote, so one player's list must not grow for ever
    static final int MAX_SITES = 50;

    private final UUID uuid;
    private String name;
    private int total;
    private int streak;
    private int bestStreak;
    private long lastVoteDay = NEVER;
    private long lastVote;
    // lowercase service name to the time of the last vote from it
    private final Map<String, Long> sites = new ConcurrentHashMap<>();
    private long week = Period.UNSET;
    private int weekVotes;
    private long month = Period.UNSET;
    private int monthVotes;

    public PlayerStats(UUID uuid, String name) {
        this.uuid = uuid;
        this.name = name;
    }

    public UUID uuid() {
        return uuid;
    }

    public String name() {
        return name;
    }

    public void name(String name) {
        this.name = name;
    }

    public int total() {
        return total;
    }

    public void total(int total) {
        this.total = total;
    }

    public int streak() {
        return streak;
    }

    public void streak(int streak) {
        this.streak = streak;
        this.bestStreak = Math.max(bestStreak, streak);
    }

    public int bestStreak() {
        return bestStreak;
    }

    public void bestStreak(int bestStreak) {
        this.bestStreak = bestStreak;
    }

    /** Epoch day (in the configured timezone) of the most recent vote, or {@link #NEVER}. */
    public long lastVoteDay() {
        return lastVoteDay;
    }

    public void lastVoteDay(long lastVoteDay) {
        this.lastVoteDay = lastVoteDay;
    }

    public long lastVote() {
        return lastVote;
    }

    public void lastVote(long lastVote) {
        this.lastVote = lastVote;
    }

    /** Votes in the period with this key; 0 when the last one counted was in another period. */
    public int votes(Period period, long key) {
        return switch (period) {
            case WEEK -> week == key ? weekVotes : 0;
            case MONTH -> month == key ? monthVotes : 0;
        };
    }

    public void votes(Period period, long key, int votes) {
        switch (period) {
            case WEEK -> {
                week = key;
                weekVotes = votes;
            }
            case MONTH -> {
                month = key;
                monthVotes = votes;
            }
        }
    }

    /** The period {@link #votes} was last counted in, or {@link Period#UNSET}. */
    public long periodKey(Period period) {
        return period == Period.WEEK ? week : month;
    }

    /** When this player last voted on a site, or null. */
    public Long lastVoteOn(String service) {
        return sites.get(service.toLowerCase(Locale.ROOT));
    }

    public void votedOn(String service, long when) {
        sites.merge(service.toLowerCase(Locale.ROOT), when, Math::max);
        if (sites.size() > MAX_SITES) {
            sites.entrySet().stream().min(Comparator.comparingLong(Map.Entry::getValue))
                    .ifPresent(oldest -> sites.remove(oldest.getKey()));
        }
    }

    /** Lowercase service name to the time of the last vote from it. */
    public Map<String, Long> sites() {
        return Collections.unmodifiableMap(sites);
    }
}
