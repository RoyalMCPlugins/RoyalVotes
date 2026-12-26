package com.mystipixel.royalvotes.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoteStoreTest {

    private static final UUID STEVE = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final String BROKEN = "party:\n  count: 3\nplayers:\n\tbroken: [\n";

    @TempDir
    Path folder;

    private VoteStore open() {
        Logger quiet = Logger.getAnonymousLogger();
        quiet.setUseParentHandlers(false);
        return new VoteStore(null, folder.toFile(), quiet);
    }

    private Path data() {
        return folder.resolve("data.yml");
    }

    private VoteStore saved(int total) {
        VoteStore store = open();
        assertEquals(VoteStore.Loaded.OK, store.load());
        PlayerStats stats = store.stats(STEVE, "Steve");
        stats.total(total);
        stats.streak(2);
        stats.bestStreak(4);
        stats.lastVoteDay(20_000);
        stats.lastVote(1_700_000_000_000L);
        store.partyCount(7);
        store.enqueue(new PendingVote("Site.com", "Alex", "1.2.3.4", 123L), 20);
        store.markDirty();
        store.saveIfDirty(false);
        return store;
    }

    private List<Path> brokenCopies() throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.filter(file -> file.getFileName().toString().startsWith("data.yml.broken-")).toList();
        }
    }

    @Test
    void savedDataLoadsBack() {
        saved(12).close();
        VoteStore store = open();
        assertEquals(VoteStore.Loaded.OK, store.load());
        PlayerStats stats = store.peek(STEVE);
        assertNotNull(stats);
        assertEquals("Steve", stats.name());
        assertEquals(12, stats.total());
        assertEquals(2, stats.streak());
        assertEquals(4, stats.bestStreak());
        assertEquals(20_000, stats.lastVoteDay());
        assertEquals(1_700_000_000_000L, stats.lastVote());
        assertEquals(7, store.partyCount());
        assertEquals(List.of(new PendingVote("Site.com", "Alex", "1.2.3.4", 123L)), store.queued("alex"));
    }

    @Test
    void noFileIsAnEmptyStore() {
        VoteStore store = open();
        assertEquals(VoteStore.Loaded.OK, store.load());
        assertNull(store.peek(STEVE));
    }

    @Test
    void brokenFileWithoutABackupIsLeftAloneAndNeverOverwritten() throws IOException {
        Files.writeString(data(), BROKEN);
        VoteStore store = open();
        assertEquals(VoteStore.Loaded.UNREADABLE, store.load());

        // what used to happen next: the first vote saved an empty store over the file
        store.stats(STEVE, "Steve").total(1);
        store.markDirty();
        store.saveIfDirty(false);
        boolean[] written = {true};
        store.saveThen(saved -> written[0] = saved);
        store.close();

        assertFalse(written[0], "saveThen reported a write to a store that must not save");
        assertEquals(BROKEN, Files.readString(data()));
    }

    @Test
    void brokenFileFallsBackToThePreviousSave() throws IOException {
        VoteStore first = saved(12);
        first.stats(STEVE, "Steve").total(13);
        first.markDirty();
        first.saveIfDirty(false);                 // data.yml: 13, data.yml.bak: 12
        first.close();
        Files.writeString(data(), BROKEN);

        VoteStore store = open();
        assertEquals(VoteStore.Loaded.FROM_BACKUP, store.load());
        assertEquals(12, store.peek(STEVE).total());
        assertEquals(7, store.partyCount());
        assertEquals(1, store.pendingCount("Alex"));

        List<Path> kept = brokenCopies();
        assertEquals(1, kept.size(), "the unreadable file should be kept for the owner");
        assertEquals(BROKEN, Files.readString(kept.get(0)));

        // data.yml is whole again straight away, so a crash before the next vote loses nothing
        VoteStore again = open();
        assertEquals(VoteStore.Loaded.OK, again.load());
        assertEquals(12, again.peek(STEVE).total());
    }

    @Test
    void brokenFileAndBrokenBackupIsUnreadable() throws IOException {
        Files.writeString(data(), BROKEN);
        Files.writeString(folder.resolve("data.yml.bak"), BROKEN);
        VoteStore store = open();
        assertEquals(VoteStore.Loaded.UNREADABLE, store.load());
        store.partyCount(1);
        store.close();
        assertEquals(BROKEN, Files.readString(data()));
        assertTrue(brokenCopies().isEmpty());
    }

    // both are valid YAML, so parsing alone does not catch them; the next save would then have
    // copied the damaged file over the only good backup
    @Test
    void emptyOrCutOffFileFallsBackToTheBackup() throws IOException {
        VoteStore first = saved(12);
        first.stats(STEVE, "Steve").total(13);
        first.markDirty();
        first.saveIfDirty(false);
        first.close();
        String whole = Files.readString(data());
        String backup = Files.readString(folder.resolve("data.yml.bak"));
        String cut = whole.substring(0, whole.indexOf("pending:"));
        for (String damaged : new String[] {"", "\n", cut}) {
            Files.writeString(data(), damaged);
            Files.writeString(folder.resolve("data.yml.bak"), backup);
            VoteStore store = open();
            assertEquals(VoteStore.Loaded.FROM_BACKUP, store.load(), "[" + damaged + "]");
            assertEquals(12, store.peek(STEVE).total());
            assertEquals(1, store.pendingCount("Alex"));
            assertEquals(backup, Files.readString(folder.resolve("data.yml.bak")));
            store.close();
        }
    }

    @Test
    void emptyFileWithoutABackupIsNotTakenAsNoData() throws IOException {
        Files.writeString(data(), "");
        assertEquals(VoteStore.Loaded.UNREADABLE, open().load());
    }

    @Test
    void eachSaveKeepsThePreviousFileAsBackup() throws IOException {
        VoteStore store = saved(12);
        String first = Files.readString(data());
        store.stats(STEVE, "Steve").total(13);
        store.markDirty();
        store.saveIfDirty(false);
        store.close();
        assertEquals(first, Files.readString(folder.resolve("data.yml.bak")));
        assertTrue(Files.readString(data()).contains("total: 13"));
        assertFalse(Files.exists(folder.resolve("data.yml.tmp")));
    }

    @Test
    void aFailedWriteIsTriedAgainWithoutANewChange() throws IOException {
        VoteStore store = saved(12);
        store.stats(STEVE, "Steve").total(13);
        store.markDirty();

        // a directory where the temp file goes makes the write fail, like a full disk would
        File blocker = folder.resolve("data.yml.tmp").toFile();
        assertTrue(blocker.mkdir());
        store.saveIfDirty(false);
        assertTrue(Files.readString(data()).contains("total: 12"));

        assertTrue(blocker.delete());
        store.saveIfDirty(false);                 // nothing changed since; the retry alone must save it
        assertTrue(Files.readString(data()).contains("total: 13"));
        store.close();
    }

    @Test
    void aFailedWriteIsRetriedAtShutdown() throws IOException {
        VoteStore store = saved(12);
        store.stats(STEVE, "Steve").total(13);
        store.markDirty();
        File blocker = folder.resolve("data.yml.tmp").toFile();
        assertTrue(blocker.mkdir());
        store.saveIfDirty(true);
        store.saveThen(saved -> assertTrue(blocker.delete()));   // runs after the failed write
        store.close();
        assertTrue(Files.readString(data()).contains("total: 13"));
    }

    // ".steve" (Bedrock) and "_steve" (Java) used to share the key "_steve" on disk; one queue was lost
    @Test
    void bedrockAndJavaNamesThatDifferOnlyByPrefixKeepSeparateQueues() {
        VoteStore store = open();
        store.load();
        store.enqueue(new PendingVote("Site", ".steve", "", 1L), 20);
        store.enqueue(new PendingVote("Site", "_steve", "", 2L), 20);
        store.enqueue(new PendingVote("Site", "*steve", "", 3L), 20);
        store.saveIfDirty(false);
        store.close();

        VoteStore loaded = open();
        assertEquals(VoteStore.Loaded.OK, loaded.load());
        assertEquals(1, loaded.pendingCount(".steve"));
        assertEquals(1, loaded.pendingCount("_steve"));
        assertEquals(1, loaded.pendingCount("*steve"));
    }

    @Test
    void queuesWrittenByOlderVersionsStillLoad() throws IOException {
        Files.writeString(data(), """
                party:
                  count: 2
                pending:
                  _steve:
                  - service: Site
                    username: .steve
                    address: ''
                    received: 5
                """);
        VoteStore store = open();
        assertEquals(VoteStore.Loaded.OK, store.load());
        assertEquals(1, store.pendingCount(".steve"));
        assertEquals(0, store.pendingCount("_steve"));
    }

    @Test
    void sitesPeriodsPrizesAndThePartyLoadBack() {
        VoteStore store = saved(12);
        PlayerStats stats = store.peek(STEVE);
        stats.votedOn("PlanetMinecraft.com", 55L);
        stats.votes(Period.WEEK, 20_440, 3);
        stats.votes(Period.MONTH, 24_323, 9);
        store.period(Period.WEEK, 20_440);
        store.period(Period.MONTH, 24_323);
        Prize won = new Prize(Prize.Kind.WEEK, STEVE, "Steve", 1, 3, "2025-12-15", 77L);
        Prize missed = new Prize(Prize.Kind.PARTY, null, ".Alex", 0, 0, "", 78L);
        store.addPrize(won);
        store.addPrize(missed);
        store.addPartyVoter(".Alex", 10);
        store.partyPending(4);
        store.addPartyVoter("Steve", 10);
        store.close();

        VoteStore loaded = open();
        assertEquals(VoteStore.Loaded.OK, loaded.load());
        assertEquals(55L, loaded.peek(STEVE).lastVoteOn("planetminecraft.com"));
        assertEquals(3, loaded.peek(STEVE).votes(Period.WEEK, 20_440));
        assertEquals(9, loaded.peek(STEVE).votes(Period.MONTH, 24_323));
        assertEquals(20_440, loaded.period(Period.WEEK));
        assertEquals(4, loaded.partyCount());
        assertTrue(loaded.partyPending());
        assertEquals(List.of(".Alex"), loaded.startPendingParty());
        assertFalse(loaded.partyPending());
        assertTrue(loaded.hasPrize(STEVE, name -> false));
        assertFalse(loaded.hasPrize(UUID.randomUUID(), "Steve"::equalsIgnoreCase));
        assertEquals(List.of(won), loaded.takePrizes(STEVE, "Renamed"::equalsIgnoreCase));
        assertEquals(List.of(), loaded.takePrizes(STEVE, "Steve"::equalsIgnoreCase));
        assertEquals(List.of(missed), loaded.takePrizes(UUID.randomUUID(), ".alex"::equalsIgnoreCase));
        loaded.partyPending(0);
        assertEquals(List.of("Steve"), loaded.startPendingParty());
    }

    @Test
    void aFileFromBeforeTheseFeaturesLoadsWithNothingToPay() throws IOException {
        saved(12).close();
        assertFalse(Files.readString(data()).contains("prizes"));
        VoteStore store = open();
        store.load();
        assertEquals(Period.UNSET, store.period(Period.WEEK));
        assertFalse(store.partyPending());
        assertEquals(List.of(), store.standing(Period.WEEK));
    }

    @Test
    void theStandingCountsOnlyTheOpenPeriodAndPutsTheEarlierFirst() {
        VoteStore store = open();
        store.load();
        store.period(Period.WEEK, 7);
        String[] names = {"Late", "Early", "Most", "LastWeek"};
        int[] votes = {2, 2, 3, 9};
        long[] last = {200, 100, 300, 50};
        for (int i = 0; i < names.length; i++) {
            PlayerStats stats = store.stats(new UUID(0, i + 10), names[i]);
            stats.votes(Period.WEEK, i == 3 ? 0 : 7, votes[i]);
            stats.lastVote(last[i]);
        }
        assertEquals(List.of("Most", "Early", "Late"),
                store.standing(Period.WEEK).stream().map(entry -> entry.name()).toList());
    }

    @Test
    void twoSpellingsOnOnePartyListAreOnePrize() {
        VoteStore store = open();
        store.load();
        store.addPrize(new Prize(Prize.Kind.PARTY, null, "Steve", 0, 0, "", 10L));
        store.addPrize(new Prize(Prize.Kind.PARTY, null, ".Steve", 0, 0, "", 10L));
        store.addPrize(new Prize(Prize.Kind.PARTY, null, ".Steve", 0, 0, "", 20L));
        assertEquals(2, store.takePrizes(STEVE, name -> name.endsWith("Steve")).size());
        assertEquals(0, store.takePrizes(STEVE, name -> true).size());
    }

    @Test
    void onlyPartyPrizesExpire() {
        VoteStore store = open();
        store.load();
        Prize won = new Prize(Prize.Kind.MONTH, STEVE, "Steve", 1, 3, "2025-12", 10L);
        store.addPrize(won);
        store.addPrize(new Prize(Prize.Kind.PARTY, null, "Steve", 0, 0, "", 10L));
        store.expire(11L);
        assertEquals(List.of(won), store.takePrizes(STEVE, "Steve"::equalsIgnoreCase));
    }
}
