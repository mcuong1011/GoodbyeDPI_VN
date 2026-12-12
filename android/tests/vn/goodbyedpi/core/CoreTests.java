package vn.goodbyedpi.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

/** Dependency-free tests for the platform-independent core. Run by android/build.sh. */
public final class CoreTests {
    private static int passed;
    private static final List<String> failures = new ArrayList<>();
    private static final HostList STEAM = HostList.parse(
            "steampowered.com\nsteamcommunity.com\n# comment\n\nsteamcdn-a.akamaihd.net\n");

    public static void main(String[] args) throws Exception {
        run("host list matches domains and subdomains", CoreTests::hostList);
        run("SNI is found in a real ClientHello", CoreTests::sni);
        run("split positions per mode", CoreTests::positions);
        run("HTTP Host value is found", CoreTests::httpHost);
        run("authority parsing", CoreTests::authority);
        run("absolute-form request becomes origin-form", CoreTests::originHead);
        run("DNS query parse and reply checksums", CoreTests::dns);
        run("CONNECT splits the ClientHello into segments", CoreTests::connectSplit);
        run("CONNECT to a host outside the list is not split", CoreTests::connectNoSplit);
        run("CONNECT relays server-first protocols", CoreTests::serverFirst);
        run("plain HTTP is rewritten and split", CoreTests::plainHttp);
        run("errors: 400 for relative URL, 502 for closed port", CoreTests::errors);
        run("POST head in pieces with body is forwarded", CoreTests::postWithBody);
        run("6 MB each way under backpressure arrives intact", CoreTests::bulkTransfer);
        run("150 idle tunnels need no extra threads", CoreTests::manyIdleConnections);
        System.out.println(passed + " passed, " + failures.size() + " failed");
        for (String f : failures) System.out.println("FAIL " + f);
        System.exit(failures.isEmpty() ? 0 : 1);
    }

    interface Test {
        void run() throws Exception;
    }

    private static void run(String name, Test test) {
        try {
            test.run();
            passed++;
            System.out.println("ok   " + name);
        } catch (Throwable t) {
            failures.add(name + ": " + t);
            System.out.println("FAIL " + name + ": " + t);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void hostList() {
        check(STEAM.size() == 3, "size " + STEAM.size());
        check(STEAM.matches("store.steampowered.com"), "subdomain");
        check(STEAM.matches("steampowered.com"), "exact");
        check(STEAM.matches("STEAMCOMMUNITY.COM."), "case and trailing dot");
        check(STEAM.matches("steamcdn-a.akamaihd.net"), "exact CDN host");
        check(!STEAM.matches("notsteampowered.com"), "suffix without dot");
        check(!STEAM.matches("other.akamaihd.net"), "sibling of listed host");
        check(!STEAM.matches(""), "empty");
    }

    private static byte[] clientHello(String host) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, null, null);
        SSLEngine engine = context.createSSLEngine(host, 443);
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setServerNames(Collections.singletonList(new SNIHostName(host)));
        engine.setSSLParameters(parameters);
        ByteBuffer out = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        engine.beginHandshake();
        engine.wrap(ByteBuffer.allocate(0), out);
        out.flip();
        byte[] bytes = new byte[out.remaining()];
        out.get(bytes);
        return bytes;
    }

    private static void sni() throws Exception {
        byte[] hello = clientHello("store.steampowered.com");
        int[] sni = Splitter.findSni(hello, hello.length);
        check(sni != null, "SNI not found");
        String name = new String(hello, sni[0], sni[1], StandardCharsets.US_ASCII);
        check(name.equals("store.steampowered.com"), "SNI " + name);
        check(Splitter.findSni(hello, sni[0] + 3) == null, "truncated SNI must not be reported");
        check(Splitter.findSni(hello, 20) == null, "short buffer");
    }

    private static void positions() throws Exception {
        byte[] hello = clientHello("steamcommunity.com");
        int[] sni = Splitter.findSni(hello, hello.length);
        check(Arrays.equals(Splitter.positions(hello, hello.length, Splitter.MODE_COMPATIBLE), new int[] {2}), "compatible TLS");
        check(Arrays.equals(Splitter.positions(hello, hello.length, Splitter.MODE_STRONG),
                new int[] {2, sni[0] + sni[1] / 2}), "strong TLS");
        byte[] http = "GET / HTTP/1.1\r\nhoSt:example.com\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        int[] strong = Splitter.positions(http, http.length, Splitter.MODE_STRONG);
        check(strong.length == 2 && strong[0] == 2, "strong HTTP " + Arrays.toString(strong));
        byte[] ssh = "SSH-2.0-OpenSSH\r\n".getBytes(StandardCharsets.US_ASCII);
        check(Splitter.positions(ssh, ssh.length, Splitter.MODE_STRONG).length == 0, "unknown protocol");
        check(Splitter.positions(hello, 2, Splitter.MODE_COMPATIBLE).length == 0, "too short");
    }

    private static void httpHost() {
        byte[] head = "GET / HTTP/1.1\r\nAccept: */*\r\nHost:  example.com:8080\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        int[] host = Splitter.findHttpHost(head, head.length);
        check(host != null, "Host not found");
        check(new String(head, host[0], host[1], StandardCharsets.US_ASCII).equals("example.com:8080"), "Host value");
    }

    private static void authority() throws Exception {
        check(Arrays.equals(ProxyRequest.parseAuthority("example.com:8443", 443), new String[] {"example.com", "8443"}), "host:port");
        check(Arrays.equals(ProxyRequest.parseAuthority("example.com", 443), new String[] {"example.com", "443"}), "default port");
        check(Arrays.equals(ProxyRequest.parseAuthority("[2001:db8::1]:443", 80), new String[] {"2001:db8::1", "443"}), "IPv6");
        for (String bad : new String[] {"a:b:c", ":443", "host:0", "host:70000", "host:x", "[::1"}) {
            try {
                ProxyRequest.parseAuthority(bad, 443);
                throw new AssertionError("accepted " + bad);
            } catch (IOException expected) {
                // rejected as intended
            }
        }
    }

    private static void originHead() throws Exception {
        byte[] raw = ("GET http://user@example.com:8080/a?b=1#frag HTTP/1.1\r\nHost: example.com:8080\r\n"
                + "Proxy-Connection: keep-alive\r\nConnection: keep-alive\r\nAccept: */*\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
        ProxyRequest request = ProxyRequest.parse(raw, raw.length);
        check(!request.tunnel && request.host.equals("example.com") && request.port == 8080, "target");
        String tricked = new String(request.originHead(true), StandardCharsets.ISO_8859_1);
        check(tricked.equals("GET /a?b=1 HTTP/1.1\r\nhoSt:example.com:8080\r\nAccept: */*\r\nConnection: close\r\n\r\n"), tricked);
        String plain = new String(request.originHead(false), StandardCharsets.ISO_8859_1);
        check(plain.startsWith("GET /a?b=1 HTTP/1.1\r\nHost: example.com:8080\r\n"), plain);

        byte[] noHost = "GET http://example.com?q HTTP/1.0\r\nConnection: Upgrade\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
        String upgraded = new String(ProxyRequest.parse(noHost, noHost.length).originHead(false), StandardCharsets.ISO_8859_1);
        check(upgraded.equals("GET /?q HTTP/1.0\r\nHost: example.com\r\nConnection: Upgrade\r\n\r\n"), upgraded);
    }

    private static void dns() {
        int client = DnsPacket.ipv4("10.215.173.1");
        int resolver = DnsPacket.ipv4("10.215.173.2");
        byte[] query = {0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0, 1, 'a', 3, 'c', 'o', 'm', 0, 0, 1, 0, 1};
        byte[] packet = udpPacket(client, resolver, 40000, 53, query, 17);
        DnsPacket parsed = DnsPacket.parseQuery(packet, packet.length, resolver);
        check(parsed != null && Arrays.equals(parsed.query, query) && parsed.sourcePort == 40000, "parse");
        byte[] padded = Arrays.copyOf(packet, packet.length + 10);
        check(DnsPacket.parseQuery(padded, padded.length, resolver) != null, "trailing bytes");
        check(DnsPacket.parseQuery(packet, packet.length, client) == null, "other destination");
        check(DnsPacket.parseQuery(udpPacket(client, resolver, 40000, 53, query, 6), packet.length, resolver) == null, "TCP");
        byte[] fragment = packet.clone();
        fragment[6] = 0x20; // more fragments
        check(DnsPacket.parseQuery(fragment, fragment.length, resolver) == null, "fragment");

        byte[] answer = {0x12, 0x34, (byte) 0x81, (byte) 0x80, 0, 1, 0, 1, 0, 0, 0, 0, 7};
        byte[] reply = parsed.reply(answer, answer.length);
        check(DnsPacket.i32(reply, 12) == resolver && DnsPacket.i32(reply, 16) == client, "addresses");
        check(DnsPacket.u16(reply, 20) == 53 && DnsPacket.u16(reply, 22) == 40000, "ports");
        check(DnsPacket.checksum(reply, 0, 20, 0) == 0, "IPv4 header checksum");
        long pseudo = (resolver >>> 16) + (resolver & 0xFFFF) + (client >>> 16) + (client & 0xFFFF) + 17 + 8 + answer.length;
        check(DnsPacket.checksum(reply, 20, 8 + answer.length, pseudo) == 0, "UDP checksum");
        check(Arrays.equals(Arrays.copyOfRange(reply, 28, reply.length), answer), "payload");
    }

    private static byte[] udpPacket(int src, int dst, int srcPort, int dstPort, byte[] payload, int protocol) {
        byte[] p = new byte[28 + payload.length];
        p[0] = 0x45;
        DnsPacket.put16(p, 2, p.length);
        p[8] = 64;
        p[9] = (byte) protocol;
        DnsPacket.put32(p, 12, src);
        DnsPacket.put32(p, 16, dst);
        DnsPacket.put16(p, 10, DnsPacket.checksum(p, 0, 20, 0));
        DnsPacket.put16(p, 20, srcPort);
        DnsPacket.put16(p, 22, dstPort);
        DnsPacket.put16(p, 24, 8 + payload.length);
        System.arraycopy(payload, 0, p, 28, payload.length);
        return p;
    }

    // --- proxy integration over loopback ---

    private static DpiProxy proxy(int mode, boolean allHosts) {
        return new DpiProxy(new DpiProxy.Config(mode, allHosts, STEAM, 80), channel -> { }, message -> { });
    }

    private static ServerSocket upstreamServer() throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        server.setSoTimeout(5000);
        return server;
    }

    private static Socket client(int proxyPort) throws IOException {
        Socket socket = new Socket("127.0.0.1", proxyPort);
        socket.setSoTimeout(5000);
        return socket;
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (!out.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) break;
            out.write(b);
        }
        return out.toString("ISO-8859-1");
    }

    /** Reads until {@code total} bytes arrived and returns each read() result separately. */
    private static List<byte[]> readChunks(InputStream in, int total) throws IOException {
        List<byte[]> chunks = new ArrayList<>();
        byte[] buf = new byte[65536];
        int have = 0;
        while (have < total) {
            int n = in.read(buf);
            if (n < 0) break;
            chunks.add(Arrays.copyOf(buf, n));
            have += n;
        }
        return chunks;
    }

    private static byte[] join(List<byte[]> chunks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] c : chunks) out.write(c, 0, c.length);
        return out.toByteArray();
    }

    private static Socket openTunnel(Socket client, ServerSocket upstream) throws IOException {
        OutputStream out = client.getOutputStream();
        String target = "127.0.0.1:" + upstream.getLocalPort();
        out.write(("CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        Socket accepted = upstream.accept();
        accepted.setSoTimeout(5000);
        String response = readHead(client.getInputStream());
        check(response.startsWith("HTTP/1.1 200"), "CONNECT response " + response);
        return accepted;
    }

    private static void connectSplit() throws Exception {
        try (ServerSocket upstream = upstreamServer(); DpiProxy proxy = proxy(Splitter.MODE_STRONG, true)) {
            int port = proxy.start();
            try (Socket client = client(port); Socket server = openTunnel(client, upstream)) {
                byte[] hello = clientHello("store.steampowered.com");
                client.getOutputStream().write(hello);
                List<byte[]> chunks = readChunks(server.getInputStream(), hello.length);
                check(Arrays.equals(join(chunks), hello), "payload changed");
                int[] sni = Splitter.findSni(hello, hello.length);
                check(chunks.size() >= 3 && chunks.get(0).length == 2, "chunks " + chunks.size());
                check(chunks.get(1).length == sni[0] + sni[1] / 2 - 2, "second cut is mid-SNI");
                server.getOutputStream().write("pong".getBytes(StandardCharsets.US_ASCII));
                byte[] reply = new byte[4];
                int n = client.getInputStream().read(reply);
                check(n == 4 && new String(reply, StandardCharsets.US_ASCII).equals("pong"), "downstream");
                check(proxy.splitConnections() == 1 && proxy.connections() == 1, "counters");
            }
        }
    }

    private static void connectNoSplit() throws Exception {
        try (ServerSocket upstream = upstreamServer(); DpiProxy proxy = proxy(Splitter.MODE_COMPATIBLE, false)) {
            int port = proxy.start();
            try (Socket client = client(port); Socket server = openTunnel(client, upstream)) {
                byte[] hello = clientHello("store.steampowered.com");
                client.getOutputStream().write(hello);
                check(Arrays.equals(join(readChunks(server.getInputStream(), hello.length)), hello), "payload changed");
                check(proxy.splitConnections() == 0 && proxy.connections() == 1, "127.0.0.1 is not a Steam host");
            }
        }
    }

    private static void serverFirst() throws Exception {
        try (ServerSocket upstream = upstreamServer(); DpiProxy proxy = proxy(Splitter.MODE_COMPATIBLE, true)) {
            int port = proxy.start();
            try (Socket client = client(port); Socket server = openTunnel(client, upstream)) {
                server.getOutputStream().write("220 ready\r\n".getBytes(StandardCharsets.US_ASCII));
                byte[] banner = new byte[11];
                int n = client.getInputStream().read(banner);
                check(n == 11, "banner not relayed before client data");
                client.getOutputStream().write("QUIT\r\n".getBytes(StandardCharsets.US_ASCII));
                client.shutdownOutput();
                check(new String(join(readChunks(server.getInputStream(), 6)), StandardCharsets.US_ASCII).equals("QUIT\r\n"), "upstream data");
                check(server.getInputStream().read() == -1, "client EOF forwarded");
            }
        }
    }

    private static void plainHttp() throws Exception {
        try (ServerSocket upstream = upstreamServer(); DpiProxy proxy = proxy(Splitter.MODE_COMPATIBLE, true)) {
            int port = proxy.start();
            String target = "127.0.0.1:" + upstream.getLocalPort();
            try (Socket client = client(port)) {
                client.getOutputStream().write(("GET http://" + target + "/x?y=1 HTTP/1.1\r\nHost: " + target
                        + "\r\nProxy-Connection: keep-alive\r\nUser-Agent: t\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                try (Socket server = upstream.accept()) {
                    server.setSoTimeout(5000);
                    String expected = "GET /x?y=1 HTTP/1.1\r\nhoSt:" + target + "\r\nUser-Agent: t\r\nConnection: close\r\n\r\n";
                    List<byte[]> chunks = readChunks(server.getInputStream(), expected.length());
                    check(new String(join(chunks), StandardCharsets.ISO_8859_1).equals(expected), "rewritten head");
                    check(chunks.get(0).length == 2, "first segment " + chunks.get(0).length);
                    server.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                            .getBytes(StandardCharsets.ISO_8859_1));
                }
                ByteArrayOutputStream response = new ByteArrayOutputStream();
                InputStream in = client.getInputStream();
                int b;
                while ((b = in.read()) >= 0) response.write(b);
                check(response.toString("ISO-8859-1").endsWith("\r\n\r\nok"), "response " + response);
            }
        }
    }

    private static void errors() throws Exception {
        try (DpiProxy proxy = proxy(Splitter.MODE_COMPATIBLE, true)) {
            int port = proxy.start();
            try (Socket client = client(port)) {
                client.getOutputStream().write("GET /relative HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                check(readHead(client.getInputStream()).startsWith("HTTP/1.1 400"), "relative URL");
            }
            int closedPort;
            try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                closedPort = probe.getLocalPort();
            }
            try (Socket client = client(port)) {
                client.getOutputStream().write(("CONNECT 127.0.0.1:" + closedPort + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                check(readHead(client.getInputStream()).startsWith("HTTP/1.1 502"), "closed port");
            }
            try (Socket client = client(port)) {
                client.getOutputStream().write(("CONNECT 127.0.0.1:" + port + " HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                check(readHead(client.getInputStream()).startsWith("HTTP/1.1 403"), "proxy loop");
            }
        }
    }
    private static void postWithBody() throws Exception {
        try (ServerSocket upstream = upstreamServer(); DpiProxy proxy = proxy(Splitter.MODE_COMPATIBLE, false)) {
            int port = proxy.start();
            String target = "127.0.0.1:" + upstream.getLocalPort();
            try (Socket client = client(port)) {
                OutputStream out = client.getOutputStream();
                out.write(("POST http://" + target + "/form HTTP/1.1\r\nHost: " + target).getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                Thread.sleep(100); // the head arrives in two pieces; the body comes with the second
                out.write("\r\nContent-Length: 5\r\n\r\nhello".getBytes(StandardCharsets.ISO_8859_1));
                try (Socket server = upstream.accept()) {
                    server.setSoTimeout(5000);
                    String expected = "POST /form HTTP/1.1\r\nHost: " + target
                            + "\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello";
                    String got = new String(join(readChunks(server.getInputStream(), expected.length())), StandardCharsets.ISO_8859_1);
                    check(got.equals(expected), "forwarded request " + got);
                }
            }
        }
    }

    private static void bulkTransfer() throws Exception {
        try (ServerSocket upstream = upstreamServer(); DpiProxy proxy = proxy(Splitter.MODE_STRONG, true)) {
            int port = proxy.start();
            try (Socket client = client(port); Socket server = openTunnel(client, upstream)) {
                byte[] hello = clientHello("store.steampowered.com"); // exercises the split path first
                byte[] upData = random(6 << 20, 1);
                byte[] downData = random(6 << 20, 2);
                ExecutorService pool = Executors.newFixedThreadPool(3);
                try {
                    Future<?> send = pool.submit(() -> {
                        OutputStream out = client.getOutputStream();
                        out.write(hello);
                        out.write(upData);
                        client.shutdownOutput();
                        return null;
                    });
                    Future<?> serve = pool.submit(() -> {
                        server.getOutputStream().write(downData);
                        server.shutdownOutput();
                        return null;
                    });
                    Future<byte[]> atServer = pool.submit(() -> readAll(server.getInputStream()));
                    Thread.sleep(500); // let the proxy hit backpressure before the client reads
                    byte[] atClient = readAll(client.getInputStream());
                    send.get();
                    serve.get();
                    byte[] expectedUp = Arrays.copyOf(hello, hello.length + upData.length);
                    System.arraycopy(upData, 0, expectedUp, hello.length, upData.length);
                    check(Arrays.equals(atServer.get(), expectedUp), "client to server bytes differ");
                    check(Arrays.equals(atClient, downData), "server to client bytes differ");
                    check(proxy.splitConnections() == 1, "split once");
                } finally {
                    pool.shutdownNow();
                }
            }
        }
    }

    private static void manyIdleConnections() throws Exception {
        try (ServerSocket upstream = upstreamServer(); DpiProxy proxy = proxy(Splitter.MODE_COMPATIBLE, true)) {
            int port = proxy.start();
            List<Socket> sockets = new ArrayList<>();
            try {
                List<Socket[]> tunnels = new ArrayList<>();
                for (int i = 0; i < 150; i++) {
                    Socket client = client(port);
                    sockets.add(client);
                    Socket server = openTunnel(client, upstream);
                    sockets.add(server);
                    tunnels.add(new Socket[] {client, server});
                }
                Thread.sleep(300);
                int threads = 0;
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    if (t.getName().startsWith("dpi-proxy")) threads++;
                }
                check(threads <= 6, threads + " proxy threads for 150 open tunnels");
                for (int i = 0; i < tunnels.size(); i += 37) { // idle tunnels still relay both ways
                    Socket client = tunnels.get(i)[0];
                    Socket server = tunnels.get(i)[1];
                    client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
                    check(new String(join(readChunks(server.getInputStream(), 4)), StandardCharsets.US_ASCII).equals("ping"), "up " + i);
                    server.getOutputStream().write("pong".getBytes(StandardCharsets.US_ASCII));
                    check(new String(join(readChunks(client.getInputStream(), 4)), StandardCharsets.US_ASCII).equals("pong"), "down " + i);
                }
            } finally {
                for (Socket socket : sockets) socket.close();
            }
        }
    }

    private static byte[] random(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
