package vn.goodbyedpi;

import android.app.PendingIntent;
import android.content.Intent;
import android.net.ProxyInfo;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import vn.goodbyedpi.core.DnsPacket;
import vn.goodbyedpi.core.DpiProxy;
import vn.goodbyedpi.core.HostList;

/**
 * Local-only VPN. Only one private DNS address is routed into the tunnel: queries sent there
 * are forwarded to Google DNS. The VPN network also advertises the splitting proxy on 127.0.0.1
 * as its HTTP proxy. Every other packet keeps using the normal network directly.
 */
public final class DpiVpnService extends VpnService {
    static final String ACTION_START = "vn.goodbyedpi.action.START";
    static final String ACTION_STOP = "vn.goodbyedpi.action.STOP";
    static final String ACTION_RELOAD = "vn.goodbyedpi.action.RELOAD";
    private static final String TAG = "GoodbyeDPI";
    private static final String VPN_ADDRESS = "10.215.173.1";
    private static final String DNS_ADDRESS = "10.215.173.2";
    private static final String[] UPSTREAM_DNS = {"8.8.8.8", "8.8.4.4"};
    private static final int DNS_TIMEOUT_MS = 2500;

    private static volatile DpiProxy activeProxy;
    private static volatile String lastError;

    private final Object tunLock = new Object();
    private ParcelFileDescriptor tun;
    private Thread tunThread;
    private volatile boolean stopping;
    private ExecutorService dnsPool;
    private HostList steamHosts;

    /** The running proxy, or null when the VPN is off. */
    static DpiProxy proxy() {
        return activeProxy;
    }

    static String lastError() {
        return lastError;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopVpn();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RELOAD.equals(action)) {
            DpiProxy proxy = activeProxy;
            if (proxy == null) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            proxy.configure(config());
            return START_STICKY;
        }
        // ACTION_START, a restart after the process was killed, or always-on VPN.
        startVpn();
        return START_STICKY;
    }

    @Override
    public void onRevoke() {
        stopVpn();
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopVpn();
        super.onDestroy();
    }

    private synchronized void startVpn() {
        if (activeProxy != null) return;
        lastError = null;
        DpiProxy proxy = new DpiProxy(config(), this::protectSocket, message -> Log.i(TAG, message));
        try {
            int port = proxy.start();
            PendingIntent openApp = PendingIntent.getActivity(this, 0,
                    new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
            ParcelFileDescriptor fd = new Builder()
                    .setSession("GoodbyeDPI VN")
                    .addAddress(VPN_ADDRESS, 32)
                    .addRoute(DNS_ADDRESS, 32)
                    .addDnsServer(DNS_ADDRESS)
                    .setMtu(1500)
                    .setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", port))
                    .setMetered(false)
                    // Without this, adding only IPv4 entries would block all IPv6 traffic.
                    .allowFamily(OsConstants.AF_INET6)
                    .setConfigureIntent(openApp)
                    .establish();
            if (fd == null) throw new IllegalStateException("chưa được cấp quyền VPN");
            synchronized (tunLock) {
                tun = fd;
                stopping = false;
            }
            dnsPool = Executors.newCachedThreadPool();
            tunThread = new Thread(() -> serveDns(fd.getFileDescriptor()), "vpn-dns");
            tunThread.start();
            activeProxy = proxy;
            Log.i(TAG, "VPN started; proxy 127.0.0.1:" + port);
        } catch (Exception e) {
            proxy.close();
            stopVpn();
            lastError = e.getMessage();
            Log.e(TAG, "Cannot start VPN", e);
            stopSelf();
        }
    }

    private synchronized void stopVpn() {
        DpiProxy proxy = activeProxy;
        activeProxy = null;
        if (proxy != null) proxy.close();
        stopping = true;
        if (tunThread != null) {
            try {
                tunThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            tunThread = null;
        }
        if (dnsPool != null) {
            dnsPool.shutdownNow();
            dnsPool = null;
        }
        synchronized (tunLock) {
            if (tun != null) {
                try {
                    tun.close();
                } catch (IOException e) {
                    Log.w(TAG, "Cannot close VPN interface", e);
                }
                tun = null;
                Log.i(TAG, "VPN stopped");
            }
        }
    }

    /** Reads packets from the tunnel; only DNS queries to DNS_ADDRESS are expected or answered. */
    private void serveDns(FileDescriptor fd) {
        int dnsAddress = DnsPacket.ipv4(DNS_ADDRESS);
        byte[] buf = new byte[32767];
        StructPollfd poll = new StructPollfd();
        poll.fd = fd;
        poll.events = (short) OsConstants.POLLIN;
        StructPollfd[] polls = {poll};
        while (!stopping) {
            try {
                poll.revents = 0;
                if (Os.poll(polls, 500) == 0) continue;
                if ((poll.revents & (OsConstants.POLLERR | OsConstants.POLLHUP | OsConstants.POLLNVAL)) != 0) break;
                int n = Os.read(fd, buf, 0, buf.length);
                DnsPacket query = DnsPacket.parseQuery(buf, n, dnsAddress);
                if (query != null) dnsPool.execute(() -> answer(query));
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) continue;
                if (!stopping) Log.w(TAG, "VPN read failed", e);
                break;
            } catch (InterruptedIOException | RejectedExecutionException e) {
                break;
            }
        }
    }

    /** Forwards one query to Google DNS over UDP (like GoodbyeDPI --dns-addr) and writes the answer back. */
    private void answer(DnsPacket query) {
        byte[] buf = new byte[16384];
        for (String server : UPSTREAM_DNS) {
            DatagramPacket response = new DatagramPacket(buf, buf.length);
            try (DatagramSocket socket = new DatagramSocket()) {
                protect(socket);
                socket.setSoTimeout(DNS_TIMEOUT_MS);
                socket.connect(InetAddress.getByName(server), 53);
                socket.send(new DatagramPacket(query.query, query.query.length));
                socket.receive(response);
            } catch (IOException e) {
                continue; // try the next server
            }
            if (response.getLength() < 12 || buf[0] != query.query[0] || buf[1] != query.query[1]) continue;
            byte[] packet = query.reply(buf, response.getLength());
            synchronized (tunLock) {
                if (stopping || tun == null) return;
                try {
                    Os.write(tun.getFileDescriptor(), packet, 0, packet.length);
                } catch (ErrnoException | InterruptedIOException e) {
                    Log.w(TAG, "Cannot write DNS answer", e);
                }
            }
            return;
        }
    }

    /**
     * Keeps the proxy's own connections off the VPN. Only one DNS address is routed into the
     * tunnel, so a socket that cannot be protected still reaches its destination directly.
     */
    private void protectSocket(SocketChannel channel) {
        try {
            if (!protect(channel.socket())) Log.w(TAG, "protect() refused a proxy socket");
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot protect proxy socket", e);
        }
    }

    private DpiProxy.Config config() {
        if (steamHosts == null) steamHosts = loadHosts();
        return DpiProxy.Config.forMode(Settings.mode(this), Settings.allHosts(this), steamHosts);
    }

    private HostList loadHosts() {
        try (InputStream in = getAssets().open("steam-hosts.txt")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return HostList.parse(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "Missing steam-hosts.txt", e);
            return HostList.parse("");
        }
    }
}
