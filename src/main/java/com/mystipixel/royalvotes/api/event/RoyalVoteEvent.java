package com.mystipixel.royalvotes.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

import java.time.Instant;

/**
 * A vote is about to be rewarded. Fired on the main thread, with the player online, after the vote was added to
 * their total and streak and before any reward is given. A vote for an offline player fires it when they join.
 *
 * <p>Cancelling it withholds the rewards RoyalVotes would give for this vote: the vote reward, bonuses, streak
 * rewards and milestones. The vote stays counted, and other plugins still get the {@code VotifierEvent}.
 */
public final class RoyalVoteEvent extends PlayerEvent implements Cancellable {

    /** The most {@link #setRewardMultiplier} accepts. */
    public static final int MAX_REWARD_MULTIPLIER = 100;

    private static final HandlerList HANDLERS = new HandlerList();

    private final String service;
    private final int total;
    private final int streak;
    private final boolean queued;
    private final Instant receivedAt;
    private int rewardMultiplier = 1;
    private boolean cancelled;

    public RoyalVoteEvent(Player player, String service, int total, int streak, boolean queued, Instant receivedAt) {
        super(player);
        this.service = service;
        this.total = total;
        this.streak = streak;
        this.queued = queued;
        this.receivedAt = receivedAt;
    }

    /** The vote site's name, as it sends it. */
    public String getService() {
        return service;
    }

    /** All votes of the player, this one included. */
    public int getTotal() {
        return total;
    }

    /** Days in a row with a vote, this one included. */
    public int getStreak() {
        return streak;
    }

    /** Whether the vote waited for the player to join. */
    public boolean wasQueued() {
        return queued;
    }

    /** When the vote arrived, which for a queued vote can be days ago. */
    public Instant getReceivedAt() {
        return receivedAt;
    }

    /** How many times the vote reward is given and the bonuses are rolled, normally once. */
    public int getRewardMultiplier() {
        return rewardMultiplier;
    }

    /**
     * Give the vote reward and roll the bonuses this many times. Streak rewards and milestones are always given
     * once. Multiply {@link #getRewardMultiplier()} rather than setting a fixed number, so that two plugins add up.
     *
     * @param times 0 to {@value #MAX_REWARD_MULTIPLIER}; anything outside is moved to the nearest end
     */
    public void setRewardMultiplier(int times) {
        this.rewardMultiplier = Math.min(Math.max(times, 0), MAX_REWARD_MULTIPLIER);
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
