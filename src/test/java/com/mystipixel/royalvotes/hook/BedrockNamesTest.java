package com.mystipixel.royalvotes.hook;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockNamesTest {

    private final BedrockNames dot = new BedrockNames(".");

    private static Predicate<String> known(String... names) {
        return Set.of(names)::contains;
    }

    @Test
    void aPlainNameFindsTheBedrockPlayerTheServerKnows() {
        assertEquals(".Steve", dot.resolve("Steve", known(".Steve")));
        assertEquals(".Steve", dot.resolve(".Steve", known()));
    }

    @Test
    void aJavaPlayerKeepsTheirName() {
        assertEquals("Steve", dot.resolve("Steve", known("Steve", ".Steve")));
        assertEquals("Steve", dot.resolve("Steve", known("Steve")));
        assertFalse(dot.isFor("steve", ".Steve", known("steve")));
    }

    @Test
    void aNameNobodyHasWaitsForEitherPlayer() {
        assertEquals("Steve", dot.resolve("Steve", known()));
        assertTrue(dot.isFor("steve", ".Steve", known()));
        assertFalse(dot.isFor("steve", ".Alex", known()));
        assertFalse(dot.isFor("steve", "Steve", known()));
    }

    @Test
    void gamertagsWithSpacesAndLongOnesAreWrittenAsFloodgateDoes() {
        assertEquals(".Some_Name", dot.resolve("Some Name", known()));
        assertEquals(".Sixteen_Letters", dot.resolve("Sixteen_LettersX", known(".Sixteen_Letters")));
        assertTrue(dot.isFor("sixteen_lettersx", ".Sixteen_Letters", known()));
    }

    @Test
    void withoutAPrefixNothingChanges() {
        assertEquals("Steve", BedrockNames.OFF.resolve("Steve", known(".Steve")));
        assertEquals("Some Name", BedrockNames.OFF.resolve("Some Name", known()));
        assertFalse(BedrockNames.OFF.valid("Some Name"));
        assertTrue(BedrockNames.OFF.valid(".Steve"));
        assertTrue(BedrockNames.OFF.valid("*Steve"));
        assertFalse(BedrockNames.OFF.isFor("steve", ".Steve", known()));
    }

    @Test
    void anotherPrefixIsAllowedButNothingElseIs() {
        BedrockNames own = new BedrockNames("BE-");
        assertTrue(own.valid("BE-Steve"));
        assertEquals("BE-Steve", own.resolve("Steve", known("BE-Steve")));
        assertFalse(own.valid("X-Steve"));
        assertFalse(own.valid("BE-Ste ve"));
        assertFalse(own.valid("BE-"));
    }
}
