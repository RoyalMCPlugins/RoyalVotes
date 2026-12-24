package com.mystipixel.royalvotes.hook;

import com.mystipixel.royalcommon.hooks.EconGuardReporter;
import com.mystipixel.royalcommon.hooks.VaultEconomy;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.math.BigDecimal;
import java.util.function.BooleanSupplier;
import java.util.function.ToDoubleFunction;
import java.util.logging.Level;
import java.util.logging.Logger;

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
        void gained(Player player, String action, double amount, double balanceAfter, String item);
    }

    private final BooleanSupplier present;
    private final ToDoubleFunction<Player> balances;
    private final Report report;
    private final Logger logger;
    private boolean warned;

    public RewardCoins(Plugin plugin) {
        this.logger = plugin.getLogger();
        EconGuardReporter guard = new EconGuardReporter(logger);
        VaultEconomy economy = new VaultEconomy(plugin);
        this.present = guard::isPresent;
        this.balances = player -> economy.isReady() ? economy.balance(player) : Double.NaN;
        this.report = (player, action, amount, after, item) -> guard.record(player.getUniqueId(),
                player.getName(), SOURCE, action, amount, true, after, null, null,
                EconGuardReporter.fit(item), null);
    }

    RewardCoins(BooleanSupplier present, ToDoubleFunction<Player> balances, Report report, Logger logger) {
        this.present = present;
        this.balances = balances;
        this.report = report;
        this.logger = logger;
    }

    /** Whether EconGuard is there to report to. */
    public boolean active() {
        return present.getAsBoolean();
    }

    /**
     * Runs a reward and reports what the player gained from it, also when it throws. Not from inside a command:
     * the server holds commands dispatched there until that command ends, so they would run after this returns.
     */
    public void measure(Player player, String action, String item, Runnable reward) {
        double before = active() ? balance(player) : Double.NaN;
        try {
            reward.run();
        } finally {
            paid(player, before, action, item);
        }
    }

    private void paid(Player player, double before, String action, String item) {
        // a player the reward kicked may read as another balance
        if (!Double.isFinite(before) || !player.isOnline()) {
            return;
        }
        double after = balance(player);
        if (Double.isFinite(after) && after > before) {
            // decimal arithmetic: 100.3 - 100.1 is 0.2 here, not 0.20000000000000284
            double amount = BigDecimal.valueOf(after).subtract(BigDecimal.valueOf(before)).doubleValue();
            report.gained(player, action, amount, after, item);
        }
    }

    private double balance(Player player) {
        try {
            return balances.applyAsDouble(player);
        } catch (RuntimeException | LinkageError unreadable) {
            if (!warned) {
                warned = true;
                logger.log(Level.WARNING, "Could not read a Vault balance, so coins paid by rewards are not reported"
                        + " to EconGuard. The rewards themselves are not affected. Further failures are not logged.",
                        unreadable);
            }
            return Double.NaN;
        }
    }
}
