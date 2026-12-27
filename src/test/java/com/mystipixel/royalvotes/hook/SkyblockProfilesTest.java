package com.mystipixel.royalvotes.hook;

import com.mystipixel.royalcommon.storage.MainThread;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.ProfileAnswer;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.testing.PretendSkyblock;
import com.mystipixel.royalvotes.hook.SkyblockProfiles.Payout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkyblockProfilesTest {

    @TempDir
    Path plugins;

    private final UUID player = UUID.randomUUID();

    private SkyblockProfiles start(PretendSkyblock skyblock) throws Exception {
        File folder = plugins.resolve("RoyalVotes").toFile();
        assertTrue(folder.isDirectory() || folder.mkdirs());
        ProfileScope scope = ProfileScope.builder(folder, Logger.getAnonymousLogger()).skyblock(skyblock)
                .mainThread(MainThread.direct()).build();
        scope.start();
        return new SkyblockProfiles(scope);
    }

    @Test
    void withoutRoyalSkyblockEverybodyIsPaid() throws Exception {
        SkyblockProfiles profiles = start(new PretendSkyblock(Skyblock.State.ABSENT));

        assertEquals(Payout.NOW, profiles.payout(player));
        assertNull(profiles.profile(player));
        assertFalse(profiles.inUse());
        assertNull(profiles.closed());
    }

    @Test
    void waitsForAProfile() throws Exception {
        PretendSkyblock skyblock = new PretendSkyblock();
        SkyblockProfiles profiles = start(skyblock);
        UUID solo = skyblock.create(player, "solo");

        skyblock.startJoining(player);
        assertEquals(Payout.LATER, profiles.payout(player));
        assertNull(profiles.profile(player));
        skyblock.join(player, solo);
        assertEquals(solo.toString(), profiles.profile(player));
        assertEquals(Payout.NOW, profiles.payout(player));
        skyblock.changeServer(player);
        assertEquals(Payout.LATER, profiles.payout(player), "their inventory has left already");
        assertNull(profiles.closed(), "that passes by itself");
    }

    @Test
    void ironmanIsPaidUnlessVotesAreBlocked() throws Exception {
        PretendSkyblock skyblock = new PretendSkyblock();
        SkyblockProfiles profiles = start(skyblock);
        skyblock.join(player, skyblock.create(player, "ironman"));
        assertEquals(Payout.NOW, profiles.payout(player));

        skyblock.block("ironman", SkyblockProfiles.FEATURE);
        assertEquals(Payout.BLOCKED, profiles.payout(player));
        skyblock.switchTo(player, skyblock.create(player, "solo"));
        assertEquals(Payout.NOW, profiles.payout(player));
    }

    @Test
    void waitsWhileRoyalSkyblockIsNotRunning() throws Exception {
        for (Skyblock.State state : List.of(Skyblock.State.OFF, Skyblock.State.TOO_OLD)) {
            SkyblockProfiles profiles = start(new PretendSkyblock(state));
            assertEquals(Payout.LATER, profiles.payout(player), state.name());
            assertTrue(profiles.inUse());
        }
    }

    @Test
    void waitsWhenRoyalSkyblockIsMissingUntilStaffConfirm() throws Exception {
        PretendSkyblock skyblock = new PretendSkyblock();
        SkyblockProfiles before = start(skyblock);
        skyblock.join(player, skyblock.create(player, "solo"));
        assertEquals(Payout.NOW, before.payout(player));
        assertFalse(before.confirmRemoval("console"), "it is still there");

        SkyblockProfiles missing = start(new PretendSkyblock(Skyblock.State.ABSENT));
        assertEquals(Payout.LATER, missing.payout(player));
        assertEquals(ProfileAnswer.Reason.SKYBLOCK_MISSING, missing.closed());
        assertTrue(missing.confirmRemoval("console"));

        assertEquals(Payout.NOW, start(new PretendSkyblock(Skyblock.State.ABSENT)).payout(player));
    }

    @Test
    void aBlockedPlayerIsToldOnceUntilTheyAreReleased() throws Exception {
        SkyblockProfiles profiles = start(new PretendSkyblock());

        assertFalse(profiles.isHeld(player));
        profiles.hold(player);
        assertTrue(profiles.isHeld(player));
        assertEquals(List.of(player), profiles.held());
        assertTrue(profiles.firstTimeBlocked(player));
        assertFalse(profiles.firstTimeBlocked(player));
        assertTrue(profiles.release(player));
        assertFalse(profiles.release(player));
        assertTrue(profiles.held().isEmpty());
        assertTrue(profiles.firstTimeBlocked(player));
    }
}
