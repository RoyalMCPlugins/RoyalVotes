package com.mystipixel.royalvotes.net;

import com.vexsoftware.votifier.model.Vote;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelfTestTest {

    private final SelfTest test = new SelfTest();
    private final List<Vote> counted = new CopyOnWriteArrayList<>();
    private VoteServer server;

    private int start(KeyPair keys, AddressRules.AllowList allowed) throws IOException {
        server = new VoteServer(Logger.getAnonymousLogger(), "0.0.0.0", 0, keys == null ? null : keys.getPrivate(),
                service -> "secret", vote -> {
                    if (!test.isTestVote(vote)) {
                        counted.add(vote);
                    }
                }, false, new VoteServer.Limits(4, 4, 2000, 0, 0, allowed), null);
        server.start();
        return server.localPort();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void bothProtocolsArriveAndNothingIsCounted() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        int port = start(keys, null);
        assertNull(test.v2("0.0.0.0", port, "default", "secret"));
        assertNull(test.v1("0.0.0.0", port, "RoyalVotes", keys.getPublic()));
        assertTrue(counted.isEmpty());
    }

    @Test
    void theReasonForARefusalIsReported() throws Exception {
        int port = start(null, null);
        String problem = test.v2("127.0.0.1", port, "default", "wrong");
        assertNotNull(problem);
        assertTrue(problem.contains("wrong token"), problem);
        server.stop();
        assertNotNull(test.v2("127.0.0.1", port, "default", "secret"));
    }

    @Test
    void anAllowListWithoutThisMachineIsReported() throws Exception {
        int port = start(null, AddressRules.AllowList.parse(List.of("203.0.113.7"), entry -> { }));
        assertEquals("the listener closed the connection; is this machine missing from listener.allowed-addresses?",
                test.v2("127.0.0.1", port, "default", "secret"));
    }

    @Test
    void aStrangerCannotPassAVoteOffAsATest() {
        assertFalse(test.isTestVote(new Vote("Site", "~0123456789abcdef", "", "1")));
        assertFalse(test.isTestVote(new Vote("Site", "Steve", "", "1")));
    }
}
