package com.mystipixel.royalvotes.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.vexsoftware.votifier.model.Vote;

import javax.crypto.Cipher;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Sends votes to this server's own listener the way a vote site does, to show that the listener takes them.
 * The votes carry a name no player can have, and {@link #isTestVote} picks them out before they count.
 */
public final class SelfTest {

    private static final int TIMEOUT_MILLIS = 5000;
    // not a character of any player name, so a test vote that slips through is still refused
    private static final String MARK = "~";
    private static final String CLOSED = "the listener closed the connection; is this machine missing from"
            + " listener.allowed-addresses?";

    private final Map<String, CountDownLatch> expected = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /** Whether the listener has just received one of this test's own votes. Any thread. */
    public boolean isTestVote(Vote vote) {
        if (vote.getUsername() == null || !vote.getUsername().startsWith(MARK)) {
            return false;
        }
        CountDownLatch waiting = expected.remove(vote.getUsername());
        if (waiting == null) {
            return false;
        }
        waiting.countDown();
        return true;
    }

    /**
     * Send a v2 vote. Blocks for up to a few seconds, so not on the main thread.
     *
     * @return null when it arrived, otherwise what went wrong
     */
    public String v2(String host, int port, String service, String token) {
        return send(host, port, (name, challenge) -> {
            JsonObject payload = new JsonObject();
            payload.addProperty("serviceName", service);
            payload.addProperty("username", name);
            payload.addProperty("address", "127.0.0.1");
            payload.addProperty("timestamp", System.currentTimeMillis());
            payload.addProperty("challenge", challenge);
            String signed = payload.toString();
            JsonObject envelope = new JsonObject();
            envelope.addProperty("payload", signed);
            envelope.addProperty("signature",
                    Base64.getEncoder().encodeToString(VoteProtocol.hmac(token, signed)));
            byte[] body = envelope.toString().getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            packet.write(0x73);
            packet.write(0x3A);
            packet.write(body.length >> 8);
            packet.write(body.length);
            packet.writeBytes(body);
            return packet.toByteArray();
        });
    }

    /** As {@link #v2}, with a v1 vote encrypted for {@code key}. */
    public String v1(String host, int port, String service, PublicKey key) {
        return send(host, port, (name, challenge) -> {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            return cipher.doFinal(("VOTE\n" + service + "\n" + name + "\n127.0.0.1\n"
                    + System.currentTimeMillis() / 1000 + "\n").getBytes(StandardCharsets.UTF_8));
        });
    }

    private interface Packet {
        byte[] build(String name, String challenge) throws GeneralSecurityException;
    }

    private String send(String host, int port, Packet packet) {
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        String name = MARK + HexFormat.of().formatHex(nonce);
        CountDownLatch arrived = new CountDownLatch(1);
        expected.put(name, arrived);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(reachable(host), port), TIMEOUT_MILLIS);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.UTF_8));
            String greeting = in.readLine();
            if (greeting == null || !greeting.startsWith("VOTIFIER 2 ")) {
                return greeting == null ? CLOSED : "something else answers on this port";
            }
            socket.getOutputStream().write(packet.build(name, greeting.substring("VOTIFIER 2 ".length()).trim()));
            socket.getOutputStream().flush();
            // v2 answers, v1 just closes
            String refused = refusal(in.readLine());
            if (refused != null) {
                return refused;
            }
            return arrived.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) ? null
                    : "the listener did not accept the vote (turn on settings.debug for the reason)";
        } catch (SocketException reset) {
            return socketProblem(reset);
        } catch (IOException | GeneralSecurityException failed) {
            return String.valueOf(failed.getMessage());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return "interrupted";
        } finally {
            expected.remove(name);
        }
    }

    private static String socketProblem(SocketException failed) {
        return failed instanceof ConnectException ? String.valueOf(failed.getMessage()) : CLOSED;
    }

    private static String refusal(String reply) {
        if (reply == null || !reply.startsWith("{")) {
            return null;
        }
        try {
            JsonObject answer = JsonParser.parseString(reply).getAsJsonObject();
            return answer.has("error") ? answer.get("error").getAsString() : null;
        } catch (JsonSyntaxException | IllegalStateException unreadable) {
            return reply;
        }
    }

    // a listener on every address is reached over loopback
    private static InetAddress reachable(String host) throws IOException {
        InetAddress address = InetAddress.getByName(host);
        return address.isAnyLocalAddress() ? InetAddress.getLoopbackAddress() : address;
    }
}
