package com.mystipixel.royalvotes.hook;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Finds the player a vote is for on a server where Floodgate puts a prefix in front of Bedrock names. Bedrock
 * players type their name on the vote site as they know it, "Steve" or "Some Name", and are ".Steve" and
 * ".Some_Name" on the server.
 *
 * @param prefix empty when Bedrock names get no prefix, or there are no Bedrock players
 */
public record BedrockNames(String prefix) {

    public static final BedrockNames OFF = new BedrockNames("");
    /** The setting that asks Floodgate. */
    public static final String AUTO = "auto";

    private static final int MAX_NAME = 16;
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9_]{1,16}");
    // Java names, plus the '.' or '*' in front that Bedrock names usually get
    private static final Pattern USUAL = Pattern.compile("[.*]?[A-Za-z0-9_]{1,16}");

    /** @param setting settings.bedrock-prefix; "auto" takes the prefix Floodgate uses, if it is installed here */
    public static BedrockNames of(String setting) {
        String wanted = setting == null ? "" : setting.trim();
        return new BedrockNames(wanted.equalsIgnoreCase(AUTO) ? floodgatePrefix() : wanted);
    }

    private static String floodgatePrefix() {
        Plugin floodgate = Bukkit.getPluginManager().getPlugin("floodgate");
        if (floodgate == null || !floodgate.isEnabled()) {
            return "";
        }
        try {
            Class<?> type = Class.forName("org.geysermc.floodgate.api.FloodgateApi", true,
                    floodgate.getClass().getClassLoader());
            Object prefix = type.getMethod("getPlayerPrefix").invoke(type.getMethod("getInstance").invoke(null));
            return prefix == null ? "" : prefix.toString();
        } catch (ReflectiveOperationException | LinkageError unknownVersion) {
            // what Floodgate ships with
            return ".";
        }
    }

    /** Whether a player can have this name here. */
    public boolean valid(String username) {
        return USUAL.matcher(username).matches()
                || hasPrefix(username) && PLAIN.matcher(username.substring(prefix.length())).matches();
    }

    /**
     * The name on this server of the player a vote names. A plain name that a Java player here has is theirs;
     * otherwise it goes to the Bedrock player of that name if the server knows one.
     *
     * @param known whether somebody of this exact name has played or voted here
     */
    public String resolve(String voted, Predicate<String> known) {
        if (prefix.isEmpty()) {
            return voted;
        }
        String name = voted.replace(' ', '_');
        if (hasPrefix(name)) {
            return name;
        }
        if (!name.equals(voted)) {
            // no Java name has a space
            return prefixed(name);
        }
        String bedrock = prefixed(name);
        return !known.test(name) && known.test(bedrock) ? bedrock : name;
    }

    /**
     * Whether a vote stored under a plain name is for the Bedrock player who has now joined. Nobody of either
     * name had been here when the vote came in.
     */
    public boolean isFor(String queuedName, String player, Predicate<String> known) {
        return !prefix.isEmpty() && hasPrefix(player) && !hasPrefix(queuedName)
                && prefixed(queuedName).equalsIgnoreCase(player) && !known.test(queuedName);
    }

    /** Of these lowercase names, the ones {@link #isFor} has to look at for a player. */
    public Collection<String> candidates(String player, Collection<String> waiting) {
        if (!hasPrefix(player)) {
            return List.of();
        }
        if (player.length() >= MAX_NAME) {
            // Floodgate may have cut it, so what they typed is not certain
            return waiting;
        }
        String typed = player.substring(prefix.length()).toLowerCase(Locale.ROOT);
        return waiting.contains(typed) ? List.of(typed) : List.of();
    }

    private boolean hasPrefix(String name) {
        return !prefix.isEmpty() && name.startsWith(prefix);
    }

    // Floodgate cuts the name so that it fits into 16 characters with the prefix
    private String prefixed(String name) {
        String full = prefix + name;
        return full.length() <= MAX_NAME ? full : full.substring(0, MAX_NAME);
    }
}
