package com.mystipixel.royalvotes.site;

import com.mystipixel.royalcommon.config.Durations;
import com.mystipixel.royalcommon.menu.ClickGuard;
import com.mystipixel.royalvotes.RoyalVotesPlugin;
import com.mystipixel.royalvotes.data.PlayerStats;
import com.mystipixel.royalvotes.util.Text;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The {@code /vote} menu: one item per site with its timer. Clicking one sends its link to the chat. */
public final class VoteMenu implements Listener {

    private record Look(Material material, String name, List<String> lore) {
        static Look load(ConfigurationSection menu, String key, Material fallback) {
            ConfigurationSection section = menu == null ? null : menu.getConfigurationSection(key);
            if (section == null) {
                return new Look(fallback, "&e%name%", List.of());
            }
            Material material = Material.matchMaterial(section.getString("icon", fallback.name()));
            return new Look(material == null || !material.isItem() || material.isAir() ? fallback : material,
                    section.getString("name", "&e%name%"), List.copyOf(section.getStringList("lore")));
        }
    }

    private static final class View implements InventoryHolder {
        private final Map<Integer, VoteSite> sites = new HashMap<>();
        private Inventory inventory;

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private static final int MAX_SLOTS = 54;

    private final RoyalVotesPlugin plugin;
    private final ClickGuard clicks = new ClickGuard();

    private boolean enabled;
    private String title = "";
    private int slots;
    private Look ready;
    private Look waiting;
    private Look untracked;
    private Look info;
    private int infoSlot;

    public VoteMenu(RoyalVotesPlugin plugin) {
        this.plugin = plugin;
    }

    public void reload(FileConfiguration config) {
        ConfigurationSection menu = config.getConfigurationSection("links.menu");
        enabled = menu != null && menu.getBoolean("enabled", false);
        title = menu == null ? "" : menu.getString("title", "");
        slots = 9 * Math.min(Math.max(menu == null ? 3 : menu.getInt("rows", 3), 1), 6);
        ready = Look.load(menu, "ready", Material.LIME_DYE);
        waiting = Look.load(menu, "waiting", Material.GRAY_DYE);
        untracked = Look.load(menu, "no-timer", Material.PAPER);
        info = Look.load(menu, "info", Material.BOOK);
        infoSlot = menu == null ? -1 : menu.getInt("info.slot", -1);
        // an open menu still shows the old sites
        for (Player player : List.copyOf(Bukkit.getOnlinePlayers())) {
            if (viewOf(player) != null) {
                player.closeInventory();
            }
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public void open(Player player) {
        View view = new View();
        view.inventory = Bukkit.createInventory(view, slots, Text.chat(title));
        place(view);
        draw(player, view);
        player.openInventory(view.inventory);
    }

    private void place(View view) {
        List<VoteSite> sites = plugin.sites().all();
        for (VoteSite site : sites) {
            if (site.slot() >= 0 && site.slot() < slots && site.slot() != infoSlot) {
                view.sites.putIfAbsent(site.slot(), site);
            }
        }
        // the middle rows first, so a few sites are not squeezed into the top left corner
        int next = slots > 18 ? 10 : 0;
        for (VoteSite site : sites) {
            if (view.sites.containsValue(site)) {
                continue;
            }
            int tried = 0;
            while (tried <= MAX_SLOTS && (view.sites.containsKey(next) || next == infoSlot || atEdge(next, sites.size()))) {
                next = (next + 1) % slots;
                tried++;
            }
            if (tried > MAX_SLOTS) {
                plugin.getLogger().warning("links.menu has no room for the vote site '" + site.name()
                        + "'; raise links.menu.rows.");
                return;
            }
            view.sites.put(next, site);
        }
    }

    // leave a border as long as everything fits inside it
    private boolean atEdge(int slot, int count) {
        int rows = slots / 9;
        if (rows < 3 || count > (rows - 2) * 7) {
            return false;
        }
        return slot < 9 || slot >= slots - 9 || slot % 9 == 0 || slot % 9 == 8;
    }

    private void draw(Player player, View view) {
        PlayerStats stats = plugin.store().peek(player.getUniqueId());
        long now = System.currentTimeMillis();
        view.sites.forEach((slot, site) -> {
            long wait = VoteSites.waitMillis(site, stats, now);
            Look look = !site.tracked() ? untracked : wait == 0 ? ready : waiting;
            view.inventory.setItem(slot, item(look, site.icon(), "name", site.name(), "url", site.url(),
                    "time", Durations.format(wait)));
        });
        if (infoSlot >= 0 && infoSlot < slots) {
            view.inventory.setItem(infoSlot, item(info, null, "name", player.getName(),
                    "total", String.valueOf(stats == null ? 0 : stats.total()),
                    "streak", String.valueOf(plugin.votes().liveStreak(stats)),
                    "party_current", String.valueOf(plugin.store().partyCount()),
                    "party_required", String.valueOf(plugin.votes().partyRequired())));
        }
    }

    private static ItemStack item(Look look, Material icon, String... values) {
        ItemStack item = new ItemStack(icon == null ? look.material() : icon);
        item.editMeta(meta -> {
            meta.displayName(line(look.name(), values));
            meta.lore(look.lore().stream().map(text -> line(text, values)).toList());
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        });
        return item;
    }

    private static Component line(String text, String... values) {
        return Text.chat(Text.fill(text, values)).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    /** Once a second: move the timers of open menus on. */
    public void tick() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            View view = viewOf(player);
            if (view != null) {
                draw(player, view);
            }
        }
    }

    private static View viewOf(Player player) {
        return player.getOpenInventory().getTopInventory().getHolder(false) instanceof View view ? view : null;
    }

    // even when another plugin has cancelled the click: nothing may leave this menu
    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof View view)) {
            return;
        }
        boolean accepted = clicks.accept(event);
        event.setCancelled(true);
        VoteSite site = event.getRawSlot() < slots ? view.sites.get(event.getRawSlot()) : null;
        if (accepted && site != null && event.getWhoClicked() instanceof Player player) {
            // closing an inventory from inside its own click event is not allowed
            Bukkit.getScheduler().runTask(plugin, () -> {
                player.closeInventory();
                player.sendMessage(plugin.links().clickable(site, plugin.message("menu.link",
                        "name", site.name(), "url", site.url())));
            });
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof View) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        clicks.forget(event.getPlayer().getUniqueId());
    }
}
