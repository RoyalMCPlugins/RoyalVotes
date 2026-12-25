package com.mystipixel.royalvotes.data;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** How a vote changes a player's numbers. No Bukkit and no clock, so every storage counts the same way. */
public record VoteRules(ZoneId zone, int graceDays) {

    public LocalDate dayOf(long millis) {
        return Instant.ofEpochMilli(millis).atZone(zone).toLocalDate();
    }

    /**
     * Count one vote. The streak goes by the day the vote was cast. The leaderboards go by the period that is
     * open now: a vote collected after its own week was closed would otherwise count nowhere.
     */
    public PaidVote apply(PlayerStats stats, PendingVote vote, long week, long month) {
        long voteDay = dayOf(vote.receivedAt()).toEpochDay();
        int previousStreak = stats.streak();
        boolean newStreakDay = stats.lastVoteDay() == PlayerStats.NEVER || voteDay > stats.lastVoteDay();
        stats.total(stats.total() + 1);
        stats.streak(Streaks.next(previousStreak, stats.lastVoteDay(), voteDay, graceDays));
        stats.lastVoteDay(Math.max(stats.lastVoteDay(), voteDay));
        stats.lastVote(Math.max(stats.lastVote(), vote.receivedAt()));
        stats.votedOn(vote.service(), vote.receivedAt());
        stats.votes(Period.WEEK, week, stats.votes(Period.WEEK, week) + 1);
        stats.votes(Period.MONTH, month, stats.votes(Period.MONTH, month) + 1);
        return new PaidVote(vote, stats.total(), stats.streak(), stats.bestStreak(), previousStreak, newStreakDay);
    }
}
