package com.mystipixel.royalvotes.site;

import com.mystipixel.royalcommon.config.StrictValues;
import com.mystipixel.royalvotes.data.PlayerStats;
import org.bukkit.Material;

import java.time.DateTimeException;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/** The vote sites of links.sites, and which of them a player can vote on now. */
public final class VoteSites {

    private static final long DEFAULT_COOLDOWN = 24L * 60 * 60 * 1000;

    private final List<VoteSite> sites;

    private VoteSites(List<VoteSite> sites) {
        this.sites = List.copyOf(sites);
    }

    /**
     * @param clean how service names are cleaned up before votes are stored under them
     * @param warn  gets one line for each value that cannot be used
     */
    public static VoteSites load(List<Map<?, ?>> entries, ZoneId zone, UnaryOperator<String> clean,
                                 Consumer<String> warn) {
        List<VoteSite> sites = new ArrayList<>();
        for (Map<?, ?> entry : entries) {
            Object name = entry.get("name");
            Object url = entry.get("url");
            if (name == null || url == null) {
                continue;
            }
            String where = "links.sites '" + name + "': ";
            Object service = entry.get("service");
            boolean tracked = service != null && !service.toString().isBlank();

            long cooldown = DEFAULT_COOLDOWN;
            if (entry.get("cooldown") != null) {
                String written = entry.get("cooldown").toString().trim();
                var parsed = StrictValues.parseDurationMillis(written);
                // a bare number would be read as seconds, which no vote site uses
                if (written.matches("\\d+") || parsed.isEmpty() || parsed.getAsLong() <= 0) {
                    warn.accept(where + "cooldown '" + entry.get("cooldown") + "' is not a time such as 24h or"
                            + " 12h30m; using 24h.");
                } else {
                    cooldown = parsed.getAsLong();
                }
            }

            LocalTime resetsAt = null;
            ZoneId resetZone = zone;
            if (entry.get("resets-at") != null) {
                String[] parts = entry.get("resets-at").toString().trim().split("\\s+", 2);
                try {
                    LocalTime time = LocalTime.parse(parts[0]);
                    resetZone = parts.length > 1 ? ZoneId.of(parts[1]) : zone;
                    resetsAt = time;
                } catch (DateTimeException notATime) {
                    warn.accept(where + "resets-at '" + entry.get("resets-at") + "' is not a time such as"
                            + " \"00:00 America/New_York\"; using the cooldown.");
                }
            }

            Material icon = null;
            if (entry.get("icon") != null) {
                icon = Material.matchMaterial(entry.get("icon").toString());
                if (icon == null || !icon.isItem() || icon.isAir()) {
                    warn.accept(where + "icon '" + entry.get("icon") + "' is not an item; using the usual one.");
                    icon = null;
                }
            }
            int slot = entry.get("slot") instanceof Number number ? number.intValue() : -1;
            sites.add(new VoteSite(name.toString(), url.toString(),
                    tracked ? clean.apply(service.toString()) : null, cooldown, resetsAt, resetZone, icon, slot));
        }
        return new VoteSites(sites);
    }

    public List<VoteSite> all() {
        return sites;
    }

    /** Whether any site names its service, so that there are timers at all. */
    public boolean anyTracked() {
        return sites.stream().anyMatch(VoteSite::tracked);
    }

    public int trackedCount() {
        return (int) sites.stream().filter(VoteSite::tracked).count();
    }

    /** Millis until this player can vote on the site again, 0 when they can now. */
    public static long waitMillis(VoteSite site, PlayerStats stats, long now) {
        Long last = stats == null || !site.tracked() ? null : stats.lastVoteOn(site.service());
        return last == null ? 0 : Math.max(0, site.opensAfter(last) - now);
    }

    /** The tracked sites this player can vote on now. */
    public List<VoteSite> ready(PlayerStats stats, long now) {
        return sites.stream().filter(site -> site.tracked() && waitMillis(site, stats, now) == 0).toList();
    }

    /** Millis until the first tracked site is ready, 0 when one is now. */
    public long nextWaitMillis(PlayerStats stats, long now) {
        return sites.stream().filter(VoteSite::tracked).mapToLong(site -> waitMillis(site, stats, now))
                .min().orElse(0);
    }

    /** By position in the list from 1, by service name or by display name; null when there is none. */
    public VoteSite find(String key) {
        if (key.matches("\\d{1,3}")) {
            int position = Integer.parseInt(key);
            return position >= 1 && position <= sites.size() ? sites.get(position - 1) : null;
        }
        for (VoteSite site : sites) {
            if (key.equalsIgnoreCase(site.service()) || key.equalsIgnoreCase(site.name())) {
                return site;
            }
        }
        return null;
    }
}
