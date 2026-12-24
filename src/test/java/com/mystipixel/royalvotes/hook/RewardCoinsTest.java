package com.mystipixel.royalvotes.hook;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RewardCoinsTest {

    private final Player player = (Player) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{Player.class}, (proxy, method, args) -> null);
    private final List<String> reported = new ArrayList<>();
    private double balance;

    private RewardCoins coins(boolean econGuard) {
        return new RewardCoins(() -> econGuard, p -> balance,
                (p, action, amount, after, item, note) -> reported.add(action + " " + amount + " " + after + " " + item));
    }

    private void reward(RewardCoins coins, double from, double to) {
        balance = from;
        double before = coins.before(player);
        balance = to;
        coins.paid(player, before, "reward", "x", null);
    }

    @Test
    void reportsExactlyWhatTheRewardPaid() {
        reward(coins(true), 100.1, 100.3);
        assertEquals(List.of("reward 0.2 100.3 x"), reported);
    }

    @Test
    void aRewardWithoutCoinsIsNotReported() {
        reward(coins(true), 50, 50);
        reward(coins(true), 50, 40);
        assertTrue(reported.isEmpty());
    }

    @Test
    void withoutEconGuardTheBalanceIsNeverRead() {
        RewardCoins coins = new RewardCoins(() -> false, p -> {
            throw new AssertionError("read the balance");
        }, (p, action, amount, after, item, note) -> reported.add(action));
        coins.paid(player, coins.before(player), "reward", null, null);
        assertFalse(coins.active());
        assertTrue(reported.isEmpty());
    }

    @Test
    void withoutAnEconomyNothingIsReported() {
        reward(coins(true), Double.NaN, 100);
        reward(coins(true), 100, Double.NaN);
        assertTrue(reported.isEmpty());
    }

    @Test
    void anEconomyThatFailsDoesNotReachTheReward() {
        RewardCoins coins = new RewardCoins(() -> true, p -> {
            throw new IllegalStateException("economy down");
        }, (p, action, amount, after, item, note) -> reported.add(action));
        coins.paid(player, coins.before(player), "reward", null, null);
        coins.paid(player, 10, "reward", null, null);
        assertTrue(reported.isEmpty());
    }
}
