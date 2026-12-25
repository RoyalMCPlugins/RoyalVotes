package com.mystipixel.royalvotes.data;

/**
 * A vote that has been counted, with the totals as they stood right after it.
 *
 * @param newStreakDay whether it was the first vote of its day, the only one that moves the streak
 */
public record PaidVote(PendingVote vote, int total, int streak, int bestStreak, int previousStreak,
                       boolean newStreakDay) {
}
