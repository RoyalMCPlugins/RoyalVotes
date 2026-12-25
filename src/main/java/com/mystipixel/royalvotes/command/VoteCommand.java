package com.mystipixel.royalvotes.command;

import com.mystipixel.royalcommon.config.Durations;
import com.mystipixel.royalvotes.RoyalVotesPlugin;
import com.mystipixel.royalvotes.data.Period;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.site.VoteSite;
import com.mystipixel.royalvotes.site.VoteSites;
import com.mystipixel.royalvotes.util.Text;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** {@code /vote} (the vote menu, or clickable links in the chat) and {@code /votetop}. */
public final class VoteCommand implements CommandExecutor, TabCompleter {

    private static final int PAGE_SIZE = 10;

    private final RoyalVotesPlugin plugin;

    public VoteCommand(RoyalVotesPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("votetop")) {
            top(sender, args);
        } else if (plugin.menu().enabled() && sender instanceof Player player
                && !(args.length > 0 && args[0].equalsIgnoreCase("links"))) {
            plugin.menu().open(player);
        } else {
            links(sender);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        Stream<String> options = command.getName().equalsIgnoreCase("votetop") ? Stream.of("all", "month", "week")
                : plugin.menu().enabled() ? Stream.of("links") : Stream.empty();
        return options.filter(option -> option.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
    }

    private void links(CommandSender sender) {
        FileConfiguration config = plugin.getConfig();
        PlayerStats stats = sender instanceof Player player ? plugin.store().peek(player.getUniqueId()) : null;
        for (String line : config.getStringList("links.header")) {
            sender.sendMessage(Text.chat(fill(line, stats)));
        }
        String format = config.getString("links.line");
        long now = System.currentTimeMillis();
        for (VoteSite site : plugin.sites().all()) {
            long wait = VoteSites.waitMillis(site, stats, now);
            String status = !site.tracked() || !(sender instanceof Player) ? ""
                    : wait == 0 ? plugin.message("site.ready")
                    : plugin.message("site.waiting", "time", Durations.format(wait));
            sender.sendMessage(clickable(site, format.replace("%status%", status)
                    .replace("%name%", site.name()).replace("%url%", site.url())));
        }
        for (String line : config.getStringList("links.footer")) {
            sender.sendMessage(Text.chat(fill(line, stats)));
        }
    }

    public Component clickable(VoteSite site, String text) {
        Component line = Text.chat(text);
        return site.isWebLink() ? line.clickEvent(ClickEvent.openUrl(site.url())) : line;
    }

    private String fill(String line, PlayerStats stats) {
        return line
                .replace("%total%", String.valueOf(stats == null ? 0 : stats.total()))
                .replace("%streak%", String.valueOf(plugin.votes().liveStreak(stats)))
                .replace("%party_current%", String.valueOf(plugin.store().partyCount()))
                .replace("%party_required%", String.valueOf(plugin.votes().partyRequired()));
    }

    private void top(CommandSender sender, String[] args) {
        String board = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "all";
        Period period = switch (board) {
            case "week" -> Period.WEEK;
            case "month" -> Period.MONTH;
            default -> null;
        };
        List<PlayerStats> top = period == null ? plugin.store().top() : plugin.store().top(period);
        int pages = Math.max(1, (top.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.min(Math.max(pageOf(args), 1), pages);
        String shown = String.valueOf(page);
        String last = String.valueOf(pages);

        String header = period == null ? plugin.message("top-header", "page", shown, "pages", last)
                : period == Period.WEEK ? plugin.message("top-header-week", "page", shown, "pages", last)
                : plugin.message("top-header-month", "page", shown, "pages", last);
        sender.sendMessage(Text.chat(header));
        if (top.isEmpty()) {
            sender.sendMessage(Text.chat(plugin.message("top-empty")));
            return;
        }
        for (int i = (page - 1) * PAGE_SIZE; i < Math.min(top.size(), page * PAGE_SIZE); i++) {
            PlayerStats entry = top.get(i);
            int votes = period == null ? entry.total() : entry.votes(period, plugin.store().period(period));
            sender.sendMessage(Text.chat(plugin.message("top-line", "rank", String.valueOf(i + 1),
                    "player", entry.name(), "total", String.valueOf(votes))));
        }
    }

    // "/votetop 2" and "/votetop week 2"
    private static int pageOf(String[] args) {
        for (int i = 0; i < Math.min(args.length, 2); i++) {
            try {
                return Integer.parseInt(args[i]);
            } catch (NumberFormatException notNumber) {
                // the name of a board, or nothing we know: page 1
            }
        }
        return 1;
    }
}
