package com.mystipixel.royalvotes.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

/**
 * A player's streak moved: this was their first vote of the day. Fired on the main thread after the vote's
 * rewards, also when the streak started over at 1. Not fired while streaks are off in config.yml.
 */
public final class VoteStreakEvent extends PlayerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    private final int streak;
    private final int previousStreak;
    private final int bestStreak;

    public VoteStreakEvent(Player player, int streak, int previousStreak, int bestStreak) {
        super(player);
        this.streak = streak;
        this.previousStreak = previousStreak;
        this.bestStreak = bestStreak;
    }

    public int getStreak() {
        return streak;
    }

    /** The streak before this vote. Higher than {@link #getStreak()} when the player missed too many days. */
    public int getPreviousStreak() {
        return previousStreak;
    }

    public int getBestStreak() {
        return bestStreak;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
