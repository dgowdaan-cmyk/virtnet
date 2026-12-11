package virtnet;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import virtnet.Packets.Frame;

/**
 * A network interface. The "wire" is a UDP socket on 127.0.0.1; each datagram carries one frame.
 * Slow-motion: frames can be delayed (link delay) or held at the sender (pause / step mode).
 */
public class Iface {
    static final InetAddress LOOP = InetAddress.getLoopbackAddress();
    public final Node owner; public final String name; public final long mac;
    public final int ip, prefix, port, peerPort;
    public volatile boolean up = true;
    private DatagramSocket sock;
    private final List<Object[]> held = new ArrayList<>();      // {Frame, String[] description, String hex}

    public Iface(Node o, Topology.IfaceSpec s) {
        owner = o; name = s.name; mac = s.mac; ip = s.ip; prefix = s.prefix; port = s.port;
        peerPort = s.peer == null ? -1 : s.peer.port; 
    }

    void open() throws SocketException { 
        sock = new DatagramSocket(new InetSocketAddress(LOOP, port));
        Thread t = new Thread(this::rx, owner.name + "." + name + "-rx");
        t.setDaemon(true); t.start();
    }
    void close() { if (sock != null) sock.close(); }

    private void rx() {
        byte[] buf = new byte[4096];
        while (!sock.isClosed()) {
            DatagramPacket dp = new DatagramPacket(buf, buf.length);
            try { sock.receive(dp); } catch (IOException e) { break; }
            if (!up || !owner.alive) continue;
            Frame f = Frame.parse(buf, dp.getLength());
            if (f == null) { owner.evt("DROP", "frame failed CRC on " + name); continue; }
            try { owner.onFrame(this, f); } catch (Throwable t) { owner.evt("LOG", "rx error: " + t); }
        }
    }

    public void send(Frame f) {
        if (!up || !owner.alive || peerPort < 0 || sock == null) return;
        String[] d = Packets.describe(f);
        String hex = Util.hex(f.toBytes());
        if (owner.lossPct > 0 && owner.rnd.nextInt(100) < owner.lossPct) { owner.evt("LOSS", name + "\t" + d[0] + "\t" + d[1]); return; }
        if (owner.holding) {                       // pause / step mode: keep the frame at the sender
            synchronized (held) { held.add(new Object[]{f, d, hex}); }
            owner.evt("HOLD", name + "\t" + d[0] + "\t" + d[1] + "\t" + hex);
            return;
        }
        launch(f, d, hex, owner.delayMs);
    }

    /** Announce the frame to the monitor (animation starts), then put it on the wire after the link delay. */
    private void launch(Frame f, String[] d, String hex, int delay) {
        owner.evt("TX", name + "\t" + d[0] + "\t" + d[1] + "\t" + hex);
        if (delay <= 0) raw(f);
        else owner.linkSched().schedule(() -> raw(f), delay, TimeUnit.MILLISECONDS);
    }

    private void raw(Frame f) {
        if (!up || !owner.alive) return;           // link cut while the frame was "in flight"
        byte[] b = f.toBytes();
        try { sock.send(new DatagramPacket(b, b.length, LOOP, peerPort)); } catch (IOException e) { /* ignore */ }
    }

    void releaseHeld(int delay) {
        List<Object[]> l;
        synchronized (held) { l = new ArrayList<>(held); held.clear(); }
        for (Object[] o : l) launch((Frame) o[0], (String[]) o[1], (String) o[2], delay);
    }
    /** Release only the oldest held frame (one packet = one click). */
    boolean releaseOne(int delay) {
        Object[] o;
        synchronized (held) { if (held.isEmpty()) return false; o = held.remove(0); }
        launch((Frame) o[0], (String[]) o[1], (String) o[2], delay);
        return true;
    }
    void dropHeld() { synchronized (held) { held.clear(); } }
}
