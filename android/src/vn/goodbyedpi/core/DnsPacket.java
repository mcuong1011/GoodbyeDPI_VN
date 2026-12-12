package vn.goodbyedpi.core;

import java.util.Arrays;

/** Minimal IPv4/UDP handling for DNS queries that arrive on the VPN interface. */
public final class DnsPacket {
    public final int sourceAddress;
    public final int dnsAddress;
    public final int sourcePort;
    public final byte[] query;

    private DnsPacket(int sourceAddress, int dnsAddress, int sourcePort, byte[] query) {
        this.sourceAddress = sourceAddress;
        this.dnsAddress = dnsAddress;
        this.sourcePort = sourcePort;
        this.query = query;
    }

    /** Returns the DNS query carried by an unfragmented IPv4 UDP packet to dnsAddress:53, or null. */
    public static DnsPacket parseQuery(byte[] p, int len, int dnsAddress) {
        if (len < 28 || (p[0] & 0xF0) != 0x40) return null;
        int ihl = (p[0] & 0x0F) * 4;
        int total = u16(p, 2);
        if (ihl < 20 || total > len || total < ihl + 8) return null;
        if (p[9] != 17 || (u16(p, 6) & 0x3FFF) != 0) return null; // UDP, not a fragment
        if (i32(p, 16) != dnsAddress || u16(p, ihl + 2) != 53) return null;
        int udpLength = u16(p, ihl + 4);
        if (udpLength < 8 || ihl + udpLength > total) return null;
        return new DnsPacket(i32(p, 12), dnsAddress, u16(p, ihl), Arrays.copyOfRange(p, ihl + 8, ihl + udpLength));
    }

    /** Builds the IPv4/UDP packet that carries {@code answer} back to the querying socket. */
    public byte[] reply(byte[] answer, int len) {
        int total = 28 + len;
        byte[] p = new byte[total];
        p[0] = 0x45;
        put16(p, 2, total);
        put16(p, 6, 0x4000); // don't fragment
        p[8] = 64;
        p[9] = 17;
        put32(p, 12, dnsAddress);
        put32(p, 16, sourceAddress);
        put16(p, 10, checksum(p, 0, 20, 0));
        put16(p, 20, 53);
        put16(p, 22, sourcePort);
        put16(p, 24, 8 + len);
        System.arraycopy(answer, 0, p, 28, len);
        long pseudo = (dnsAddress >>> 16) + (dnsAddress & 0xFFFF) + (sourceAddress >>> 16)
                + (sourceAddress & 0xFFFF) + 17 + 8 + len;
        int udp = checksum(p, 20, 8 + len, pseudo);
        put16(p, 26, udp == 0 ? 0xFFFF : udp);
        return p;
    }

    /** Parses a dotted IPv4 literal into a big-endian int. */
    public static int ipv4(String dotted) {
        String[] parts = dotted.split("\\.");
        if (parts.length != 4) throw new IllegalArgumentException(dotted);
        int value = 0;
        for (String part : parts) {
            int octet = Integer.parseInt(part);
            if (octet < 0 || octet > 255) throw new IllegalArgumentException(dotted);
            value = value << 8 | octet;
        }
        return value;
    }

    static int checksum(byte[] p, int offset, int len, long initial) {
        long sum = initial;
        for (int i = 0; i + 1 < len; i += 2) sum += u16(p, offset + i);
        if ((len & 1) != 0) sum += (p[offset + len - 1] & 0xFF) << 8;
        while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
        return (int) (~sum & 0xFFFF);
    }

    static int u16(byte[] p, int i) {
        return (p[i] & 0xFF) << 8 | (p[i + 1] & 0xFF);
    }

    static int i32(byte[] p, int i) {
        return u16(p, i) << 16 | u16(p, i + 2);
    }

    static void put16(byte[] p, int i, int v) {
        p[i] = (byte) (v >>> 8);
        p[i + 1] = (byte) v;
    }

    static void put32(byte[] p, int i, int v) {
        put16(p, i, v >>> 16);
        put16(p, i + 2, v);
    }
}
