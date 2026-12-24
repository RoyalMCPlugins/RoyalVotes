package com.mystipixel.royalvotes.net;

import com.google.gson.JsonObject;
import com.vexsoftware.votifier.model.Vote;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

// Real sockets on loopback. Timing asserts leave several times the expected time as headroom, and waits
// poll rather than sleep a fixed amount, so a slow or busy CI machine does not make them flaky.
class VoteServerTest {

    private static final String TOKEN = "test-token";

    private final BlockingQueue<Vote> received = new LinkedBlockingQueue<>();
    private final List<Socket> clients = new ArrayList<>();
    private VoteServer server;

    @AfterEach
    void tearDown() {
        for (Socket client : clients) {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            server.stop();
        }
    }

    private void start(VoteServer.Limits limits, KeyPair keys, ReplayGuard replays) throws IOException {
        server = new VoteServer(Logger.getAnonymousLogger(), "127.0.0.1", 0,
                keys == null ? null : keys.getPrivate(), service -> TOKEN, received::add, false, limits, replays);
        server.start();
    }

    private Socket connect() throws IOException {
        return connectFrom(null);
    }

    private Socket connectFrom(InetAddress local) throws IOException {
        Socket client = new Socket();
        clients.add(client);
        if (local != null) {
            client.bind(new InetSocketAddress(local, 0));
        }
        client.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 1000);
        client.setSoTimeout(8000);
        return client;
    }

    /** The greeting line, or null when the server closed the connection without one. */
    private static String greeting(Socket client) throws IOException {
        InputStream in = client.getInputStream();
        StringBuilder line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1 && b != '\n') {
            line.append((char) b);
        }
        return b == -1 && line.isEmpty() ? null : line.toString();
    }

    private static boolean closedByServer(Socket client) throws IOException {
        try {
            return client.getInputStream().read() == -1;
        } catch (SocketTimeoutException stillOpen) {
            return false;
        } catch (IOException reset) {
            return true;
        }
    }

    private static byte[] v2(String challenge, String service, String username, long timestamp) {
        JsonObject payload = new JsonObject();
        payload.addProperty("serviceName", service);
        payload.addProperty("username", username);
        payload.addProperty("address", "1.2.3.4");
        payload.addProperty("timestamp", timestamp);
        payload.addProperty("challenge", challenge);
        String payloadText = payload.toString();
        JsonObject envelope = new JsonObject();
        envelope.addProperty("payload", payloadText);
        envelope.addProperty("signature",
                Base64.getEncoder().encodeToString(VoteProtocol.hmac(TOKEN, payloadText)));
        byte[] body = envelope.toString().getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x73);
        out.write(0x3A);
        out.write(body.length >> 8);
        out.write(body.length & 0xFF);
        out.writeBytes(body);
        return out.toByteArray();
    }

    /** Sends a v2 vote the way a vote site does: greeting, whole packet at once, read the reply. */
    private String sendV2(Socket client, String username, long timestamp) throws IOException {
        String greeting = greeting(client);
        assertNotNull(greeting, "server closed the connection without greeting");
        String challenge = greeting.split(" ")[2];
        client.getOutputStream().write(v2(challenge, "ExampleSite.com", username, timestamp));
        client.getOutputStream().flush();
        return new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    }

    /** The next vote the server passed on, failing (not returning null) if none arrives in time. */
    private Vote awaitVote() throws InterruptedException {
        Vote vote = received.poll(5, TimeUnit.SECONDS);
        assertNotNull(vote, "no vote was received within 5 s");
        return vote;
    }

    private static long millisSince(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    @Test
    void slowDripClientIsDroppedAtTheOverallDeadline() throws Exception {
        start(new VoteServer.Limits(4, 0, 500), null, null);
        Socket client = connect();
        assertNotNull(greeting(client));
        long started = System.nanoTime();
        boolean closed = false;
        // a byte every 150 ms would keep a per-read timeout of 500 ms happy forever
        for (int i = 0; i < 40 && !closed; i++) {
            try {
                client.getOutputStream().write(0x73);
                client.getOutputStream().flush();
            } catch (IOException reset) {
                closed = true;
                break;
            }
            client.setSoTimeout(150);
            closed = closedByServer(client);
        }
        long elapsed = millisSince(started);
        assertTrue(closed, "slow client was never dropped");
        assertTrue(elapsed < 2500, "dropped only after " + elapsed + " ms (deadline 500 ms)");
    }

    @Test
    void connectionsPastThePerAddressCapAreClosedImmediately() throws Exception {
        // a long deadline, so "closed immediately" cannot be confused with "timed out"
        start(new VoteServer.Limits(8, 2, 10_000), null, null);
        Socket first = connect();
        Socket second = connect();
        assertNotNull(greeting(first));
        assertNotNull(greeting(second));

        long started = System.nanoTime();
        assertNull(greeting(connect()), "third connection from one address was served");
        assertTrue(millisSince(started) < 3000, "third connection was held instead of closed");

        // closing one frees its slot for a real vote, once the server notices the close
        first.close();
        String reply = null;
        long retryUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (reply == null && System.nanoTime() < retryUntil) {
            Socket retry = connect();
            String greeting = greeting(retry);
            if (greeting == null) {
                Thread.sleep(50);
                continue;
            }
            String challenge = greeting.split(" ")[2];
            retry.getOutputStream().write(v2(challenge, "ExampleSite.com", "Steve", 1L));
            reply = new String(retry.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        assertEquals("{\"status\":\"ok\"}", reply, "the freed slot was never given back");
        assertEquals("Steve", awaitVote().getUsername());
    }

    @Test
    void saturatedPoolClosesNewConnectionsInsteadOfQueueingThem() throws Exception {
        start(new VoteServer.Limits(2, 0, 10_000), null, null);
        assertNotNull(greeting(connect()));
        assertNotNull(greeting(connect()));
        long started = System.nanoTime();
        assertNull(greeting(connect()), "connection past the pool size was served");
        assertTrue(millisSince(started) < 3000, "saturated connection was held instead of closed");
    }

    @Test
    void twentyIdleConnectionsFromOneAddressDoNotBlockAVoteFromAnother() throws Exception {
        InetAddress other = InetAddress.getByName("127.0.0.2");
        try (Socket probe = new Socket()) {
            probe.bind(new InetSocketAddress(other, 0));
        } catch (IOException notRoutable) {
            assumeTrue(false, "127.0.0.2 is not usable on this machine");
        }
        // the idle connections must outlive the test, or it would pass by their timing out instead
        start(new VoteServer.Limits(4, 2, 10_000), null, null);
        List<Socket> idle = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            idle.add(connect());                 // idle: never sends anything
        }
        // wait until the server has dealt with all of them: two hold a worker, the rest are closed
        for (int i = 0; i < 2; i++) {
            assertNotNull(greeting(idle.get(i)), "idle connection " + i + " was not served");
        }
        for (int i = 2; i < idle.size(); i++) {
            assertNull(greeting(idle.get(i)), "idle connection " + i + " was served past the per-address cap");
        }
        long started = System.nanoTime();
        assertEquals("{\"status\":\"ok\"}", sendV2(connectFrom(other), "Alex", 2L));
        assertEquals("Alex", awaitVote().getUsername());
        assertTrue(millisSince(started) < 3000, "vote took " + millisSince(started) + " ms");
    }

    @Test
    void idleConnectionsFreeTheirWorkersAtTheDeadline() throws Exception {
        start(new VoteServer.Limits(4, 0, 400), null, null);
        for (int i = 0; i < 20; i++) {
            connect();
        }
        // past the deadline every idle connection is gone and a vote gets a worker again
        String reply = null;
        long retryUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (reply == null && System.nanoTime() < retryUntil) {
            Socket client = connect();
            String greeting = greeting(client);
            if (greeting == null) {              // still saturated
                Thread.sleep(50);
                continue;
            }
            String challenge = greeting.split(" ")[2];
            client.getOutputStream().write(v2(challenge, "ExampleSite.com", "Alex", 3L));
            reply = new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        assertEquals("{\"status\":\"ok\"}", reply, "workers were never freed");
        awaitVote();
    }

    @Test
    void stopClosesConnectionsStillBeingHandled() throws Exception {
        start(new VoteServer.Limits(4, 0, 30_000), null, null);
        Socket client = connect();
        assertNotNull(greeting(client));
        server.stop();
        long started = System.nanoTime();
        try {
            assertEquals(-1, client.getInputStream().read(), "server sent data after stop");
        } catch (SocketTimeoutException stillOpen) {
            fail("connection was left open after stop()");
        } catch (IOException reset) {
            // closed: fine
        }
        assertTrue(millisSince(started) < 3000, "connection closed only after " + millisSince(started) + " ms");
    }

    @Test
    void replayedV1VoteIsIgnored() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        start(new VoteServer.Limits(4, 0, 5000), keys, new ReplayGuard(600_000, 100));

        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, keys.getPublic());
        byte[] packet = cipher.doFinal(("VOTE\nExampleSite.com\nSteve\n1.2.3.4\n"
                + System.currentTimeMillis() / 1000 + "\n").getBytes(StandardCharsets.UTF_8));

        for (int i = 0; i < 3; i++) {
            try (Socket client = connect()) {
                assertNotNull(greeting(client));
                client.getOutputStream().write(packet);
                client.getOutputStream().flush();
                client.shutdownOutput();
                client.getInputStream().readAllBytes();   // the server closes once it has handled it
            }
        }
        // each connection is fully handled before the next starts, so the queue already holds every vote
        awaitVote();
        assertNull(received.poll(500, TimeUnit.MILLISECONDS), "a replayed v1 vote was counted twice");
    }

    @Test
    void sameV2VoteResentOnANewChallengeCountsOnce() throws Exception {
        start(new VoteServer.Limits(4, 0, 5000), null, new ReplayGuard(600_000, 100));
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Steve", 1700000000000L));
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Steve", 1700000000000L));
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Steve", 1700000000001L));
        awaitVote();
        awaitVote();
        assertNull(received.poll(500, TimeUnit.MILLISECONDS), "a resent v2 vote was counted twice");
    }

    private static KeyPair rsaKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static byte[] v1(KeyPair keys, String username, String timestamp) throws Exception {
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, keys.getPublic());
        return cipher.doFinal(("VOTE\nExampleSite.com\n" + username + "\n1.2.3.4\n" + timestamp + "\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    /** Sends raw bytes after the greeting and waits for the server to finish with the connection. */
    private void sendRaw(byte[] packet) throws IOException {
        try (Socket client = connect()) {
            assertNotNull(greeting(client));
            client.getOutputStream().write(packet);
            client.getOutputStream().flush();
            client.shutdownOutput();
            client.getInputStream().readAllBytes();
        }
    }

    @Test
    void oldCapturedV1VoteIsRefusedByAFreshGuard() throws Exception {
        // a fresh guard is what a restart used to leave behind
        KeyPair keys = rsaKeys();
        start(new VoteServer.Limits(4, 0, 5000), keys, new ReplayGuard(600_000, 100));
        sendRaw(v1(keys, "Steve", "1700000000"));
        sendRaw(v1(keys, "Alex", String.valueOf(System.currentTimeMillis() / 1000)));
        assertEquals("Alex", awaitVote().getUsername());
        assertNull(received.poll(300, TimeUnit.MILLISECONDS), "a v1 vote from 2023 was counted");
    }

    @Test
    void v1VotesWithoutATimestampCountOncePerCooldown() throws Exception {
        KeyPair keys = rsaKeys();
        start(new VoteServer.Limits(4, 0, 5000), keys, new ReplayGuard(600_000, 600_000, 100));
        byte[] packet = v1(keys, "Steve", "0");
        sendRaw(packet);
        sendRaw(packet);
        sendRaw(v1(keys, "Alex", "0"));
        assertEquals("Steve", awaitVote().getUsername());
        assertEquals("Alex", awaitVote().getUsername());
        assertNull(received.poll(300, TimeUnit.MILLISECONDS), "a timestamp-less v1 vote was replayed");
    }

    @Test
    void anAddressOverItsRateIsClosedBeforeTheGreeting() throws Exception {
        start(new VoteServer.Limits(8, 0, 5000, 3, 0, null), null, null);
        for (int i = 0; i < 3; i++) {
            assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Steve", i));
        }
        for (int i = 0; i < 5; i++) {
            assertNull(greeting(connect()), "connection " + (i + 4) + " in one minute was served");
        }
        assertEquals(3, received.size());
    }

    // A burst past the cap waits for its turn instead of being lost: a v1 site gets no reply and never
    // sends its vote again. 1 + 2/s means the third of three votes needs about half a second.
    @Test
    void v1VotesPastTheDecryptCapAreDelayedNotDropped() throws Exception {
        KeyPair keys = rsaKeys();
        start(new VoteServer.Limits(8, 0, 20_000, 0, 2, null), keys, null);
        long started = System.nanoTime();
        for (int i = 0; i < 4; i++) {
            sendRaw(v1(keys, "Steve" + i, "0"));
        }
        for (int i = 0; i < 4; i++) {
            awaitVote();
        }
        // two at once, then one per half second; only ever slower on a busy machine
        assertTrue(millisSince(started) >= 900, "the cap did not hold: " + millisSince(started) + " ms");
    }

    @Test
    void v1VoteIsRefusedWhenNoPermitComesBeforeItsDeadlineButV2GetsThrough() throws Exception {
        KeyPair keys = rsaKeys();
        // one permit a second and a 300 ms deadline: junk takes the permit, the vote cannot wait for the next
        start(new VoteServer.Limits(8, 0, 300, 0, 1, null), keys, null);
        byte[] junk = new byte[256];
        Arrays.fill(junk, (byte) 0x41);
        byte[] vote = v1(keys, "Steve", "0");
        try (Socket first = connect(); Socket second = connect()) {
            assertNotNull(greeting(first));
            assertNotNull(greeting(second));
            first.getOutputStream().write(junk);
            assertTrue(closedByServer(first));       // handled, so the permit is gone
            second.getOutputStream().write(vote);
            assertTrue(closedByServer(second));
        }
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Alex", 5));
        assertEquals("Alex", awaitVote().getUsername());
        assertTrue(received.isEmpty(), "a v1 vote was decrypted without a permit");
    }

    @Test
    void onlyListedAddressesGetAGreeting() throws Exception {
        List<String> invalid = new ArrayList<>();
        start(new VoteServer.Limits(4, 0, 5000, 0, 0,
                AddressRules.AllowList.parse(List.of("203.0.113.0/24"), invalid::add)), null, null);
        assertNull(greeting(connect()));
        server.stop();
        start(new VoteServer.Limits(4, 0, 5000, 0, 0,
                AddressRules.AllowList.parse(List.of("203.0.113.0/24", "127.0.0.0/8"), invalid::add)), null, null);
        assertEquals("{\"status\":\"ok\"}", sendV2(connect(), "Steve", 1));
        assertTrue(invalid.isEmpty());
    }
}
