package com.mystipixel.royalvotes.command;

import com.mystipixel.royalcommon.config.Durations;
import com.mystipixel.royalvotes.RoyalVotesPlugin;
import com.mystipixel.royalvotes.VoteService;
import com.mystipixel.royalvotes.data.PendingVote;
import com.mystipixel.royalvotes.data.Period;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.util.Text;
import com.vexsoftware.votifier.model.Vote;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToLongFunction;
import java.util.logging.Level;

public final class RoyalVotesCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = List.of("reload", "status", "fakevote", "stats", "party",
            "set", "add", "remove", "queue", "key", "token", "test", "import",
            "skyblock-removed");
    private static final List<String> EDITS = List.of("set", "add", "remove");
    private static final List<String> TAKE_PLAYER = List.of("fakevote", "stats", "queue", "set", "add", "remove");
    private static final List<String> FIELDS = List.of("total", "streak", "best-streak", "week", "month");
    private static final int MAX_AMOUNT = 1_000_000_000;

    private final RoyalVotesPlugin plugin;

    public RoyalVotesCommand(RoyalVotesPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "reload" -> {
                Optional<String> broken = plugin.reload();
                say(sender, broken.isPresent()
                        ? plugin.message("admin.reload-failed", "error", broken.get())
                        : plugin.message("admin.reloaded", "listener", plugin.listenerSummary()));
            }
            case "status" -> {
                say(sender, plugin.message("admin.status.header", "version", plugin.getPluginMeta().getVersion()));
                say(sender, plugin.message("admin.status.listener", "listener", plugin.listenerSummary()));
                say(sender, plugin.message("admin.status.libreforge", "libreforge", plugin.libreforgeSummary()));
                String party = plugin.votes().partyEnabled()
                        ? plugin.message("admin.status.party-progress",
                                "current", String.valueOf(plugin.store().partyCount()),
                                "required", String.valueOf(plugin.votes().partyRequired()))
                        : plugin.message("admin.status.party-off");
                say(sender, plugin.message("admin.status.party", "party", party));
                say(sender, plugin.message("admin.status.storage", "storage", plugin.storageSummary()));
                String skyblock = plugin.skyblockSummary();
                if (skyblock != null) {
                    say(sender, plugin.message("admin.status.skyblock", "skyblock", skyblock));
                }
            }
            case "fakevote" -> {
                if (args.length < 2) {
                    say(sender, plugin.message("admin.fakevote.usage", "label", label));
                    return true;
                }
                // same path as a real vote: exercises the queue, rewards and VotifierEvent (battlepass tasks)
                String service = args.length > 2 ? args[2] : "fakevote";
                VoteService.Received result = plugin.votes().receiveFromCommand(new Vote(service, args[1], "127.0.0.1",
                        String.valueOf(System.currentTimeMillis() / 1000)));
                say(sender, switch (result) {
                    case DELIVERED -> plugin.message("admin.fakevote.sent", "player", args[1], "service", service);
                    case SHARED -> plugin.message("admin.fakevote.sent-shared", "player", args[1], "service", service);
                    case QUEUED -> plugin.message("admin.fakevote.sent-queued", "player", args[1], "service", service);
                    case HELD -> plugin.message("admin.fakevote.sent-held", "player", args[1], "service", service);
                    case QUEUE_FULL -> plugin.message("admin.fakevote.queue-full", "player", args[1],
                            "service", service, "max", String.valueOf(plugin.votes().maxQueued()));
                    case INVALID_USERNAME -> plugin.message("admin.fakevote.invalid-username", "player", args[1]);
                });
            }
            case "stats" -> {
                if (args.length < 2) {
                    say(sender, plugin.message("admin.stats.usage", "label", label));
                    return true;
                }
                PlayerStats stats = plugin.store().findByName(args[1]);
                int queued = plugin.votes().queuedCount(args[1]);
                if (stats == null) {
                    say(sender, plugin.message("admin.stats.none", "player", args[1], "queued", String.valueOf(queued)));
                    return true;
                }
                say(sender, plugin.message("admin.stats.line", "player", stats.name(),
                        "total", String.valueOf(stats.total()),
                        "streak", String.valueOf(plugin.votes().liveStreak(stats)),
                        "best", String.valueOf(stats.bestStreak()), "queued", String.valueOf(queued)));
            }
            case "party" -> {
                if (args.length >= 2 && args[1].equalsIgnoreCase("start")) {
                    plugin.votes().startPartyFromCommand();
                    say(sender, plugin.message("admin.party.started"));
                } else if (args.length >= 3 && args[1].equalsIgnoreCase("set")) {
                    try {
                        int count = Math.max(0, Integer.parseInt(args[2]));
                        plugin.votes().setPartyCount(count);
                        say(sender, plugin.message("admin.party.set", "count", String.valueOf(count)));
                    } catch (NumberFormatException notNumber) {
                        say(sender, plugin.message("admin.party.not-a-number", "value", args[2]));
                    }
                } else {
                    say(sender, plugin.message("admin.party.usage", "label", label));
                }
            }
            case "set", "add", "remove" -> edit(sender, label, sub, args);
            case "queue" -> queue(sender, label, args);
            case "key" -> {
                String key = plugin.publicKeyText();
                if (key == null) {
                    say(sender, plugin.message("admin.key.off"));
                } else {
                    copyable(sender, plugin.message("admin.key.line", "key", key), key);
                }
            }
            case "token" -> {
                if (plugin.tokens().isEmpty()) {
                    say(sender, plugin.message("admin.token.none"));
                }
                new TreeMap<>(plugin.tokens()).forEach((service, token) -> copyable(sender,
                        plugin.message("admin.token.line", "service", service, "token", token), token));
            }
            case "test" -> {
                say(sender, plugin.message("admin.test.started"));
                plugin.testListener(results -> {
                    if (results.isEmpty()) {
                        say(sender, plugin.message("admin.test.off", "listener", plugin.listenerSummary()));
                    }
                    results.forEach((protocol, problem) -> say(sender, problem == null
                            ? plugin.message("admin.test.ok", "protocol", protocol)
                            : plugin.message("admin.test.failed", "protocol", protocol, "error", problem)));
                });
            }
            case "import" -> plugin.importData(result -> say(sender, switch (result) {
                case DONE -> plugin.message("admin.import.done");
                case ALREADY_IMPORTED -> plugin.message("admin.import.already");
                case NO_FILE -> plugin.message("admin.import.no-file");
                case UNREADABLE -> plugin.message("admin.import.unreadable");
                case FAILED -> plugin.message("admin.database-failed");
            }), () -> say(sender, plugin.message("admin.import.not-shared")));
            case "skyblock-removed" -> skyblockRemoved(sender, label, args);
            default -> say(sender, plugin.message("admin.usage", "label", label));
        }
        return true;
    }

    private void skyblockRemoved(CommandSender sender, String label, String[] args) {
        if (args.length < 2 || !args[1].equalsIgnoreCase("confirm")) {
            say(sender, plugin.message("admin.skyblock-removed.ask", "label", label));
            return;
        }
        try {
            say(sender, plugin.profiles().confirmRemoval(sender.getName())
                    ? plugin.message("admin.skyblock-removed.done")
                    : plugin.message("admin.skyblock-removed.still-there"));
        } catch (IOException failed) {
            plugin.getLogger().log(Level.SEVERE, "Could not write down that RoyalSkyblock was removed", failed);
            say(sender, plugin.message("admin.skyblock-removed.failed"));
        }
    }

    /** {@code /rv set|add|remove <player> <field> <number>}. */
    private void edit(CommandSender sender, String label, String action, String[] args) {
        String field = args.length < 4 ? "" : args[2].toLowerCase(Locale.ROOT);
        if (!FIELDS.contains(field)) {
            say(sender, plugin.message("admin.edit.usage", "label", label));
            return;
        }
        int amount;
        try {
            amount = Integer.parseInt(args[3]);
        } catch (NumberFormatException notNumber) {
            amount = -1;
        }
        if (amount < 0 || amount > MAX_AMOUNT) {
            say(sender, plugin.message("admin.edit.not-a-number", "value", args[3]));
            return;
        }
        Map.Entry<UUID, String> player = playerToEdit(args[1]);
        if (player == null) {
            say(sender, plugin.message("admin.edit.unknown-player", "player", args[1]));
            return;
        }
        int number = amount;
        AtomicInteger before = new AtomicInteger();
        AtomicInteger after = new AtomicInteger();
        plugin.votes().edit(player.getKey(), player.getValue(), (stats, open) -> {
            before.set(read(stats, field, open));
            long wanted = switch (action) {
                case "add" -> (long) before.get() + number;
                case "remove" -> (long) before.get() - number;
                default -> number;
            };
            int value = (int) Math.min(Math.max(wanted, 0), MAX_AMOUNT);
            write(stats, field, value, open);
            after.set(read(stats, field, open));
        }, stats -> say(sender, stats == null ? plugin.message("admin.database-failed")
                : plugin.message("admin.edit.done", "player", stats.name(), "what", field,
                        "before", String.valueOf(before.get()), "after", String.valueOf(after.get()))));
    }

    // somebody who has never voted can still be given votes, as long as the server has seen them
    private Map.Entry<UUID, String> playerToEdit(String name) {
        // who has the name now goes first: the totals of somebody who gave it up may still be listed under it
        OfflinePlayer player = Bukkit.getPlayerExact(name);
        if (player == null) {
            player = Bukkit.getOfflinePlayerIfCached(name);
        }
        if (player != null && player.getName() != null && (player.isOnline() || player.hasPlayedBefore())) {
            return Map.entry(player.getUniqueId(), player.getName());
        }
        PlayerStats voted = plugin.store().findByName(name);
        return voted == null ? null : Map.entry(voted.uuid(), voted.name());
    }

    private int read(PlayerStats stats, String field, ToLongFunction<Period> open) {
        return switch (field) {
            case "total" -> stats.total();
            case "streak" -> plugin.votes().liveStreak(stats);
            case "best-streak" -> stats.bestStreak();
            case "week" -> stats.votes(Period.WEEK, open.applyAsLong(Period.WEEK));
            default -> stats.votes(Period.MONTH, open.applyAsLong(Period.MONTH));
        };
    }

    private void write(PlayerStats stats, String field, int value, ToLongFunction<Period> open) {
        switch (field) {
            case "total" -> stats.total(value);
            case "streak" -> {
                stats.streak(value);
                // as if they had voted yesterday, so the streak is alive and today's vote carries it on
                stats.lastVoteDay(Math.max(stats.lastVoteDay(), plugin.votes().today() - 1));
            }
            case "best-streak" -> stats.bestStreak(value);
            case "week" -> stats.votes(Period.WEEK, open.applyAsLong(Period.WEEK), value);
            default -> stats.votes(Period.MONTH, open.applyAsLong(Period.MONTH), value);
        }
    }

    /** {@code /rv queue <player> [clear]}. */
    private void queue(CommandSender sender, String label, String[] args) {
        if (args.length < 2) {
            say(sender, plugin.message("admin.queue.usage", "label", label));
            return;
        }
        if (args.length > 2 && args[2].equalsIgnoreCase("clear")) {
            plugin.votes().clearQueued(args[1], cleared -> say(sender, cleared == null
                    ? plugin.message("admin.database-failed")
                    : plugin.message("admin.queue.cleared", "player", args[1], "amount", String.valueOf(cleared))));
            return;
        }
        plugin.votes().queued(args[1], waiting -> showQueue(sender, args[1], waiting));
    }

    private void showQueue(CommandSender sender, String player, List<PendingVote> waiting) {
        if (waiting == null) {
            say(sender, plugin.message("admin.database-failed"));
            return;
        }
        if (waiting.isEmpty()) {
            say(sender, plugin.message("admin.queue.empty", "player", player));
            return;
        }
        say(sender, plugin.message("admin.queue.header", "player", player, "amount", String.valueOf(waiting.size())));
        long now = System.currentTimeMillis();
        for (PendingVote vote : waiting) {
            say(sender, plugin.message("admin.queue.line", "service", vote.service(), "name", vote.username(),
                    "ago", Durations.format(now - vote.receivedAt())));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            options.addAll(SUBCOMMANDS);
        } else if (args.length == 2 && TAKE_PLAYER.contains(args[0].toLowerCase(Locale.ROOT))) {
            for (Player online : Bukkit.getOnlinePlayers()) {
                options.add(online.getName());
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("party")) {
            options.addAll(List.of("start", "set"));
        } else if (args.length == 2 && args[0].equalsIgnoreCase("skyblock-removed")) {
            options.add("confirm");
        } else if (args.length == 3 && EDITS.contains(args[0].toLowerCase(Locale.ROOT))) {
            options.addAll(FIELDS);
        } else if (args.length == 3 && args[0].equalsIgnoreCase("queue")) {
            options.add("clear");
        }
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        options.removeIf(option -> !option.toLowerCase(Locale.ROOT).startsWith(typed));
        return options;
    }

    private static void copyable(CommandSender sender, String message, String value) {
        if (!message.isEmpty()) {
            sender.sendMessage(Text.chat(message).clickEvent(ClickEvent.copyToClipboard(value)));
        }
    }

    private static void say(CommandSender sender, String message) {
        if (!message.isEmpty()) {
            sender.sendMessage(Text.chat(message));
        }
    }
}
