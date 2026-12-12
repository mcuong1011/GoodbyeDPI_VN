package vn.goodbyedpi.core;

import java.io.Closeable;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local HTTP proxy (CONNECT and absolute-form http://) bound to 127.0.0.1. For matching hosts it
 * writes the first client payload in several TCP segments with a short pause between them: the
 * userspace equivalent of GoodbyeDPI fragmentation and tpws --split-pos. Connections still go
 * straight from the device to the destination; nothing is sent to a third-party server.
 *
 * <p>One selector thread serves every connection, and host names are resolved on a small pool
 * whose threads exit when idle. An idle keep-alive connection therefore holds no thread and no
 * buffer: data is read into one shared buffer and only a part the peer cannot take yet is kept.
 */
public final class DpiProxy implements Closeable {
    /** Called before a new upstream channel connects; Android uses it for VpnService.protect. */
    public interface Protector {
        void protect(SocketChannel channel);
    }

    public interface Logger {
        void log(String message);
    }

    public static final class Config {
        final int mode;
        final boolean allHosts;
        final HostList hosts;
        final int splitDelayMs;

        public Config(int mode, boolean allHosts, HostList hosts, int splitDelayMs) {
            this.mode = mode;
            this.allHosts = allHosts;
            this.hosts = hosts;
            this.splitDelayMs = splitDelayMs;
        }

        /** Compatible: cut at byte 2, 10 ms apart. Strong: also cut inside the host name, 100 ms apart. */
        public static Config forMode(int mode, boolean allHosts, HostList hosts) {
            return new Config(mode, allHosts, hosts, mode == Splitter.MODE_STRONG ? 100 : 10);
        }
    }

    private static final int HEAD_LIMIT = 64 * 1024;
    private static final int FIRST_LIMIT = 16 * 1024 + 5; // one full TLS record
    private static final long HEAD_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(30);
    private static final long FIRST_PAYLOAD_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(2);
    private static final long CONNECT_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(8);
    private static final long ACCEPT_RETRY_NS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final byte[] HEAD_END = {'\r', '\n', '\r', '\n'};
    private static final byte[] ESTABLISHED =
            "HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    private enum State { HEAD, RESOLVING, CONNECTING, FIRST, RELAY }

    private final Protector protector;
    private final Logger logger;
    private volatile Config config;
    private final ThreadPoolExecutor resolver;
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger splitConnections = new AtomicInteger();
    private volatile boolean closed;
    private volatile int port = -1;
    private Selector selector;
    private ServerSocketChannel server;
    private SelectionKey serverKey;
    private Thread loop;

    // Owned by the selector thread.
    private final ByteBuffer shared = ByteBuffer.allocateDirect(64 * 1024);
    private final Set<Connection> timed = new HashSet<>();
    private boolean acceptPaused;
    private long acceptResumeAt;

    public DpiProxy(Config config, Protector protector, Logger logger) {
        this.config = config;
        this.protector = protector;
        this.logger = logger;
        resolver = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), runnable -> {
            Thread thread = new Thread(runnable, "dpi-proxy-dns");
            thread.setDaemon(true);
            return thread;
        });
        resolver.allowCoreThreadTimeOut(true);
    }

    /** Binds 127.0.0.1 on a free port and starts serving; returns the port. */
    public synchronized int start() throws IOException {
        if (selector != null) throw new IllegalStateException("Already started");
        selector = Selector.open();
        server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 128);
        server.configureBlocking(false);
        serverKey = server.register(selector, SelectionKey.OP_ACCEPT);
        port = server.socket().getLocalPort();
        loop = new Thread(this::runLoop, "dpi-proxy");
        loop.setDaemon(true);
        loop.start();
        return port;
    }

    public int port() {
        return port;
    }

    /** Applies new settings to connections opened from now on. */
    public void configure(Config config) {
        this.config = config;
    }

    public int connections() {
        return connections.get();
    }

    public int splitConnections() {
        return splitConnections.get();
    }

    /** Stops serving and closes every connection; waits briefly for the selector thread. */
    @Override
    public void close() {
        closed = true;
        Selector s = selector;
        if (s != null) s.wakeup();
        Thread t = loop;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        resolver.shutdownNow();
    }

    // --- selector thread ---

    private void runLoop() {
        try {
            while (!closed) {
                selector.select(nextTimeoutMs());
                if (closed) break;
                Runnable task;
                while ((task = tasks.poll()) != null) task.run();
                for (SelectionKey key : selector.selectedKeys()) handle(key);
                selector.selectedKeys().clear();
                runTimers();
            }
        } catch (IOException | RuntimeException e) {
            if (!closed) logger.log("Proxy stopped: " + e);
        } finally {
            for (SelectionKey key : selector.keys()) closeQuietly(key.channel());
            closeQuietly(server);
            closeQuietly(selector);
            resolver.shutdownNow();
        }
    }

    private interface Step {
        void run() throws IOException;
    }

    /** Runs one step for a connection, then updates its interest set; any failure closes it. */
    private void step(Connection c, Step step) {
        if (c.closed) return;
        try {
            step.run();
            settle(c);
        } catch (IOException e) {
            c.close();
        } catch (RuntimeException e) {
            logger.log("Proxy connection error: " + e);
            c.close();
        }
    }

    private void handle(SelectionKey key) {
        if (key == serverKey) {
            if (key.isValid()) accept();
            return;
        }
        Connection c = (Connection) key.attachment();
        step(c, () -> {
            if (!key.isValid()) return;
            int ready = key.readyOps();
            if (key.channel() == c.client) {
                if ((ready & SelectionKey.OP_WRITE) != 0) flush(c, c.down);
                if ((ready & SelectionKey.OP_READ) != 0 && !c.closed) onClientReadable(c);
            } else if ((ready & SelectionKey.OP_CONNECT) != 0) {
                onConnectable(c);
            } else {
                if ((ready & SelectionKey.OP_WRITE) != 0) flush(c, c.up);
                if ((ready & SelectionKey.OP_READ) != 0 && !c.closed) pump(c, c.down);
            }
        });
    }

    private void accept() {
        while (true) {
            SocketChannel channel;
            try {
                channel = server.accept();
            } catch (IOException e) {
                // e.g. out of file descriptors: stop accepting for a moment instead of spinning.
                logger.log("Proxy accept failed: " + e.getMessage());
                acceptPaused = true;
                acceptResumeAt = System.nanoTime() + ACCEPT_RETRY_NS;
                serverKey.interestOps(0);
                return;
            }
            if (channel == null) return;
            Connection c = new Connection(channel);
            try {
                channel.configureBlocking(false);
                channel.socket().setTcpNoDelay(true);
                c.clientKey = channel.register(selector, SelectionKey.OP_READ, c);
                c.setDeadline(HEAD_TIMEOUT_NS);
                timed.add(c);
            } catch (IOException e) {
                c.close();
            }
        }
    }

    private void onClientReadable(Connection c) throws IOException {
        switch (c.state) {
            case HEAD:
                readHead(c);
                break;
            case FIRST:
                readFirst(c);
                break;
            case RELAY:
                pump(c, c.up);
                break;
            default:
                break;
        }
    }

    private void readHead(Connection c) throws IOException {
        if (c.client.read(c.head) < 0) {
            c.close();
            return;
        }
        byte[] buf = c.head.array();
        int have = c.head.position();
        int end = indexOf(buf, c.scanFrom, have, HEAD_END);
        if (end < 0) {
            c.scanFrom = Math.max(0, have - HEAD_END.length + 1);
            if (!c.head.hasRemaining()) {
                if (c.head.capacity() >= HEAD_LIMIT) {
                    respondAndClose(c, "431 Request Header Fields Too Large");
                    return;
                }
                ByteBuffer bigger = ByteBuffer.allocate(Math.min(HEAD_LIMIT, c.head.capacity() * 2));
                c.head.flip();
                bigger.put(c.head);
                c.head = bigger;
            }
            return;
        }
        int headLength = end + HEAD_END.length;
        c.head = null;
        c.hasDeadline = false;
        ProxyRequest request;
        try {
            request = ProxyRequest.parse(buf, headLength);
        } catch (IOException e) {
            respondAndClose(c, "400 Bad Request");
            return;
        }
        if (request.port == port && isLoopback(request.host)) {
            respondAndClose(c, "403 Forbidden");
            return;
        }
        c.request = request;
        c.config = config;
        c.tamper = c.config.allHosts || c.config.hosts.matches(request.host);
        if (have > headLength) c.leftover = ByteBuffer.wrap(Arrays.copyOfRange(buf, headLength, have));
        connections.incrementAndGet();
        c.state = State.RESOLVING;
        resolve(c);
    }

    private void resolve(Connection c) {
        String host = c.request.host;
        try {
            resolver.execute(() -> {
                InetAddress[] found = null;
                IOException error = null;
                try {
                    found = ipv4First(InetAddress.getAllByName(host));
                } catch (IOException e) {
                    error = e;
                }
                InetAddress[] addresses = found;
                IOException failure = error;
                tasks.add(() -> step(c, () -> onResolved(c, addresses, failure)));
                selector.wakeup();
            });
        } catch (RejectedExecutionException e) {
            c.close(); // the proxy is closing
        }
    }

    private void onResolved(Connection c, InetAddress[] addresses, IOException error) throws IOException {
        if (addresses == null || addresses.length == 0) {
            fail(c, error != null ? error : new UnknownHostException(c.request.host));
            return;
        }
        c.addresses = addresses;
        c.next = 0;
        connectNext(c, null);
    }

    /** Tries the remaining addresses in order (IPv4 first); answers 502 when none connects. */
    private void connectNext(Connection c, IOException last) throws IOException {
        while (c.next < c.addresses.length) {
            InetAddress address = c.addresses[c.next++];
            SocketChannel channel = null;
            try {
                channel = SocketChannel.open();
                channel.configureBlocking(false);
                protector.protect(channel);
                channel.socket().setTcpNoDelay(true);
                c.upstream = channel;
                if (channel.connect(new InetSocketAddress(address, c.request.port))) {
                    c.upstreamKey = channel.register(selector, 0, c);
                    onConnected(c);
                } else {
                    c.upstreamKey = channel.register(selector, SelectionKey.OP_CONNECT, c);
                    c.state = State.CONNECTING;
                    c.setDeadline(CONNECT_TIMEOUT_NS);
                }
                return;
            } catch (IOException e) {
                last = e;
                closeQuietly(channel);
                c.upstream = null;
                c.upstreamKey = null;
            }
        }
        fail(c, last != null ? last : new UnknownHostException(c.request.host));
    }

    private void onConnectable(Connection c) throws IOException {
        try {
            if (!c.upstream.finishConnect()) return;
        } catch (IOException e) {
            dropUpstream(c);
            connectNext(c, e);
            return;
        }
        c.hasDeadline = false;
        onConnected(c);
    }

    private void onConnected(Connection c) throws IOException {
        c.hasDeadline = false;
        if (c.request.tunnel) {
            c.state = State.FIRST;
            c.down.queue.add(new Segment(ByteBuffer.wrap(ESTABLISHED), 0));
            flush(c, c.down);
            int extra = c.leftover == null ? 0 : c.leftover.remaining();
            c.first = ByteBuffer.allocate(Math.max(FIRST_LIMIT, extra));
            if (c.leftover != null) {
                c.first.put(c.leftover);
                c.leftover = null;
                firstArrived(c);
            }
        } else {
            c.state = State.RELAY;
            byte[] head = c.request.originHead(c.tamper);
            enqueueFirst(c, head, head.length);
            if (c.leftover != null) {
                c.up.queue.add(new Segment(c.leftover, 0));
                c.leftover = null;
            }
            flush(c, c.up);
        }
    }

    /** CONNECT: collects the first client payload, completing a TLS record so the SNI is inside. */
    private void readFirst(Connection c) throws IOException {
        if (c.client.read(c.first) < 0) {
            finishFirst(c);
            c.up.srcEof = true;
            flush(c, c.up);
            return;
        }
        firstArrived(c);
    }

    private void firstArrived(Connection c) throws IOException {
        int n = c.first.position();
        if (n == 0) return;
        byte[] b = c.first.array();
        boolean complete = b[0] != 0x16 || !c.first.hasRemaining()
                || (n >= 5 && n >= 5 + Splitter.u16(b, 3));
        if (complete) finishFirst(c);
        else if (!c.hasDeadline) c.setDeadline(FIRST_PAYLOAD_TIMEOUT_NS);
    }

    private void finishFirst(Connection c) throws IOException {
        ByteBuffer first = c.first;
        c.first = null;
        c.hasDeadline = false;
        c.state = State.RELAY;
        if (first != null && first.position() > 0) enqueueFirst(c, first.array(), first.position());
        flush(c, c.up);
    }

    private void enqueueFirst(Connection c, byte[] data, int len) {
        int[] cuts = c.tamper ? Splitter.positions(data, len, c.config.mode) : Splitter.NONE;
        if (cuts.length > 0) {
            splitConnections.incrementAndGet();
            logger.log("Split " + c.request.host + " at " + Arrays.toString(cuts));
        }
        int from = 0;
        for (int cut : cuts) {
            c.up.queue.add(new Segment(ByteBuffer.wrap(data, from, cut - from), c.config.splitDelayMs));
            from = cut;
        }
        c.up.queue.add(new Segment(ByteBuffer.wrap(data, from, len - from), 0));
    }

    /** Reads once from the pipe's source and forwards; keeps only what the destination refused. */
    private void pump(Connection c, Pipe p) throws IOException {
        SocketChannel src = p == c.up ? c.client : c.upstream;
        SocketChannel dst = p == c.up ? c.upstream : c.client;
        shared.clear();
        int n = src.read(shared);
        if (n < 0) {
            p.srcEof = true;
            flush(c, p);
            return;
        }
        if (n == 0) return;
        shared.flip();
        if (p.queue.isEmpty() && !p.paused) dst.write(shared);
        if (shared.hasRemaining()) {
            ByteBuffer rest = ByteBuffer.allocate(shared.remaining());
            rest.put(shared);
            rest.flip();
            p.queue.add(new Segment(rest, 0));
        }
    }

    /** Writes queued segments, honouring split pauses; half-closes once the source ended. */
    private void flush(Connection c, Pipe p) throws IOException {
        SocketChannel dst = p == c.up ? c.upstream : c.client;
        long now = System.nanoTime();
        while (!p.queue.isEmpty()) {
            if (p.paused) {
                if (now - p.readyAt < 0) return;
                p.paused = false;
            }
            Segment segment = p.queue.peek();
            dst.write(segment.data);
            if (segment.data.hasRemaining()) return; // wait for OP_WRITE
            p.queue.poll();
            if (segment.pauseAfterMs > 0) {
                p.paused = true;
                p.readyAt = now + TimeUnit.MILLISECONDS.toNanos(segment.pauseAfterMs);
            }
        }
        p.paused = false; // a pause only separates queued segments
        if (p.srcEof && !p.dstShut) {
            p.dstShut = true;
            dst.shutdownOutput();
        }
    }

    private void settle(Connection c) {
        if (c.closed) return;
        if (c.state == State.RELAY && c.up.done() && c.down.done()) {
            c.close();
            return;
        }
        c.clientKey.interestOps(clientInterest(c));
        if (c.upstreamKey != null) c.upstreamKey.interestOps(upstreamInterest(c));
        if (c.hasDeadline || c.up.paused) timed.add(c);
        else timed.remove(c);
    }

    private static int clientInterest(Connection c) {
        int write = c.down.queue.isEmpty() ? 0 : SelectionKey.OP_WRITE;
        switch (c.state) {
            case HEAD:
                return SelectionKey.OP_READ;
            case RESOLVING:
            case CONNECTING:
                return 0;
            case FIRST:
                return SelectionKey.OP_READ | write;
            default:
                boolean readable = c.up.queue.isEmpty() && !c.up.paused && !c.up.srcEof;
                return (readable ? SelectionKey.OP_READ : 0) | write;
        }
    }

    private static int upstreamInterest(Connection c) {
        if (c.state == State.CONNECTING) return SelectionKey.OP_CONNECT;
        int ops = c.down.queue.isEmpty() && !c.down.srcEof ? SelectionKey.OP_READ : 0;
        if (!c.up.queue.isEmpty() && !c.up.paused) ops |= SelectionKey.OP_WRITE;
        return ops;
    }

    private void runTimers() {
        if (timed.isEmpty() && !acceptPaused) return;
        long now = System.nanoTime();
        if (acceptPaused && now - acceptResumeAt >= 0) {
            acceptPaused = false;
            serverKey.interestOps(SelectionKey.OP_ACCEPT);
        }
        List<Connection> due = new ArrayList<>();
        for (Connection c : timed) {
            if ((c.hasDeadline && now - c.deadline >= 0) || (c.up.paused && now - c.up.readyAt >= 0)) due.add(c);
        }
        for (Connection c : due) {
            step(c, () -> {
                if (c.hasDeadline && now - c.deadline >= 0) {
                    c.hasDeadline = false;
                    onDeadline(c);
                }
                if (!c.closed && c.up.paused && now - c.up.readyAt >= 0) flush(c, c.up);
            });
        }
    }

    private void onDeadline(Connection c) throws IOException {
        switch (c.state) {
            case HEAD:
                c.close();
                break;
            case CONNECTING:
                dropUpstream(c);
                connectNext(c, new SocketTimeoutException("connect timed out"));
                break;
            case FIRST:
                finishFirst(c);
                break;
            default:
                break;
        }
    }

    private long nextTimeoutMs() {
        long now = System.nanoTime();
        long wait = Long.MAX_VALUE;
        if (acceptPaused) wait = acceptResumeAt - now;
        for (Connection c : timed) {
            if (c.hasDeadline) wait = Math.min(wait, c.deadline - now);
            if (c.up.paused) wait = Math.min(wait, c.up.readyAt - now);
        }
        if (wait == Long.MAX_VALUE) return 0; // block until something happens
        return Math.max(1, (wait + 999_999) / 1_000_000);
    }

    private void fail(Connection c, IOException error) {
        logger.log("Cannot reach " + c.request.host + ":" + c.request.port + ": " + error.getMessage());
        respondAndClose(c, "502 Bad Gateway");
    }

    private void respondAndClose(Connection c, String status) {
        try {
            c.client.write(ByteBuffer.wrap(("HTTP/1.1 " + status
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1)));
        } catch (IOException ignored) {
            // The client is gone.
        }
        c.close();
    }

    private void dropUpstream(Connection c) {
        closeQuietly(c.upstream);
        c.upstream = null;
        c.upstreamKey = null;
    }

    private static InetAddress[] ipv4First(InetAddress[] all) {
        List<InetAddress> ordered = new ArrayList<>();
        for (InetAddress a : all) if (a instanceof Inet4Address) ordered.add(a);
        for (InetAddress a : all) if (!(a instanceof Inet4Address)) ordered.add(a);
        return ordered.toArray(new InetAddress[0]);
    }

    private static boolean isLoopback(String host) {
        return host.equalsIgnoreCase("localhost") || host.startsWith("127.") || host.equals("::1");
    }

    static int indexOf(byte[] data, int from, int len, byte[] pattern) {
        outer:
        for (int i = from; i + pattern.length <= len; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // Already closed.
        }
    }

    private static final class Segment {
        final ByteBuffer data;
        final int pauseAfterMs;

        Segment(ByteBuffer data, int pauseAfterMs) {
            this.data = data;
            this.pauseAfterMs = pauseAfterMs;
        }
    }

    /** One direction of a connection: bytes the destination has not accepted yet, and EOF state. */
    private static final class Pipe {
        final ArrayDeque<Segment> queue = new ArrayDeque<>();
        boolean paused;
        long readyAt;
        boolean srcEof;
        boolean dstShut;

        boolean done() {
            return srcEof && dstShut && queue.isEmpty();
        }
    }

    private final class Connection {
        final SocketChannel client;
        SelectionKey clientKey;
        SocketChannel upstream;
        SelectionKey upstreamKey;
        State state = State.HEAD;
        boolean closed;
        ByteBuffer head = ByteBuffer.allocate(4096);
        int scanFrom;
        ByteBuffer first;
        ByteBuffer leftover;
        ProxyRequest request;
        Config config;
        boolean tamper;
        InetAddress[] addresses;
        int next;
        boolean hasDeadline;
        long deadline;
        final Pipe up = new Pipe(); // client to upstream
        final Pipe down = new Pipe(); // upstream to client

        Connection(SocketChannel client) {
            this.client = client;
        }

        void setDeadline(long fromNowNs) {
            hasDeadline = true;
            deadline = System.nanoTime() + fromNowNs;
        }

        void close() {
            if (closed) return;
            closed = true;
            closeQuietly(client);
            closeQuietly(upstream);
            timed.remove(this);
            head = null;
            first = null;
            leftover = null;
            up.queue.clear();
            down.queue.clear();
        }
    }
}
