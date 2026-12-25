package com.mystipixel.royalvotes.data;

import java.util.function.ToLongFunction;

/** A change to a player's numbers. It may run on another thread, and more than once. */
@FunctionalInterface
public interface StatsEdit {

    /** @param open the key of the week or month that is open */
    void apply(PlayerStats stats, ToLongFunction<Period> open);
}
