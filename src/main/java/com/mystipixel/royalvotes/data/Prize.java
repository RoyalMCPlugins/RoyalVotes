package com.mystipixel.royalvotes.data;

import java.util.UUID;

/**
 * A reward somebody earned that waits until they are online. It names the reward and not its commands, so
 * what is paid is what config.yml says at that moment.
 *
 * @param uuid     null when only the name is known, as for a vote party voter who has never joined
 * @param rank     place on the leaderboard, 0 for a vote party
 * @param votes    votes in that period, 0 for a vote party
 * @param period   {@link Period#label} of the leaderboard, empty for a vote party
 */
public record Prize(Kind kind, UUID uuid, String username, int rank, int votes, String period, long createdAt) {

    public enum Kind { WEEK, MONTH, PARTY }

    public static Kind kindOf(Period period) {
        return period == Period.WEEK ? Kind.WEEK : Kind.MONTH;
    }
}
