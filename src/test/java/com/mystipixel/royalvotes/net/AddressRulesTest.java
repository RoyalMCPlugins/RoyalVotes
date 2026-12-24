package com.mystipixel.royalvotes.net;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AddressRulesTest {

    private static InetAddress ip(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }

    @Test
    void ipv4AddressesAreTheirOwnSender() throws Exception {
        assertEquals(ip("203.0.113.7"), AddressRules.sender(ip("203.0.113.7")));
        assertNotEquals(AddressRules.sender(ip("203.0.113.7")), AddressRules.sender(ip("203.0.113.8")));
    }

    @Test
    void ipv6AddressesInOneSlash64AreOneSender() throws Exception {
        InetAddress first = AddressRules.sender(ip("2001:db8:1:2:aaaa:bbbb:cccc:dddd"));
        assertEquals(ip("2001:db8:1:2::"), first);
        assertEquals(first, AddressRules.sender(ip("2001:db8:1:2::1")));
        assertNotEquals(first, AddressRules.sender(ip("2001:db8:1:3::1")));
    }

    @Test
    void anEmptyListMeansEveryone() {
        assertNull(AddressRules.AllowList.parse(List.of(), entry -> { }));
        assertNull(AddressRules.AllowList.parse(null, entry -> { }));
    }

    @Test
    void addressesAndRangesMatch() throws Exception {
        List<String> invalid = new ArrayList<>();
        AddressRules.AllowList list = AddressRules.AllowList.parse(
                List.of("203.0.113.7", " 198.51.100.0/24 ", "2001:db8::/32", "10.0.0.0/7"), invalid::add);
        assertTrue(invalid.isEmpty(), invalid.toString());
        assertTrue(list.allows(ip("203.0.113.7")));
        assertFalse(list.allows(ip("203.0.113.8")));
        assertTrue(list.allows(ip("198.51.100.255")));
        assertFalse(list.allows(ip("198.51.101.0")));
        assertTrue(list.allows(ip("2001:db8:ffff::1")));
        assertFalse(list.allows(ip("2001:db9::1")));
        assertTrue(list.allows(ip("11.255.255.255")));
        assertFalse(list.allows(ip("12.0.0.0")));
    }

    // a typo must leave the list stricter, never open the port to everyone
    @Test
    void unreadableEntriesAreReportedAndAllowNobody() throws Exception {
        List<String> invalid = new ArrayList<>();
        AddressRules.AllowList list = AddressRules.AllowList.parse(
                List.of("example.com", "203.0.113.0/33", "203.0.113.0/x", "", "300.1.1.1"), invalid::add);
        assertEquals(5, invalid.size());
        assertEquals(0, list.size());
        assertFalse(list.allows(ip("203.0.113.7")));
        assertFalse(list.allows(ip("127.0.0.1")));
    }

    @Test
    void aZeroPrefixAllowsThatWholeFamilyOnly() throws Exception {
        AddressRules.AllowList list = AddressRules.AllowList.parse(List.of("0.0.0.0/0"), entry -> { });
        assertTrue(list.allows(ip("8.8.8.8")));
        assertFalse(list.allows(ip("2001:db8::1")));
    }
}
