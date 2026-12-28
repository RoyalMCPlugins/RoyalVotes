package com.mystipixel.royalvotes;

import com.mystipixel.royalcommon.config.MissingKeys;
import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.profile.ProfileAnswer;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.util.Startup;
import com.mystipixel.royalvotes.command.RoyalVotesCommand;
import com.mystipixel.royalvotes.command.VoteCommand;
import com.mystipixel.royalvotes.config.ConfigFiles;
import com.mystipixel.royalvotes.data.VoteStore;
import com.mystipixel.royalvotes.hook.LibreforgeHook;
import com.mystipixel.royalvotes.hook.SkyblockProfiles;
import com.mystipixel.royalvotes.hook.StaleVoteForwarder;
import com.mystipixel.royalvotes.hook.VotesExpansion;
import com.mystipixel.royalvotes.net.AddressRules;
import com.mystipixel.royalvotes.net.ReplayGuard;
import com.mystipixel.royalvotes.net.RsaKeys;
import com.mystipixel.royalvotes.net.SelfTest;
import com.mystipixel.royalvotes.net.VoteServer;
import com.mystipixel.royalvotes.network.Network;
import com.mystipixel.royalvotes.site.Reminders;
import com.mystipixel.royalvotes.site.VoteMenu;
import com.mystipixel.royalvotes.site.VoteSites;
import com.mystipixel.royalvotes.util.AtomicFiles;
import com.mystipixel.royalvotes.util.Text;
import com.vexsoftware.votifier.model.Vote;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.lang.reflect.InvocationTargetException;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.logging.Level;

/**
 * Vote receiver and vote-reward plugin in one jar. It speaks the Votifier protocols, fires the standard
 * {@code VotifierEvent}, and holds votes for offline players until they join.
 */
public final class RoyalVotesPlugin extends JavaPlugin implements Listener {

    private static final long HOUSEKEEPING_TICKS = 20L * 60;
    // votes mark the store dirty; this coalesces a burst into one write
    private static final long SAVE_TICKS = 20L * 3;
    // identifies the plugin, not the server, so it is fixed rather than configurable
    private static final int BSTATS_PLUGIN_ID = 34176;

    private VoteStore store;
    private VoteService votes;
    private ProfileScope profileScope;
    private SkyblockProfiles profiles;
    private VoteServer server;
    private VoteSites sites = VoteSites.load(List.of(), ZoneId.systemDefault(), UnaryOperator.identity(), warning -> { });
    private Network network;
    private VoteMenu menu;
    private Reminders reminders;
    private VoteCommand voteCommand;
    private final SelfTest selfTest = new SelfTest();
    // what the running listener accepts, for the staff commands
    private Map<String, String> listenerTokens = Map.of();
    private KeyPair listenerKeys;
    // outlives listener restarts, so a /royalvotes reload does not reopen the replay window
    private ReplayGuard replays;
    private final Object replayWriteLock = new Object();
    private long replaySaveSequence;
    private long replayWrittenSequence;
    private VotesExpansion expansion;
    private Metrics metrics;
    private enum ListenerState { NOT_STARTED, DISABLED, LISTENING, FAILED }

    private ListenerState listenerState = ListenerState.NOT_STARTED;
    private String listenerHost = "";
    private int listenerPort;
    private boolean listenerV1;
    private LibreforgeHook.Result libreforge = LibreforgeHook.Result.NOT_INSTALLED;
    private StaleVoteForwarder libreforgeForwarder;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (otherVotifier().isPresent()) {
            // Two receivers would fight over the port and both define the com.vexsoftware classes.
            getLogger().severe("Another Votifier plugin is installed. RoyalVotes replaces it: remove"
                    + " NuVotifier/Votifier (its rsa folder can be copied into plugins/RoyalVotes) and"
                    + " restart. Disabling.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        Optional<String> broken = configProblem();
        if (broken.isPresent()) {
            // Bukkit would hand us an empty config here: every reward gone, and a token written over the file.
            getLogger().severe("config.yml cannot be read (" + broken.get() + "). RoyalVotes is not"
                    + " starting, and the file has been left exactly as it is. Fix it and restart.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        addNewSettings();

        String storage = getConfig().getString("storage.type", "FILE").trim();
        boolean shared = !storage.equalsIgnoreCase("file");
        if (shared && !storage.equalsIgnoreCase("mysql") && !storage.equalsIgnoreCase("mariadb")) {
            getLogger().severe("storage.type '" + storage + "' in config.yml is not FILE or MYSQL. RoyalVotes is not"
                    + " starting, so that votes do not end up in the wrong place. Fix it and restart.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.store = new VoteStore(this);
        if (!shared && store.load() == VoteStore.Loaded.UNREADABLE) {
            // the store has said why; running on would pay first-vote and milestone rewards again
            getLogger().severe("Disabling RoyalVotes until data.yml is repaired.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        // RoyalSkyblock is not a softdepend: it loads after libreforge, and libreforge after "Votifier", which this
        // plugin provides. The scope notices when it starts later.
        this.profileScope = ProfileScope.builder(this).build();
        this.profiles = new SkyblockProfiles(profileScope);
        this.votes = new VoteService(this, store, profiles);
        this.menu = new VoteMenu(this);
        this.reminders = new Reminders(this);
        applyConfig();
        if (shared) {
            try {
                network = Network.open(this, votes, store);
            } catch (SQLException | RuntimeException failed) {
                Startup.fail(this, "Could not open the vote database", failed);
                return;
            }
            network.reload(getConfig());
            votes.join(network);
            if (new File(getDataFolder(), VoteStore.FILE).isFile()) {
                getLogger().info("This server still has a data.yml from before it used the database. Its votes are"
                        + " not used; \"/royalvotes import\" adds them to the database.");
            }
        }

        try {
            profileScope.start();
        } catch (IOException | SQLException failed) {
            Startup.fail(this, "Could not start the RoyalSkyblock support", failed);
            return;
        }

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(menu, this);
        getServer().getPluginManager().registerEvents(new JoinListener(this), this);

        voteCommand = new VoteCommand(this);
        register("vote", voteCommand);
        register("votetop", voteCommand);
        RoyalVotesCommand admin = new RoyalVotesCommand(this);
        PluginCommand adminCommand = getCommand("royalvotes");
        if (adminCommand != null) {
            adminCommand.setExecutor(admin);
            adminCommand.setTabCompleter(admin);
        }

        if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            expansion = new VotesExpansion(this);
            expansion.register();
        }
        hookLibreforge();
        startListener();

        Bukkit.getScheduler().runTaskTimer(this, () -> {
            votes.expireQueue();
            reminders.tick();
            store.saveIfDirty(true);
        }, HOUSEKEEPING_TICKS, HOUSEKEEPING_TICKS);
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            votes.tickParty();
            menu.tick();
        }, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            votes.closeFinishedPeriods();
            store.saveIfDirty(true);
            saveReplays(true);
        }, SAVE_TICKS, SAVE_TICKS);

        setupMetrics();
        getLogger().info("RoyalVotes enabled, " + votes.rewardCount() + " reward(s) configured.");
    }

    // owners who want no reporting disable it globally in plugins/bStats/config.yml
    private void setupMetrics() {
        metrics = new Metrics(this, BSTATS_PLUGIN_ID);
        // The enum name, not libreforgeSummary(): that is a sentence for an admin, not a pie label.
        metrics.addCustomChart(new SimplePie("libreforge_hook",
                () -> libreforge.name().toLowerCase(java.util.Locale.ROOT)));
        metrics.addCustomChart(new SimplePie("v1_enabled",
                () -> String.valueOf(getConfig().getBoolean("listener.v1-enabled", true))));
        metrics.addCustomChart(new SimplePie("vote_party",
                () -> String.valueOf(votes.partyEnabled())));
        metrics.addCustomChart(new SimplePie("placeholderapi",
                () -> String.valueOf(Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI"))));
    }

    // Bukkit drops our listeners, tasks and services itself; these it does not know about
    @Override
    public void onDisable() {
        if (server != null) {
            server.stop();
            server = null;
        }
        if (menu != null) {
            menu.closeAll();
        }
        if (expansion != null) {
            expansion.unregister();
            expansion = null;
        }
        if (metrics != null) {
            metrics.shutdown();
            metrics = null;
        }
        saveReplays(false);
        if (profileScope != null) {
            profileScope.stop();
        }
        if (votes != null) {
            votes.requeueInFlight();
        }
        if (network != null) {
            network.close();
            network = null;
        }
        if (store != null) {
            store.close();
        }
    }

    private Optional<String> otherVotifier() {
        List<VotifierConflict.Installed> installed = new ArrayList<>();
        for (Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
            if (plugin != this) {
                installed.add(new VotifierConflict.Installed(plugin.getName(),
                        plugin.getPluginMeta().getProvidedPlugins()));
            }
        }
        return VotifierConflict.find(getName(), installed);
    }

    // libreforge is loaded by whichever eco plugin enables first, possibly after us, so retry when it
    // enables. Both chances come before eco plugins compile their configs on the first tick.
    @EventHandler
    public void onPluginEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equalsIgnoreCase("libreforge")) {
            hookLibreforge();
        }
    }

    private void hookLibreforge() {
        if (libreforge == LibreforgeHook.Result.HOOKED) {
            return;
        }
        libreforge = LibreforgeHook.hook(getLogger());
        if (libreforge == LibreforgeHook.Result.HOOKED) {
            getLogger().info("Enabled libreforge's register_vote trigger. EcoBattlepass and other eco"
                    + " plugins can now react to votes.");
        }
        Plugin plugin = Bukkit.getPluginManager().getPlugin("libreforge");
        if (libreforge == LibreforgeHook.Result.HOOKED) {
            try {
                StaleVoteForwarder.pinVote(plugin.getClass().getClassLoader());
            } catch (ClassNotFoundException notVisible) {
                // only costs the forwarding after a later reload, which then needs a restart instead
                getLogger().fine("libreforge cannot see the Vote class yet: " + notVisible);
            }
        } else if (libreforge == LibreforgeHook.Result.ALREADY_LOADED) {
            findStaleLibreforgeListener(plugin);
        }
    }

    // The trigger already existed, which with no other Votifier installed means RoyalVotes was reloaded.
    private void findStaleLibreforgeListener(Plugin plugin) {
        try {
            libreforgeForwarder = StaleVoteForwarder.find(plugin.getClass().getClassLoader());
            if (libreforgeForwarder != null) {
                getLogger().info("RoyalVotes was reloaded without a restart; votes are handed to libreforge's"
                        + " register_vote trigger directly. Restart the server when convenient.");
            }
        } catch (ReflectiveOperationException | LinkageError unreachable) {
            libreforge = LibreforgeHook.Result.FAILED;
            getLogger().warning("Could not reach libreforge's register_vote trigger (" + unreachable + ")."
                    + " If RoyalVotes was reloaded without a restart, EcoBattlepass vote tasks will not count"
                    + " until the server is restarted. Vote rewards still work.");
        }
    }

    /** Called after each {@code VotifierEvent}; does nothing unless RoyalVotes was reloaded under libreforge. */
    public void forwardToLibreforge(Vote vote) {
        if (libreforgeForwarder == null) {
            return;
        }
        try {
            libreforgeForwarder.forward(vote);
        } catch (InvocationTargetException listenerFailed) {
            if (!(listenerFailed.getCause() instanceof LinkageError)) {
                // as Bukkit does for a throwing listener: log it and keep delivering
                getLogger().log(Level.WARNING, "libreforge's register_vote trigger failed for a vote",
                        listenerFailed.getCause());
                return;
            }
            stopForwarding(listenerFailed.getCause());
        } catch (ReflectiveOperationException | LinkageError failed) {
            stopForwarding(failed);
        }
    }

    private void stopForwarding(Throwable failed) {
        libreforgeForwarder = null;
        libreforge = LibreforgeHook.Result.FAILED;
        getLogger().log(Level.WARNING, "Could not hand a vote to libreforge's register_vote trigger after"
                + " a reload; EcoBattlepass vote tasks will not count until the server is restarted.", failed);
    }

    /**
     * Reload config.yml and restart the listener.
     *
     * @return what is wrong with config.yml when it cannot be parsed; nothing is reloaded, saved or
     *         restarted then, so the running settings and the file both stay as they are
     */
    public Optional<String> reload() {
        Optional<String> broken = configProblem();
        if (broken.isPresent()) {
            getLogger().severe("config.yml cannot be read (" + broken.get() + "). Nothing was"
                    + " reloaded and the file was left as it is.");
            return broken;
        }
        reloadConfig();
        applyConfig();
        startListener();
        return Optional.empty();
    }

    private void applyConfig() {
        votes.reload(getConfig());
        sites = VoteSites.load(getConfig().getMapList("links.sites"), votes.zone(), VoteService::sanitiseService,
                getLogger()::warning);
        menu.reload(getConfig());
        if (network != null) {
            network.reload(getConfig());
        }
        reminders.reload(getConfig());
    }

    private Optional<String> configProblem() {
        File file = new File(getDataFolder(), "config.yml");
        return file.isFile() ? ConfigFiles.problem(file) : Optional.empty();
    }

    private void startListener() {
        if (server != null) {
            server.stop();
            server = null;
        }
        listenerTokens = Map.of();
        listenerKeys = null;
        ConfigurationSection config = getConfig().getConfigurationSection("listener");
        if (config == null || !config.getBoolean("enabled", true)) {
            listenerState = ListenerState.DISABLED;
            return;
        }
        String host = config.getString("host", "0.0.0.0");
        int port = config.getInt("port", 8192);
        listenerHost = host;
        listenerPort = port;

        Map<String, String> tokens = loadTokens(config);
        KeyPair keys = null;
        if (config.getBoolean("v1-enabled", true)) {
            try {
                keys = RsaKeys.loadOrCreate(new File(getDataFolder(), "rsa"));
            } catch (Exception unreadable) {
                getLogger().log(Level.SEVERE, "Could not load or create the RSA keys in rsa/, v1 votes"
                        + " will be refused until this is fixed", unreadable);
            }
        }

        int perAddress = config.getInt("max-connections-per-ip", VoteServer.Limits.DEFAULT.maxPerAddress());
        AddressRules.AllowList allowed = AddressRules.AllowList.parse(allowedAddresses(config),
                entry -> getLogger().warning("listener.allowed-addresses: '" + entry + "' is not an IP"
                        + " address or a range like 203.0.113.0/24; skipped."));
        if (allowed != null && allowed.size() == 0) {
            getLogger().severe("listener.allowed-addresses has no usable entry, so every connection will"
                    + " be refused. Fix the list, or empty it to accept votes from anywhere.");
        }
        VoteServer.Limits limits = new VoteServer.Limits(
                config.getInt("max-connections", VoteServer.Limits.DEFAULT.workers()),
                perAddress,
                config.getInt("connection-timeout-ms", VoteServer.Limits.DEFAULT.deadlineMillis()),
                // A config from before this option existed that says "no per-address limit" is a server
                // behind a tunnel or proxy, where every vote comes from one address: leave that one off too.
                config.getInt("max-connections-per-ip-per-minute",
                        perAddress == 0 ? 0 : VoteServer.Limits.DEFAULT.perAddressPerMinute()),
                config.getInt("max-v1-decrypts-per-second", VoteServer.Limits.DEFAULT.v1DecryptsPerSecond()),
                allowed);
        long window = Math.max(0, config.getLong("replay-window-minutes", 2880)) * 60_000L;
        long cooldown = Math.max(0, config.getLong("replay-no-timestamp-cooldown-minutes", 0)) * 60_000L;
        if (window == 0) {
            replays = null;
        } else if (replays == null) {
            replays = new ReplayGuard(window, cooldown, ReplayGuard.DEFAULT_MAX_ENTRIES);
            restoreReplays();
        } else {
            replays.configure(window, cooldown);
        }

        listenerTokens = tokens;
        listenerKeys = keys;
        server = new VoteServer(getLogger(), host, port, keys == null ? null : keys.getPrivate(),
                service -> tokens.getOrDefault(service, tokens.get("default")),
                this::onVoteFromNetwork, debug(), limits, replays);
        try {
            server.start();
            listenerState = ListenerState.LISTENING;
            listenerV1 = keys != null;
            getLogger().info("Listening for votes on " + host + ":" + port + " (v2 tokens"
                    + (keys == null ? "" : " + v1 RSA") + ").");
        } catch (Exception unbindable) {
            server = null;
            listenerState = ListenerState.FAILED;
            getLogger().severe("Could not listen on " + host + ":" + port + " (" + unbindable.getMessage()
                    + "). Is another process using the port? Votes will not arrive until this is fixed.");
        }
    }

    // Anything set here must narrow who can connect. getStringList alone would read a single address
    // written without list brackets as "no list", and that would open the port to everyone.
    private static List<String> allowedAddresses(ConfigurationSection listener) {
        Object raw = listener.get("allowed-addresses");
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof List<?> entries) {
            List<String> texts = new ArrayList<>();
            for (Object entry : entries) {
                texts.add(String.valueOf(entry));
            }
            return texts;
        }
        String single = String.valueOf(raw).trim();
        return single.isEmpty() ? List.of() : List.of(single);
    }

    private File replayFile() {
        return new File(getDataFolder(), "replay-guard.txt");
    }

    // what the guard remembered before the restart, so a captured vote cannot simply wait for one
    private void restoreReplays() {
        File file = replayFile();
        if (!file.isFile()) {
            return;
        }
        try {
            replays.restore(Files.readAllLines(file.toPath(), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException unreadable) {
            getLogger().warning("Could not read replay-guard.txt (" + unreadable + "). Votes received"
                    + " before this restart are not protected against being sent again.");
        }
    }

    private void saveReplays(boolean async) {
        ReplayGuard guard = replays;
        if (guard == null || !guard.takeChanged()) {
            return;
        }
        String content = String.join("\n", guard.snapshot()) + "\n";
        long sequence = ++replaySaveSequence;
        Runnable write = () -> {
            // the shutdown write can meet one still waiting on an async thread; the older one must lose
            synchronized (replayWriteLock) {
                if (sequence <= replayWrittenSequence) {
                    return;
                }
                try {
                    AtomicFiles.write(replayFile().toPath(), content, false);
                    replayWrittenSequence = sequence;
                } catch (IOException | RuntimeException failed) {
                    guard.markChanged();
                    getLogger().log(Level.WARNING, "Could not save replay-guard.txt; trying again", failed);
                }
            }
        };
        if (async && isEnabled()) {
            Bukkit.getScheduler().runTaskAsynchronously(this, write);
        } else {
            write.run();
        }
    }

    // deep keys: Bukkit splits "PlanetMinecraft.com" at the dot and getValues(true) joins it back
    private Map<String, String> loadTokens(ConfigurationSection listener) {
        Map<String, String> tokens = new HashMap<>();
        ConfigurationSection section = listener.getConfigurationSection("tokens");
        if (section != null) {
            for (Map.Entry<String, Object> entry : section.getValues(true).entrySet()) {
                if (entry.getValue() instanceof String token && !token.isBlank()) {
                    tokens.put(entry.getKey(), token);
                }
            }
        }
        if (listener.getBoolean("require-site-token", false)) {
            tokens.remove("default");
        } else if (!tokens.containsKey("default")) {
            String generated = new BigInteger(130, new SecureRandom()).toString(32);
            tokens.put("default", generated);
            // Only ever write config.yml when what is in memory really is the file. Saving a config
            // that failed to parse would replace the owner's file with little more than this token.
            if (configProblem().isEmpty()) {
                getConfig().set("listener.tokens.default", generated);
                saveToken(generated);
                getLogger().info("Generated a v2 token; it is in config.yml under listener.tokens.default.");
            } else {
                getLogger().warning("config.yml cannot be read, so the generated v2 token was not saved"
                        + " and only lasts until the next restart.");
            }
        }
        return Map.copyOf(tokens);
    }

    // Rewards are the server's own, also when it removed them all. The other settings left out do nothing in a file without them, and
    // writing the shipped value would switch them on for a server that has been running without.
    private void addNewSettings() {
        ConfigFile file = ConfigFile.of(this, "config.yml").build();
        try {
            file.load();
        } catch (BadYamlException broken) {
            return;     // configProblem() has checked it already
        }
        boolean changed = MissingKeys.in(file)
                .keepAsIs("listener.tokens")
                .leaveOut("rewards", "streaks.rewards", "milestones", "leaderboards.week.rewards",
                        "leaderboards.month.rewards", "party.player-reward",
                        "listener.replay-no-timestamp-cooldown-minutes",
                        "listener.max-connections-per-ip-per-minute", "party.announce-message", "party.broadcast",
                        "party.global-commands-once")
                .applyAndLog();
        if (changed) {
            reloadConfig();
        }
    }

    // only that one line: saveConfig() rewrites the whole file, and the owner's layout with it
    private void saveToken(String token) {
        File file = new File(getDataFolder(), "config.yml");
        try {
            Optional<String> filled = ConfigFiles.withDefaultToken(Files.readString(file.toPath()), token);
            if (filled.isPresent()) {
                AtomicFiles.write(file.toPath(), filled.get(), false);
                return;
            }
        } catch (IOException unreadable) {
            getLogger().log(Level.WARNING, "Could not write the v2 token into config.yml; saving the whole file"
                    + " instead", unreadable);
        }
        saveConfig();
    }

    // called on a connection thread
    private void onVoteFromNetwork(Vote vote) {
        if (!selfTest.isTestVote(vote) && isEnabled()) {
            Bukkit.getScheduler().runTask(this, () -> votes.receive(vote));
        }
    }

    /**
     * Send a vote to our own listener over each protocol it accepts. Must be called on the main thread.
     *
     * @param done gets, on the main thread, the result per protocol: null where the vote arrived, otherwise why
     *             it did not. Empty when nothing is listening.
     */
    public void testListener(Consumer<Map<String, String>> done) {
        if (listenerState != ListenerState.LISTENING) {
            done.accept(Map.of());
            return;
        }
        String host = listenerHost;
        int port = listenerPort;
        // any token will do; without a shared one, that of the first site
        Optional<Map.Entry<String, String>> token = listenerTokens.entrySet().stream()
                .min(Comparator.comparing(entry -> entry.getKey().equals("default") ? "" : entry.getKey()));
        KeyPair keys = listenerKeys;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            Map<String, String> results = new LinkedHashMap<>();
            token.ifPresent(entry -> results.put("v2", selfTest.v2(host, port, entry.getKey(), entry.getValue())));
            if (keys != null) {
                results.put("v1", selfTest.v1(host, port, "RoyalVotes", keys.getPublic()));
            }
            if (isEnabled()) {
                Bukkit.getScheduler().runTask(this, () -> done.accept(results));
            }
        });
    }

    /** For {@code /royalvotes import}. {@code notShared} runs instead when votes are kept in data.yml. */
    public void importData(Consumer<Network.Imported> done, Runnable notShared) {
        if (network == null) {
            notShared.run();
        } else {
            network.importFile(done);
        }
    }

    public String storageSummary() {
        if (network == null) {
            return message("admin.storage.file");
        }
        return network.isFailing() ? message("admin.storage.failing", "unsent", String.valueOf(network.unsentCount()))
                : message("admin.storage.database");
    }

    /** What the status command says about RoyalSkyblock, or null on a server that never had it. */
    public String skyblockSummary() {
        if (!profiles.inUse()) {
            return null;
        }
        ProfileAnswer.Reason closed = profiles.closed();
        return closed == null ? message("admin.skyblock.running")
                : message("admin.skyblock.closed", "reason", closed.name().toLowerCase(Locale.ROOT).replace('_', ' '));
    }

    public SkyblockProfiles profiles() {
        return profiles;
    }

    /** The v1 key as vote sites want it pasted, or null when v1 is off. */
    public String publicKeyText() {
        return listenerKeys == null ? null : RsaKeys.publicKeyText(listenerKeys);
    }

    /** Service name to v2 token, with "default" for the shared one; empty when the listener is off. */
    public Map<String, String> tokens() {
        return listenerTokens;
    }

    private void register(String name, VoteCommand executor) {
        PluginCommand command = getCommand(name);
        if (command != null) {
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }
    }

    /**
     * A line from the {@code messages} section with {@code %name%} placeholders filled from name/value pairs,
     * or empty when the owner has blanked it to silence it. A key missing from the server's config.yml uses
     * the bundled default.
     */
    public String message(String key, String... replacements) {
        return Text.fill(getConfig().getString("messages." + key), replacements);
    }

    public boolean debug() {
        return getConfig().getBoolean("settings.debug", false);
    }

    public String listenerSummary() {
        String port = String.valueOf(listenerPort);
        return switch (listenerState) {
            case NOT_STARTED -> message("admin.listener.not-started");
            case DISABLED -> message("admin.listener.disabled");
            case LISTENING -> listenerV1
                    ? message("admin.listener.v1-and-v2", "host", listenerHost, "port", port)
                    : message("admin.listener.v2-only", "host", listenerHost, "port", port);
            case FAILED -> message("admin.listener.failed", "host", listenerHost, "port", port);
        };
    }

    public String libreforgeSummary() {
        return switch (libreforge) {
            case HOOKED, ALREADY_LOADED -> message("admin.libreforge.enabled");
            case NOT_INSTALLED -> message("admin.libreforge.not-installed");
            case FAILED -> message("admin.libreforge.failed");
        };
    }

    public VoteStore store() {
        return store;
    }

    public VoteSites sites() {
        return sites;
    }

    public VoteMenu menu() {
        return menu;
    }

    public Reminders reminders() {
        return reminders;
    }

    public VoteCommand links() {
        return voteCommand;
    }

    public VoteService votes() {
        return votes;
    }
}
