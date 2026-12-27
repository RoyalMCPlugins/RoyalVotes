package com.mystipixel.royalvotes.hook;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RewardCoinsTest {

    private final UUID id = UUID.randomUUID();
    private boolean online = true;
    private final Player player = (Player) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{Player.class}, (proxy, method, args) -> switch (method.getName()) {
                case "isOnline" -> online;
                case "getUniqueId" -> id;
                default -> null;
            });
    private final List<String> reported = new ArrayList<>();
    private double balance = 100.1;
    private String profile;

    private RewardCoins coins(boolean econGuard) {
        return new RewardCoins(() -> econGuard, p -> balance, p -> profile,
                (p, action, amount, after, item, on) -> reported.add(action + " " + amount + " " + after + " " + item
                        + (on == null ? "" : " on " + on)), Logger.getAnonymousLogger());
    }

    @Test
    void reportsExactlyWhatTheRewardPaid() {
        coins(true).measure(player, "reward", "x", () -> balance = 100.3);
        assertEquals(List.of("reward 0.2 100.3 x"), reported);
    }

    @Test
    void theReportNamesTheProfileThatWasPaid() {
        profile = "solo";
        coins(true).measure(player, "reward", "x", () -> balance = 200.1);
        assertEquals(List.of("reward 100.0 200.1 x on solo"), reported);
    }

    @Test
    void aRewardThatChangesTheProfileIsNotReported() {
        profile = "solo";
        coins(true).measure(player, "reward", "x", () -> {
            profile = "other";
            balance = 900;
        });
        assertTrue(reported.isEmpty(), "the balance is another profile's");
    }

    @Test
    void aRewardWithoutCoinsIsNotReported() {
        coins(true).measure(player, "reward", "x", () -> { });
        coins(true).measure(player, "reward", "x", () -> balance -= 10);
        assertTrue(reported.isEmpty());
    }

    @Test
    void aRewardThatFailsHalfwayStillReportsWhatItPaid() {
        balance = 0;
        assertThrows(IllegalStateException.class, () -> coins(true).measure(player, "reward", null, () -> {
            balance = 5;
            throw new IllegalStateException("command failed");
        }));
        assertEquals(List.of("reward 5.0 5.0 null"), reported);
    }

    @Test
    void withoutEconGuardTheRewardRunsAndTheBalanceIsNeverRead() {
        List<String> ran = new ArrayList<>();
        new RewardCoins(() -> false, p -> {
            throw new AssertionError("read the balance");
        }, p -> profile, (p, action, amount, after, item, on) -> reported.add(action), Logger.getAnonymousLogger()).measure(player, "reward", null, () -> ran.add("x"));
        assertEquals(List.of("x"), ran);
        assertTrue(reported.isEmpty());
    }

    @Test
    void aMissingOrFailingEconomyDoesNotReachTheReward() {
        List<String> ran = new ArrayList<>();
        balance = Double.NaN;
        coins(true).measure(player, "reward", null, () -> ran.add("missing"));
        new RewardCoins(() -> true, p -> {
            throw new IllegalStateException("economy down");
        }, p -> profile, (p, action, amount, after, item, on) -> reported.add(action), Logger.getAnonymousLogger())
                .measure(player, "reward", null, () -> ran.add("failing"));
        assertEquals(List.of("missing", "failing"), ran);
        assertTrue(reported.isEmpty());
    }

    @Test
    void aPlayerTheRewardKickedIsNotReported() {
        coins(true).measure(player, "reward", null, () -> {
            balance = 900;
            online = false;
        });
        assertTrue(reported.isEmpty());
    }
}
