package vn.goodbyedpi.core;

/**
 * Chooses where the first client payload (TLS ClientHello or HTTP request head) is cut into
 * separate TCP segments, so DPI that inspects single segments never sees the whole host name.
 * Byte 2 matches GoodbyeDPI "-e 2 / -f 2" and tpws "--split-pos=2" used by the Windows and
 * macOS builds of this project.
 */
public final class Splitter {
    public static final int MODE_COMPATIBLE = 0;
    public static final int MODE_STRONG = 1;
    static final int FIRST_CUT = 2;
    static final int[] NONE = new int[0];

    private Splitter() {}

    /**
     * Returns increasing cut offsets strictly inside (0, len), or an empty array when the payload
     * is neither a TLS handshake nor an HTTP request. The strong mode also cuts in the middle of
     * the host name (TLS SNI or HTTP Host value).
     */
    public static int[] positions(byte[] data, int len, int mode) {
        int[] host;
        if (isTlsHandshake(data, len)) host = findSni(data, len);
        else if (isHttpRequest(data, len)) host = findHttpHost(data, len);
        else return NONE;
        if (len <= FIRST_CUT) return NONE;
        int middle = mode == MODE_STRONG && host != null && host[1] > 1 ? host[0] + host[1] / 2 : -1;
        if (middle > FIRST_CUT && middle < len) return new int[] {FIRST_CUT, middle};
        return new int[] {FIRST_CUT};
    }

    static boolean isTlsHandshake(byte[] b, int len) {
        return len >= 6 && b[0] == 0x16 && b[1] == 0x03 && b[5] == 0x01;
    }

    static boolean isHttpRequest(byte[] b, int len) {
        int i = 0;
        while (i < len && i < 10 && b[i] >= 'A' && b[i] <= 'Z') i++;
        return i >= 3 && i < len && b[i] == ' ';
    }

    /** Returns {offset, length} of the server_name host in a TLS ClientHello, or null. */
    public static int[] findSni(byte[] b, int len) {
        int p = 5; // TLS record header
        if (len < p + 4 || b[p] != 0x01) return null;
        p += 4 + 2 + 32; // handshake header, client_version, random
        if (p + 1 > len) return null;
        p += 1 + u8(b, p); // session_id
        if (p + 2 > len) return null;
        p += 2 + u16(b, p); // cipher_suites
        if (p + 1 > len) return null;
        p += 1 + u8(b, p); // compression_methods
        if (p + 2 > len) return null;
        int end = Math.min(len, p + 2 + u16(b, p));
        p += 2;
        while (p + 4 <= end) {
            int type = u16(b, p);
            int size = u16(b, p + 2);
            p += 4;
            if (type == 0) { // server_name: list length(2), name type(1), name length(2), name
                if (p + 5 > end || b[p + 2] != 0) return null;
                int nameLength = u16(b, p + 3);
                int offset = p + 5;
                return nameLength > 0 && offset + nameLength <= len ? new int[] {offset, nameLength} : null;
            }
            p += size;
        }
        return null;
    }

    /** Returns {offset, length} of the Host header value in an HTTP request head, or null. */
    public static int[] findHttpHost(byte[] b, int len) {
        for (int i = 0; i + 6 <= len; i++) {
            if (b[i] == '\n' && regionMatchesIgnoreCase(b, i + 1, len, "host:")) {
                int offset = i + 6;
                while (offset < len && (b[offset] == ' ' || b[offset] == '\t')) offset++;
                int end = offset;
                while (end < len && b[end] != '\r' && b[end] != '\n') end++;
                return end > offset ? new int[] {offset, end - offset} : null;
            }
        }
        return null;
    }

    private static boolean regionMatchesIgnoreCase(byte[] b, int offset, int len, String ascii) {
        if (offset + ascii.length() > len) return false;
        for (int i = 0; i < ascii.length(); i++) {
            if (Character.toLowerCase((char) b[offset + i]) != ascii.charAt(i)) return false;
        }
        return true;
    }

    static int u8(byte[] b, int p) {
        return b[p] & 0xFF;
    }

    static int u16(byte[] b, int p) {
        return (b[p] & 0xFF) << 8 | (b[p + 1] & 0xFF);
    }
}
