package com.mystipixel.royalvotes.hook;

import com.mystipixel.royalcommon.hooks.EconGuardReporter;
import com.mystipixel.royalcommon.hooks.VaultEconomy;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.math.BigDecimal;
import java.util.function.BooleanSupplier;
import java.util.function.ToDoubleFunction;

/**
 * Tells EconGuard about the coins a reward paid. Rewards are console commands, so the amount is what the
 * player's Vault balance gained while they ran; a command that pays later, or in a currency Vault doesn't
 * show, is not seen. Without EconGuard or without Vault nothing is read or reported, and no failure here
 * reaches the reward. Main thread.
 */
public final class RewardCoins {

    static final String SOURCE = "votes";

    /** Where a gain goes; {@link EconGuardReporter} outside tests. */
    @FunctionalInterface
    interface Report {
        void gained(Player player, String action, double amount, double balanceAfter, String item, String note);
    }

    private final BooleanSupplier present;
    private final ToDoubleFunction<Player> balances;
    private final Report report;

    public RewardCoins(Plugin plugin) {
        EconGuardReporter guard = new EconGuardReporter(plugin.getLogger());
        VaultEconomy economy = new VaultEconomy(plugin);
        this.present = guard::isPresent;
        this.balances = player -> economy.isReady() ? economy.balance(player) : Double.NaN;
        this.report = (player, action, amount, after, item, note) -> guard.record(player.getUniqueId(),
                player.getName(), SOURCE, action, amount, true, after, null, null,
                EconGuardReporter.fit(item), EconGuardReporter.fit(note));
    }

    RewardCoins(BooleanSupplier present, ToDoubleFunction<Player> balances, Report report) {
        this.present = present;
        this.balances = balances;
        this.report = report;
    }

    /** Whether EconGuard is there to report to. */
    public boolean active() {
        return present.getAsBoolean();
    }

    /** The balance before a reward, for {@link #paid}; NaN when there is nothing to measure or report to. */
    public double before(Player player) {
        return active() ? balance(player) : Double.NaN;
    }

    /** Reports what the player gained since {@code before}. Does nothing when they gained no coins. */
    public void paid(Player player, double before, String action, String item, String note) {
        if (!Double.isFinite(before)) {
            return;
        }
        double after = balance(player);
        if (!Double.isFinite(after) || after <= before) {
            return;
        }
        // decimal arithmetic: 100.3 - 100.1 is 0.2 here, not 0.20000000000000284
        double amount = BigDecimal.valueOf(after).subtract(BigDecimal.valueOf(before)).doubleValue();
        report.gained(player, action, amount, after, item, note);
    }

    private double balance(Player player) {
        try {
            return balances.applyAsDouble(player);
        } catch (RuntimeException | LinkageError unreadable) {
            return Double.NaN;
        }
    }
}
