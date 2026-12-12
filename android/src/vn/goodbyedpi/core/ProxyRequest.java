package vn.goodbyedpi.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** A request received by the local proxy: CONNECT host:port, or an absolute-form http:// URL. */
final class ProxyRequest {
    final String method;
    final String version;
    final List<String> headers;
    final boolean tunnel;
    final String host;
    final int port;
    /** Origin-form path for plain HTTP requests; null for CONNECT. */
    final String path;

    private ProxyRequest(String method, String version, List<String> headers, boolean tunnel,
                         String host, int port, String path) {
        this.method = method;
        this.version = version;
        this.headers = headers;
        this.tunnel = tunnel;
        this.host = host;
        this.port = port;
        this.path = path;
    }

    static ProxyRequest parse(byte[] buf, int headLength) throws IOException {
        String[] lines = new String(buf, 0, headLength, StandardCharsets.ISO_8859_1).split("\r\n");
        String[] parts = lines[0].split(" ");
        if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) throw new IOException("Bad request line");
        List<String> headers = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            if (!lines[i].isEmpty()) headers.add(lines[i]);
        }
        String method = parts[0];
        String target = parts[1];
        if (method.equals("CONNECT")) {
            String[] authority = parseAuthority(target, 443);
            return new ProxyRequest(method, parts[2], headers, true, authority[0], Integer.parseInt(authority[1]), null);
        }
        if (!target.regionMatches(true, 0, "http://", 0, 7)) throw new IOException("Only absolute http:// URLs are proxied");
        String rest = target.substring(7);
        int end = firstOf(rest, "/?#");
        String authority = end < 0 ? rest : rest.substring(0, end);
        authority = authority.substring(authority.lastIndexOf('@') + 1);
        String path = end < 0 ? "/" : rest.substring(end);
        int hash = path.indexOf('#');
        if (hash >= 0) path = path.substring(0, hash);
        if (!path.startsWith("/")) path = "/" + path;
        String[] parsed = parseAuthority(authority, 80);
        return new ProxyRequest(method, parts[2], headers, false, parsed[0], Integer.parseInt(parsed[1]), path);
    }

    /** Splits "host", "host:port" or "[v6]:port" into {host, port}. */
    static String[] parseAuthority(String authority, int defaultPort) throws IOException {
        String host;
        String port = null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) throw new IOException("Bad IPv6 authority");
            host = authority.substring(1, close);
            String rest = authority.substring(close + 1);
            if (rest.startsWith(":")) port = rest.substring(1);
            else if (!rest.isEmpty()) throw new IOException("Bad authority");
        } else {
            int colon = authority.indexOf(':');
            if (colon != authority.lastIndexOf(':')) throw new IOException("IPv6 address must use brackets");
            host = colon < 0 ? authority : authority.substring(0, colon);
            if (colon >= 0) port = authority.substring(colon + 1);
        }
        int number = defaultPort;
        if (port != null) {
            try {
                number = Integer.parseInt(port);
            } catch (NumberFormatException e) {
                throw new IOException("Bad port");
            }
        }
        if (host.isEmpty() || number < 1 || number > 65535) throw new IOException("Bad authority");
        return new String[] {host, Integer.toString(number)};
    }

    /**
     * Rewrites an absolute-form proxy request to the origin-form a web server expects. Proxy
     * headers are dropped and "Connection: close" keeps one request per upstream connection, so
     * a reused client connection can never reach the wrong host. With {@code tricks} the Host
     * header is written as "hoSt:value" (GoodbyeDPI -r and -s).
     */
    byte[] originHead(boolean tricks) {
        String hostValue = null;
        boolean upgrade = false;
        StringBuilder rest = new StringBuilder();
        for (String header : headers) {
            int colon = header.indexOf(':');
            if (colon <= 0) continue;
            String name = header.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = header.substring(colon + 1).trim();
            switch (name) {
                case "host":
                    if (hostValue == null) hostValue = value;
                    break;
                case "connection":
                    if (value.toLowerCase(Locale.ROOT).contains("upgrade")) upgrade = true;
                    break;
                case "proxy-connection":
                case "proxy-authorization":
                case "keep-alive":
                    break;
                default:
                    rest.append(header).append("\r\n");
            }
        }
        if (hostValue == null) {
            String h = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
            hostValue = port == 80 ? h : h + ":" + port;
        }
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(path).append(' ').append(version).append("\r\n");
        head.append(tricks ? "hoSt:" : "Host: ").append(hostValue).append("\r\n");
        head.append(rest);
        head.append(upgrade ? "Connection: Upgrade\r\n" : "Connection: close\r\n");
        head.append("\r\n");
        return head.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static int firstOf(String s, String chars) {
        int best = -1;
        for (int i = 0; i < chars.length(); i++) {
            int index = s.indexOf(chars.charAt(i));
            if (index >= 0 && (best < 0 || index < best)) best = index;
        }
        return best;
    }
}
