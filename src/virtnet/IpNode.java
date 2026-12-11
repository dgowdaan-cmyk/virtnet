package virtnet;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import virtnet.Packets.*;
import virtnet.RouteTable.Route;

/** IP stack shared by hosts and routers: ARP, forwarding, TTL, ICMP, UDP ports, ping, traceroute, DNS client. */
public abstract class IpNode extends Node {
    static final long ARP_TTL = Long.getLong("virtnet.arpttl", 30000);
    public static final int PORT_DNS = 53, PORT_MSG = 5000;

    protected final RouteTable rt = new RouteTable();
    protected final Map<Integer, long[]> arp = new LinkedHashMap<>();         // ip -> {mac, timestamp}
    private final Map<Integer, List<Pending>> pending = new HashMap<>();
    protected boolean forwarding;
    protected final Map<String, Integer> dnsCache = new ConcurrentHashMap<>();
    private final Map<Integer, BlockingQueue<IcmpEv>> icmpWait = new ConcurrentHashMap<>();
    private final Map<Integer, BiConsumer<Ip, Udp>> udpBind = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger(100), ports = new AtomicInteger(0);
    private volatile int flushGen = 0;

    private static final class Pending { final Ip p; final Iface out, origIn; Pending(Ip p, Iface out, Iface in) { this.p = p; this.out = out; origIn = in; } }
    private static final class IcmpEv { final int type, code, src, seq, ttl; final long nanos = System.nanoTime();
        IcmpEv(int t, int c, int s, int q, int ttl) { type = t; code = c; src = s; seq = q; this.ttl = ttl; } }

    protected IpNode(Topology.NodeSpec s, Topology t) { super(s, t); }

    // ---------------------------------------------------------------- state
    protected void initConnected() {
        for (Iface i : ifs) rt.add(new Route(i.ip & Util.mask(i.prefix), i.prefix, 0, i, i.up ? 0 : RouteTable.INF, 'C'));
    }
    protected abstract void initRoutes();

    @Override protected void onStart() {
        initRoutes();
        if (name.equals(topo.dnsNode)) bindDns();
        pushRoutes();
    }
    @Override protected void onRevive() {
        rt.clear(); arp.clear(); pending.clear(); dnsCache.clear();
        initRoutes(); pushRoutes();
    }
    @Override protected synchronized void onFlush() {
        flushGen++;
        pending.clear();
    }

    protected boolean isLocal(int dst) {
        if (dst == Util.BCAST_IP) return true;
        for (Iface i : ifs) if (i.ip == dst) return true;
        return false;
    }

    protected void pushRoutes() {
        List<Route> l = new ArrayList<>(rt.list);
        l.sort(Comparator.comparingInt((Route r) -> r.net).thenComparingInt(r -> r.len));
        StringBuilder sb = new StringBuilder();
        for (Route r : l) {
            if (sb.length() > 0) sb.append('|');
            sb.append(r.type).append(';').append(r.cidr()).append(';').append(r.nh == 0 ? "-" : Util.ipStr(r.nh))
              .append(';').append(r.iface.name).append(';').append(r.metric >= RouteTable.INF ? "16" : String.valueOf(r.metric));
        }
        evt("RT", sb.toString());
    }

    // ---------------------------------------------------------------- receive path
    @Override protected synchronized void onFrame(Iface in, Frame f) {
        if (f.dst != in.mac && f.dst != Util.BCAST_MAC) return;
        if (f.type == Packets.ETH_ARP) onArp(in, f.payload);
        else if (f.type == Packets.ETH_IP) {
            Ip p = Ip.parse(f.payload);
            if (p == null) { evt("DROP", "IP header checksum error on " + in.name); return; }
            onIp(in, p);
        }
    }

    protected void onIp(Iface in, Ip p) {
        if (isLocal(p.dst)) { deliver(in, p); return; }
        if (!forwarding) return;
        if (p.ttl <= 1) {
            evt("TTL", "dropped " + Util.ipStr(p.src) + " > " + Util.ipStr(p.dst) + " : TTL expired, sending ICMP Time Exceeded");
            icmpError(Icmp.TIME_EXC, 0, p, in);
            return;
        }
        p.ttl--;
        Route r = rt.lookup(p.dst);
        if (r == null) {
            evt("ROUTE", "no route to " + Util.ipStr(p.dst) + ", sending ICMP Destination Unreachable");
            icmpError(Icmp.UNREACH, 0, p, in);
            return;
        }
        int nh = r.nh == 0 ? p.dst : r.nh;
        evt("FWD", Util.ipStr(p.src) + " > " + Util.ipStr(p.dst) + " ttl=" + p.ttl + " matched " + r.cidr() + " -> " + r.iface.name + " via " + Util.ipStr(nh));
        transmit(r.iface, nh, p, in);
    }

    private void deliver(Iface in, Ip p) {
        switch (p.proto) {
            case Packets.P_ICMP: onIcmp(in, p); break;
            case Packets.P_UDP: {
                Udp u = Udp.parse(p.payload);
                if (u == null) return;
                BiConsumer<Ip, Udp> h = udpBind.get(u.dport);
                if (h != null) h.accept(p, u);
                else if (p.dst != Util.BCAST_IP) icmpError(Icmp.UNREACH, 3, p, in);
                break;
            }
            case Packets.P_RIP: onRip(in, p); break;
            default: break;
        }
    }
    protected void onRip(Iface in, Ip p) {}

    private void onIcmp(Iface in, Ip p) {
        Icmp ic = Icmp.parse(p.payload);
        if (ic == null) return;
        switch (ic.type) {
            case Icmp.ECHO_REQ:
                evt("ICMP", "echo request from " + Util.ipStr(p.src) + " -> sending echo reply");
                originate(new Ip(p.dst, p.src, 64, Packets.P_ICMP, new Icmp(Icmp.ECHO_REPLY, 0, ic.id, ic.seq, ic.data).toBytes()));
                break;
            case Icmp.ECHO_REPLY: notifyWait(ic.id, new IcmpEv(0, 0, p.src, ic.seq, p.ttl)); break;
            case Icmp.TIME_EXC: case Icmp.UNREACH: {
                if (ic.data.length < 9) return;
                ByteBuffer d = ByteBuffer.wrap(ic.data); d.getInt(); d.get();
                int oid = d.getShort() & 0xFFFF, oseq = d.getShort() & 0xFFFF;
                notifyWait(oid, new IcmpEv(ic.type, ic.code, p.src, oseq, p.ttl));
                break;
            }
            default: break;
        }
    }
    private void notifyWait(int id, IcmpEv e) { BlockingQueue<IcmpEv> q = icmpWait.get(id); if (q != null) q.offer(e); }

    protected void icmpError(int type, int code, Ip orig, Iface in) {
        if (in == null || orig.dst == Util.BCAST_IP || orig.src == 0) return;
        int id = 0, seq = 0;
        if (orig.proto == Packets.P_ICMP) {
            Icmp oi = Icmp.parse(orig.payload);
            if (oi != null) { if (oi.type != Icmp.ECHO_REQ) return; id = oi.id; seq = oi.seq; }   // never error on an error
        }
        ByteBuffer d = ByteBuffer.allocate(9);
        d.putInt(orig.dst).put((byte) orig.proto).putShort((short) id).putShort((short) seq);
        evt("ICMP", Icmp.name(type) + " code " + code + " -> " + Util.ipStr(orig.src));
        originate(new Ip(in.ip, orig.src, 64, Packets.P_ICMP, new Icmp(type, code, id, seq, d.array()).toBytes()));
    }

    // ---------------------------------------------------------------- send path
    protected synchronized void originate(Ip p) {
        if (isLocal(p.dst) && p.dst != Util.BCAST_IP) { deliver(ifs.get(0), p); return; }
        Route r = rt.lookup(p.dst);
        if (r == null) return;
        transmit(r.iface, r.nh == 0 ? p.dst : r.nh, p, null);
    }

    protected synchronized boolean sendLocal(int dst, int ttl, int proto, byte[] payload) {
        if (isLocal(dst)) { deliver(ifs.get(0), new Ip(dst, dst, ttl, proto, payload)); return true; }
        Route r = rt.lookup(dst);
        if (r == null) return false;
        transmit(r.iface, r.nh == 0 ? dst : r.nh, new Ip(r.iface.ip, dst, ttl, proto, payload), null);
        return true;
    }

    /** Link-layer step: resolve next-hop MAC with ARP (queueing the packet meanwhile) and emit the frame. */
    protected synchronized void transmit(Iface out, int nh, Ip p, Iface origIn) {
        if (p.dst == Util.BCAST_IP) { out.send(new Frame(Util.BCAST_MAC, out.mac, Packets.ETH_IP, p.toBytes())); return; }
        long[] e = arp.get(nh);
        if (e != null && System.currentTimeMillis() - e[1] < ARP_TTL) {
            out.send(new Frame(e[0], out.mac, Packets.ETH_IP, p.toBytes()));
            return;
        }
        List<Pending> l = pending.get(nh);
        boolean first = (l == null);
        if (first) { l = new ArrayList<>(); pending.put(nh, l); }
        l.add(new Pending(p, out, origIn));
        if (first) {
            sendArpRequest(out, nh);
            sched.schedule(() -> arpRetry(nh, 1), arpDelay(), TimeUnit.MILLISECONDS);
        }
    }

    private void sendArpRequest(Iface out, int target) {
        out.send(new Frame(Util.BCAST_MAC, out.mac, Packets.ETH_ARP, new Arp(1, out.mac, out.ip, 0, target).toBytes()));
    }

    private synchronized void arpRetry(int nh, int attempt) {
        if (!alive) return;
        List<Pending> l = pending.get(nh);
        if (l == null) return;
        if (holding) { sched.schedule(() -> arpRetry(nh, attempt), arpDelay(), TimeUnit.MILLISECONDS); return; }
        if (attempt >= 3) {
            pending.remove(nh);
            evt("ARP", "no reply for " + Util.ipStr(nh) + " : host unreachable");
            for (Pending x : l) if (forwarding && x.origIn != null) icmpError(Icmp.UNREACH, 1, x.p, x.origIn);
            return;
        }
        sendArpRequest(l.get(0).out, nh);
        sched.schedule(() -> arpRetry(nh, attempt + 1), arpDelay(), TimeUnit.MILLISECONDS);
    }

    private void onArp(Iface in, byte[] payload) {
        Arp a = Arp.parse(payload);
        if (a == null) return;
        boolean forMe = a.tip == in.ip;
        if (forMe || arp.containsKey(a.sip)) learn(a.sip, a.smac);
        if (a.op == 1 && forMe)
            in.send(new Frame(a.smac, in.mac, Packets.ETH_ARP, new Arp(2, in.mac, in.ip, a.smac, a.sip).toBytes()));
    }

    private void learn(int ip, long mac) {
        long[] old = arp.put(ip, new long[]{mac, System.currentTimeMillis()});
        if (old == null || old[0] != mac) evt("ARP", "cache: " + Util.ipStr(ip) + " is-at " + Util.macStr(mac));
        List<Pending> l = pending.remove(ip);
        if (l != null) for (Pending x : l) x.out.send(new Frame(mac, x.out.mac, Packets.ETH_IP, x.p.toBytes()));
    }

    // ---------------------------------------------------------------- UDP / name service
    protected void bind(int port, BiConsumer<Ip, Udp> h) { udpBind.put(port, h); }

    protected void replyUdp(Ip p, Udp u, String text) {
        sendLocal(p.src, 64, Packets.P_UDP, new Udp(u.dport, u.sport, text.getBytes(StandardCharsets.UTF_8)).toBytes());
    }

    /** Send one datagram and wait for one reply datagram. */
    protected String udpRequest(int dst, int dport, String text, int timeoutMs) {
        int sport = 40000 + (ports.getAndIncrement() % 5000);
        BlockingQueue<String> q = new LinkedBlockingQueue<>();
        bind(sport, (p, u) -> q.offer(u.text()));
        try {
            if (!sendLocal(dst, 64, Packets.P_UDP, new Udp(sport, dport, text.getBytes(StandardCharsets.UTF_8)).toBytes())) return null;
            return pollSlow(q, timeoutMs);
        } catch (InterruptedException e) { return null; }
        finally { udpBind.remove(sport); }
    }

    private void bindDns() {
        bind(PORT_DNS, (p, u) -> {
            String[] t = u.text().split(" ");
            if (t.length == 2 && t[0].equals("Q")) {
                Integer ip = topo.dnsRecords.get(t[1].toLowerCase());
                evt("DNS", "query " + t[1] + " from " + Util.ipStr(p.src) + " -> " + (ip == null ? "NXDOMAIN" : Util.ipStr(ip)));
                replyUdp(p, u, ip == null ? "NX " + t[1] : "A " + t[1] + " " + Util.ipStr(ip));
            }
        });
    }

    protected int resolve(String s) {
        if (Util.isIp(s)) return Util.ip(s);
        String k = s.toLowerCase();
        Integer c = dnsCache.get(k);
        if (c != null) return c;
        if (name.equals(topo.dnsNode)) { Integer r = topo.dnsRecords.get(k); return r == null ? 0 : r; }
        if (topo.dnsIp == 0) return 0;
        String r = udpRequest(topo.dnsIp, PORT_DNS, "Q " + k, 1500);
        if (r == null && alive && !holding) r = udpRequest(topo.dnsIp, PORT_DNS, "Q " + k, 1500);
        if (r != null && r.startsWith("A ")) {
            int ip = Util.ip(r.split(" ")[2]);
            dnsCache.put(k, ip);
            evt("DNS", "resolved " + k + " = " + Util.ipStr(ip) + " (cached)");
            return ip;
        }
        return 0;
    }
    protected String label(int ip) { String o = topo.ipOwner.get(ip); return o == null ? Util.ipStr(ip) : o + " (" + Util.ipStr(ip) + ")"; }

    // ---------------------------------------------------------------- applications
    /** Wait for an ICMP event with this seq. Timeouts stretch with the link delay and freeze while paused. */
    private IcmpEv waitFor(BlockingQueue<IcmpEv> q, int seq, long ms) throws InterruptedException {
        int fg = flushGen;
        long end = System.currentTimeMillis() + ms + 14L * delayMs;
        while (true) {
            if (flushGen != fg || !alive) return null;
            long left = end - System.currentTimeMillis();
            if (left <= 0) return null;
            IcmpEv e = q.poll(Math.min(left, 100), TimeUnit.MILLISECONDS);
            if (e == null) { if (holding) end += 100; continue; }
            if (e.seq == seq) return e;
        }
    }
    private <T> T pollSlow(BlockingQueue<T> q, long ms) throws InterruptedException {
        int fg = flushGen;
        long end = System.currentTimeMillis() + ms + 14L * delayMs;
        while (true) {
            if (flushGen != fg || !alive) return null;
            long left = end - System.currentTimeMillis();
            if (left <= 0) return null;
            T v = q.poll(Math.min(left, 100), TimeUnit.MILLISECONDS);
            if (v != null) return v;
            if (holding) end += 100;
        }
    }
    private long arpDelay() { return 500 + 4L * delayMs; }

    private void doPing(String target, int count) throws InterruptedException {
        int dst = resolve(target);
        if (dst == 0) { out("ping: unknown host " + target); return; }
        int id = ids.incrementAndGet();
        BlockingQueue<IcmpEv> q = new LinkedBlockingQueue<>();
        icmpWait.put(id, q);
        try {
            out("PING " + target + " (" + Util.ipStr(dst) + ") 32 bytes of data");
            int ok = 0;
            for (int seq = 1; seq <= count; seq++) {
                long t0 = System.nanoTime();
                if (!sendLocal(dst, 64, Packets.P_ICMP, new Icmp(Icmp.ECHO_REQ, 0, id, seq, new byte[32]).toBytes())) { out("ping: network is unreachable"); break; }
                IcmpEv e = waitFor(q, seq, 2500);
                if (e == null) out("seq=" + seq + " request timed out");
                else {
                    double ms = (e.nanos - t0) / 1e6;
                    if (e.type == 0) { ok++; out(String.format("Reply from %s: seq=%d ttl=%d time=%.2f ms", Util.ipStr(e.src), seq, e.ttl, ms)); }
                    else if (e.type == Icmp.TIME_EXC) out("From " + label(e.src) + ": seq=" + seq + " Time to live exceeded");
                    else out("From " + label(e.src) + ": seq=" + seq + " Destination unreachable (" + (e.code == 0 ? "network" : e.code == 1 ? "host" : "port") + ")");
                }
                if (seq < count) Thread.sleep(400 + delayMs);
            }
            out(String.format("--- %s ping statistics: %d sent, %d received, %d%% loss", target, count, ok, (count - ok) * 100 / count));
        } finally { icmpWait.remove(id); }
    }

    private void doTrace(String target) throws InterruptedException {
        int dst = resolve(target);
        if (dst == 0) { out("traceroute: unknown host " + target); return; }
        int id = ids.incrementAndGet();
        BlockingQueue<IcmpEv> q = new LinkedBlockingQueue<>();
        icmpWait.put(id, q);
        try {
            out("traceroute to " + target + " (" + Util.ipStr(dst) + "), 12 hops max");
            int misses = 0;
            for (int ttl = 1; ttl <= 12; ttl++) {
                long t0 = System.nanoTime();
                if (!sendLocal(dst, ttl, Packets.P_ICMP, new Icmp(Icmp.ECHO_REQ, 0, id, ttl, new byte[16]).toBytes())) { out("traceroute: network is unreachable"); return; }
                IcmpEv e = waitFor(q, ttl, 2000);
                if (e == null) { out(String.format("%2d  *  (no reply)", ttl)); if (++misses >= 3) { out("giving up"); return; } continue; }
                misses = 0;
                String ms = String.format("%.2f ms", (e.nanos - t0) / 1e6);
                if (e.type == Icmp.TIME_EXC) out(String.format("%2d  %-28s %s", ttl, label(e.src), ms));
                else if (e.type == 0) { out(String.format("%2d  %-28s %s  <- destination reached", ttl, label(e.src), ms)); return; }
                else { out(String.format("%2d  %-28s %s  !unreachable", ttl, label(e.src), ms)); return; }
            }
        } finally { icmpWait.remove(id); }
    }

    private void doMsg(String target, String text) {
        int dst = resolve(target);
        if (dst == 0) { out("msg: unknown host " + target); return; }
        String r = udpRequest(dst, PORT_MSG, "MSG " + text, 3000);
        out(r == null ? "msg: no acknowledgement from " + target : "message delivered to " + label(dst) + " (ack received)");
    }

    protected void dumpRoutes() {
        List<Route> l;
        synchronized (this) { l = new ArrayList<>(rt.list); }
        l.sort(Comparator.comparingInt((Route r) -> r.net).thenComparingInt(r -> r.len));
        out("Routing table of " + name);
        for (Route r : l)
            out(String.format("  %c  %-18s %-20s dev %-5s metric %s", r.type, r.cidr(),
                r.nh == 0 ? "directly connected" : "via " + Util.ipStr(r.nh), r.iface.name, r.metric >= RouteTable.INF ? "16 (unreachable)" : r.metric));
    }

    @Override protected boolean onCommand(String[] a) {
        String c = a[0].toUpperCase();
        try {
            switch (c) {
                case "PING": if (!alive) { out("node is down"); return true; } doPing(a[1], a.length > 2 ? Integer.parseInt(a[2]) : 4); return true;
                case "TRACE": if (!alive) { out("node is down"); return true; } doTrace(a[1]); return true;
                case "MSG": {
                    if (!alive) { out("node is down"); return true; }
                    StringBuilder sb = new StringBuilder();
                    for (int i = 2; i < a.length; i++) sb.append(i > 2 ? " " : "").append(a[i]);
                    doMsg(a[1], sb.toString()); return true;
                }
                case "LOOKUP": {
                    int ip = resolve(a[1]);
                    out(ip == 0 ? a[1] + ": NXDOMAIN / no answer" : a[1] + " = " + Util.ipStr(ip)); return true;
                }
                case "ROUTES": dumpRoutes(); return true;
                case "ARP": {
                    synchronized (this) {
                        out("ARP cache of " + name + " (" + arp.size() + " entries)");
                        for (Map.Entry<Integer, long[]> e : arp.entrySet())
                            out("  " + Util.ipStr(e.getKey()) + "  " + Util.macStr(e.getValue()[0]) + "  age " + (System.currentTimeMillis() - e.getValue()[1]) / 1000 + "s");
                    }
                    return true;
                }
                default: return false;
            }
        } catch (InterruptedException e) { return true; }
    }

    // used by Host
    protected void bindMessageService() {
        bind(PORT_MSG, (p, u) -> {
            String t = u.text();
            if (t.startsWith("MSG ")) {
                out("MESSAGE from " + label(p.src) + ": " + t.substring(4));
                replyUdp(p, u, "ACK");
            }
        });
    }
}
