package com.mystipixel.royalvotes.util;

import org.bukkit.Bukkit;

import java.util.logging.Level;

/** Commands from config.yml. */
public final class ConsoleCommands {

    private ConsoleCommands() {
    }

    /**
     * Run one from the console, with or without its slash. Bukkit throws when the plugin behind a command fails;
     * that is logged here, so it cannot stop the rewards that come after it.
     */
    public static void run(String command) {
        String line = command.startsWith("/") ? command.substring(1) : command;
        if (line.isBlank()) {
            return;
        }
        try {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), line);
        } catch (RuntimeException failed) {
            Bukkit.getLogger().log(Level.SEVERE, "[RoyalVotes] The command '" + line + "' from config.yml failed",
                    failed);
        }
    }
}
