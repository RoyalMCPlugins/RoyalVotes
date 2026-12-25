package com.mystipixel.royalvotes.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Collection;
import java.util.List;

/** A vote party starts: any countdown is over and the rewards follow right after. Fired on the main thread. */
public final class VotePartyEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final List<Player> players;

    public VotePartyEvent(Collection<? extends Player> players) {
        this.players = List.copyOf(players);
    }

    /** The players online here, who each get the party reward. */
    public List<Player> getPlayers() {
        return players;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
