package com.mystipixel.royalvotes.net;

import com.google.common.net.InetAddresses;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/** Which addresses may connect, and which addresses count as one sender for the per-address limits. */
public final class AddressRules {

    private static final int IPV6_SENDER_PREFIX = 64;

    private AddressRules() {
    }

    /**
     * The address the limits count against. One IPv6 customer normally holds a whole /64, so limiting
     * single IPv6 addresses would limit nothing; the /64 is counted as one sender instead.
     */
    public static InetAddress sender(InetAddress address) {
        if (!(address instanceof Inet6Address)) {
            return address;
        }
        try {
            return InetAddress.getByAddress(masked(address.getAddress(), IPV6_SENDER_PREFIX));
        } catch (UnknownHostException impossible) {
            return address;
        }
    }

    private static byte[] masked(byte[] bytes, int prefix) {
        byte[] result = bytes.clone();
        for (int bit = prefix; bit < result.length * 8; bit++) {
            result[bit / 8] &= (byte) ~(0x80 >> (bit % 8));
        }
        return result;
    }

    /** Addresses and CIDR ranges that may connect. */
    public static final class AllowList {

        private record Range(byte[] network, int prefix) {
            boolean contains(byte[] address) {
                if (address.length != network.length) {
                    return false;
                }
                for (int bit = 0; bit < prefix; bit++) {
                    int mask = 0x80 >> (bit % 8);
                    if ((address[bit / 8] & mask) != (network[bit / 8] & mask)) {
                        return false;
                    }
                }
                return true;
            }
        }

        private final List<Range> ranges;

        private AllowList(List<Range> ranges) {
            this.ranges = List.copyOf(ranges);
        }

        /**
         * Parse entries such as {@code 203.0.113.7}, {@code 203.0.113.0/24} or {@code 2001:db8::/32}.
         * Host names are not looked up. An entry that cannot be read is reported and skipped, which
         * leaves the list stricter, never wider.
         *
         * @return null for an empty list, meaning everyone may connect
         */
        public static AllowList parse(Collection<String> entries, Consumer<String> invalid) {
            if (entries == null || entries.isEmpty()) {
                return null;
            }
            List<Range> ranges = new ArrayList<>();
            for (String raw : entries) {
                String entry = raw == null ? "" : raw.trim();
                try {
                    int slash = entry.indexOf('/');
                    byte[] address = InetAddresses.forString(slash < 0 ? entry : entry.substring(0, slash))
                            .getAddress();
                    int prefix = slash < 0 ? address.length * 8 : Integer.parseInt(entry.substring(slash + 1));
                    if (prefix < 0 || prefix > address.length * 8) {
                        throw new IllegalArgumentException("prefix out of range");
                    }
                    ranges.add(new Range(address, prefix));
                } catch (IllegalArgumentException unreadable) {
                    invalid.accept(entry);
                }
            }
            return new AllowList(ranges);
        }

        public boolean allows(InetAddress address) {
            byte[] bytes = address.getAddress();
            for (Range range : ranges) {
                if (range.contains(bytes)) {
                    return true;
                }
            }
            return false;
        }

        public int size() {
            return ranges.size();
        }
    }
}
