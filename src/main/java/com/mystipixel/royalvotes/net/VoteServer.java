package com.mystipixel.royalvotes.net;

import com.vexsoftware.votifier.model.Vote;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Listens for vote sites. Plain blocking sockets on a bounded pool. The port is usually public, so a
 * connection gets one overall deadline (not a per-read timeout a slow-drip client can keep resetting),
 * each address may hold only a few connections at once, and a connection that finds every worker busy is
 * closed straight away instead of waiting in a queue. Real vote sites send the whole packet at once, so
 * none of this touches them.
 */
public final class VoteServer {

    /**
     * An "address" below is one sender as {@link AddressRules#sender} counts it: an IPv4 address or an
     * IPv6 /64.
     *
     * @param workers              connections handled at once; past that, new ones are closed immediately
     * @param maxPerAddress        connections one address may hold at once, 0 for no limit
     * @param deadlineMillis       time from accept to a fully read vote before the connection is dropped
     * @param perAddressPerMinute  connections one address may open per minute, 0 for no limit
     * @param v1DecryptsPerSecond  RSA decrypts per second across all connections, 0 for no limit
     * @param allowed              the only addresses that may connect, or null for everyone
     */
    public record Limits(int workers, int maxPerAddress, int deadlineMillis, int perAddressPerMinute,
                         int v1DecryptsPerSecond, AddressRules.AllowList allowed) {
        public static final Limits DEFAULT = new Limits(16, 6, 5000, 60, 50, null);

        public Limits {
            workers = Math.max(1, workers);
            maxPerAddress = Math.max(0, maxPerAddress);
            deadlineMillis = Math.max(100, deadlineMillis);
            perAddressPerMinute = Math.max(0, perAddressPerMinute);
            v1DecryptsPerSecond = Math.max(0, v1DecryptsPerSecond);
        }

        /** Concurrency limits only: no rate limits and no allow list. */
        public Limits(int workers, int maxPerAddress, int deadlineMillis) {
            this(workers, maxPerAddress, deadlineMillis, 0, 0, null);
        }
    }

    // refused connections and votes are worth a line outside debug, but not one line each
    private static final long REFUSAL_LOG_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final long V1_BUDGET_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private final Logger logger;
    private final String host;
    private final int port;
    private final PrivateKey rsaKey;
    private final Function<String, String> tokenLookup;
    private final Consumer<Vote> onVote;
    private final boolean debug;
    private final Limits limits;
    private final ReplayGuard replays;
    private final SecureRandom random = new SecureRandom();
    // null when the limit is off
    private final RateLimiter<InetAddress> addressRate;
    private final RateLimiter<Boolean> v1Rate;
    private final Map<String, Long> lastRefusalLog = new ConcurrentHashMap<>();
    // only the acceptor adds; workers remove when they finish
    private final Map<InetAddress, Integer> perAddress = new ConcurrentHashMap<>();
    // connections a worker is handling, so stop() can close them instead of leaving workers blocked in read
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private long lastAcceptWarning;

    private ServerSocket socket;
    private ThreadPoolExecutor workers;
    private volatile boolean running;

    /**
     * @param rsaKey  null refuses v1 votes
     * @param replays remembers recent votes so a replayed one is ignored; null to keep no memory
     * @param onVote  called on a worker thread; the receiver hops to the main thread itself
     */
    public VoteServer(Logger logger, String host, int port, PrivateKey rsaKey,
                      Function<String, String> tokenLookup, Consumer<Vote> onVote, boolean debug,
                      Limits limits, ReplayGuard replays) {
        this.logger = logger;
        this.host = host;
        this.port = port;
        this.rsaKey = rsaKey;
        this.tokenLookup = tokenLookup;
        this.onVote = onVote;
        this.debug = debug;
        this.limits = limits == null ? Limits.DEFAULT : limits;
        this.replays = replays;
        this.addressRate = this.limits.perAddressPerMinute() == 0 ? null
                : new RateLimiter<>(this.limits.perAddressPerMinute(), TimeUnit.MINUTES.toNanos(1));
        this.v1Rate = this.limits.v1DecryptsPerSecond() == 0 ? null
                : new RateLimiter<>(this.limits.v1DecryptsPerSecond(), TimeUnit.SECONDS.toNanos(1));
    }

    public void start() throws IOException {
        socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(InetAddress.getByName(host), port));
        running = true;

        // No queue: a connection either gets a worker now or is closed. A queued connection would spend
        // its deadline waiting, and a queue is exactly what idle connections used to fill.
        workers = new ThreadPoolExecutor(limits.workers(), limits.workers(), 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), task -> {
                    Thread thread = new Thread(task, "RoyalVotes-connection");
                    thread.setDaemon(true);
                    return thread;
                });
        workers.allowCoreThreadTimeOut(true);

        Thread acceptor = new Thread(this::acceptLoop, "RoyalVotes-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public void stop() {
        running = false;
        if (socket != null) {
            try {
                socket.close();                  // unblocks accept()
            } catch (IOException ignored) {
            }
        }
        if (workers != null) {
            workers.shutdownNow();
        }
        for (Socket client : open) {
            closeQuietly(client);                // a worker blocked in read() ignores the interrupt
        }
        open.clear();
    }

    public boolean isRunning() {
        return running && socket != null && !socket.isClosed();
    }

    /** The bound port, useful when started on port 0. */
    public int localPort() {
        return socket == null ? -1 : socket.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            Socket client;
            try {
                client = socket.accept();
            } catch (IOException failed) {
                if (!running || socket.isClosed()) {
                    return;
                }
                // e.g. too many open files: transient, so keep listening rather than stop taking votes
                long now = System.nanoTime();
                if (lastAcceptWarning == 0 || now - lastAcceptWarning >= TimeUnit.SECONDS.toNanos(30)) {
                    lastAcceptWarning = now;
                    logger.log(Level.WARNING, "Vote listener could not accept a connection, retrying", failed);
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            dispatch(client);
        }
    }

    private void dispatch(Socket client) {
        InetAddress remote = client.getInetAddress();
        InetAddress address = AddressRules.sender(remote);
        boolean claimed = false;
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.deadlineMillis());
            // cheapest checks first, and all of them before a worker or any crypto is spent
            if (limits.allowed() != null && !limits.allowed().allows(remote)) {
                if (debug) {
                    logger.warning("Closed a connection from " + remote.getHostAddress()
                            + ": not in listener.allowed-addresses");
                }
                closeQuietly(client);
                return;
            }
            if (addressRate != null && !addressRate.tryAcquire(address)) {
                refusal("rate", "Closing connections from " + address.getHostAddress() + ": more than "
                        + limits.perAddressPerMinute() + " in a minute"
                        + " (listener.max-connections-per-ip-per-minute). If that address is your own proxy"
                        + " or tunnel, raise the limit or set it to 0.");
                closeQuietly(client);
                return;
            }
            if (!claim(address)) {
                if (debug) {
                    logger.warning("Closed a connection from " + address.getHostAddress() + ": it already has "
                            + limits.maxPerAddress() + " open");
                }
                closeQuietly(client);
                return;
            }
            claimed = true;
            open.add(client);
            workers.execute(() -> {
                try {
                    handle(client, deadline);
                } finally {
                    open.remove(client);
                    release(address);
                }
            });
        } catch (RejectedExecutionException saturated) {
            open.remove(client);
            release(address);
            closeQuietly(client);
            if (debug && running) {
                logger.warning("Closed a connection from " + address.getHostAddress() + ": all "
                        + limits.workers() + " workers are busy");
            }
        } catch (Throwable unexpected) {
            open.remove(client);
            if (claimed) {
                release(address);
            }
            closeQuietly(client);
            if (running) {
                logger.log(Level.WARNING, "Unexpected error taking a vote connection", unexpected);
            }
        }
    }

    private boolean claim(InetAddress address) {
        if (limits.maxPerAddress() == 0) {
            return true;
        }
        boolean[] claimed = {false};
        perAddress.compute(address, (key, open) -> {
            int count = open == null ? 0 : open;
            if (count >= limits.maxPerAddress()) {
                return count;
            }
            claimed[0] = true;
            return count + 1;
        });
        return claimed[0];
    }

    private void release(InetAddress address) {
        if (limits.maxPerAddress() == 0) {
            return;
        }
        perAddress.computeIfPresent(address, (key, open) -> open <= 1 ? null : open - 1);
    }

    private void handle(Socket client, long deadline) {
        String remote = String.valueOf(client.getRemoteSocketAddress());
        try (client) {
            InputStream in = new DeadlineInputStream(client, deadline);
            OutputStream out = client.getOutputStream();

            String challenge = new BigInteger(130, random).toString(32);
            out.write(VoteProtocol.greeting(challenge).getBytes(StandardCharsets.UTF_8));
            out.flush();

            VoteProtocol.Incoming incoming = VoteProtocol.receive(in, out, challenge, rsaKey, tokenLookup,
                    () -> awaitV1Budget(deadline, remote));
            Vote vote = incoming.vote();
            ReplayGuard.Verdict verdict = replays == null ? ReplayGuard.Verdict.NEW
                    : replays.check(vote, incoming.v1());
            switch (verdict) {
                case NEW -> onVote.accept(vote);
                case REPEAT -> {
                    if (debug) {
                        logger.warning("Ignored a duplicate vote from " + remote + " (" + describe(vote)
                                + "): replayed or resent");
                    }
                }
                // These two can also mean a vote site is misbehaving, so the owner hears of it without debug.
                case STALE -> refusal("stale", "Ignored a v1 vote from " + remote + " (" + describe(vote)
                        + "): its timestamp is further from now than listener.replay-window-minutes, so it is"
                        + " an old vote sent again, or that site's clock (or this server's) is wrong.");
                case TOO_SOON -> refusal("too-soon", "Ignored a v1 vote from " + remote + " ("
                        + describe(vote) + "): it has no usable timestamp and the same site already sent a"
                        + " vote for this player within listener.replay-no-timestamp-cooldown-minutes.");
            }
        } catch (VoteProtocol.VoteException rejected) {
            // port scanners hit this constantly, so only log it while debugging a vote site
            if (debug) {
                logger.warning("Rejected vote from " + remote + ": " + rejected.getMessage());
            }
        } catch (IOException dropped) {
            if (debug) {
                logger.warning("Connection from " + remote + " dropped: " + dropped.getMessage());
            }
        } catch (RuntimeException unexpected) {
            logger.log(Level.WARNING, "Unexpected error handling a vote from " + remote, unexpected);
        }
    }

    /**
     * Wait for room in the v1 decrypt budget, for as long as the connection has left. A v1 site gets no
     * reply and will not send its vote again, so under a flood a real vote is delayed here rather than
     * thrown away; it is only refused when the whole deadline passes without a free permit.
     */
    private boolean awaitV1Budget(long deadline, String remote) {
        if (v1Rate == null) {
            return true;
        }
        while (!v1Rate.tryAcquire(Boolean.TRUE)) {
            if (!running || deadline - System.nanoTime() <= V1_BUDGET_POLL_NANOS) {
                refusal("v1-budget", "Refused a v1 vote from " + remote + ": more v1 packets are arriving"
                        + " than listener.max-v1-decrypts-per-second (" + limits.v1DecryptsPerSecond()
                        + ") allows, which usually means the port is being flooded. Real v1 votes may be"
                        + " lost while this lasts; v2 votes are not affected.");
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(V1_BUDGET_POLL_NANOS);
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    // what a site sent, made safe for one log line
    private static String describe(Vote vote) {
        return clip(vote.getServiceName()) + ", " + clip(vote.getUsername()) + ", " + clip(vote.getTimeStamp());
    }

    private static String clip(String text) {
        String clean = String.valueOf(text).replaceAll("[^\\x20-\\x7E]", "?");
        return clean.length() <= 40 ? clean : clean.substring(0, 40) + "...";
    }

    // at most one line a minute per kind of refusal, so nobody can fill the log from outside
    private void refusal(String kind, String message) {
        long now = System.nanoTime();
        Long last = lastRefusalLog.get(kind);
        if (last == null || now - last >= REFUSAL_LOG_INTERVAL_NANOS) {
            lastRefusalLog.put(kind, now);
            logger.warning(message);
        }
    }

    private static void closeQuietly(Socket client) {
        try {
            client.close();
        } catch (IOException ignored) {
        }
    }

    /**
     * Socket input with one deadline for the whole connection: each read gets only the time that is left,
     * so a client sending a byte every few seconds runs out of time instead of resetting a timeout.
     */
    static final class DeadlineInputStream extends InputStream {
        private final Socket socket;
        private final InputStream in;
        private final long deadline;

        DeadlineInputStream(Socket socket, long deadlineNanos) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.deadline = deadlineNanos;
        }

        private void arm() throws IOException {
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0) {
                throw new SocketTimeoutException("connection deadline passed");
            }
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, left));
        }

        @Override
        public int read() throws IOException {
            arm();
            return in.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            arm();
            return in.read(buffer, offset, length);
        }
    }
}
