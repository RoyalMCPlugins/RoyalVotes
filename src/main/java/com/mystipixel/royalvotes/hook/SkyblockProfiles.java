package com.mystipixel.royalvotes.hook;

import com.mystipixel.royalcommon.profile.ProfileAnswer;
import com.mystipixel.royalcommon.profile.ProfileScope;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Whether a player's RoyalSkyblock profile can take a reward right now. Votes, streaks and totals belong to the
 * person, but what a reward gives lands in the profile that is loaded: without one it would be lost. On a server
 * without RoyalSkyblock the answer is always {@link Payout#NOW}. Main thread.
 */
public final class SkyblockProfiles {

    /** The name to put in a gamemode's {@code blocked-features}. */
    public static final String FEATURE = "votes";

    public enum Payout {
        NOW,
        /** no profile is loaded, or RoyalSkyblock is not running */
        LATER,
        /** the profile's gamemode does not allow vote rewards */
        BLOCKED
    }

    private static final UUID NOBODY = new UUID(0, 0);

    private final ProfileScope scope;
    // online players with something waiting that their profile could not take
    private final Set<UUID> held = new HashSet<>();
    private final Set<UUID> told = new HashSet<>();

    public SkyblockProfiles(ProfileScope scope) {
        this.scope = scope;
    }

    public Payout payout(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return switch (answer.mode()) {
            case PER_PLAYER -> Payout.NOW;
            case NOT_NOW -> Payout.LATER;
            case PER_PROFILE -> scope.skyblock().featureBlocked(player, FEATURE) ? Payout.BLOCKED : Payout.NOW;
        };
    }

    /** The profile the player is on, or null while none is loaded and on a server without RoyalSkyblock. */
    public String profile(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return answer.mode() == ProfileAnswer.Mode.PER_PROFILE ? answer.key().scope() : null;
    }

    /** Whether RoyalSkyblock is on this server, or is missing from one that used it. */
    public boolean inUse() {
        return !scope.isPerPlayer();
    }

    /** Why nobody can be paid until staff act, or null. */
    public ProfileAnswer.Reason closed() {
        // with RoyalSkyblock running, somebody who is not here is only "loading"
        ProfileAnswer.Reason reason = scope.now(NOBODY).reason();
        return reason == null || reason.passing() ? null : reason;
    }

    /** Something waits for this online player until their profile can take it. */
    public void hold(UUID player) {
        held.add(player);
    }

    public boolean isHeld(UUID player) {
        return held.contains(player);
    }

    public List<UUID> held() {
        return List.copyOf(held);
    }

    /** Stop holding. Returns whether something was held for them. */
    public boolean release(UUID player) {
        told.remove(player);
        return held.remove(player);
    }

    /** True the first time only, until {@link #release}. */
    public boolean firstTimeBlocked(UUID player) {
        return told.add(player);
    }

    /** Staff say RoyalSkyblock was removed for good. False when it is still installed. */
    public boolean confirmRemoval(String by) throws IOException {
        return scope.confirmRemoval(by);
    }
}
