package virtnet;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.TimeUnit;
import virtnet.Packets.*;
import virtnet.RouteTable.Route;

/**
 * Router running a RIP-style distance-vector protocol.
 * Split-horizon modes: 0 = off (no poisoning, no triggered updates), 1 = simple split horizon, 2 = poison reverse.
 */
public class Router extends IpNode {
    public static final int PERIOD = Integer.getInteger("virtnet.period", 3000);
    static final int TIMEOUT = PERIOD * 3, GC = PERIOD * 2, INF = RouteTable.INF;
    private volatile int splitMode = 2;
    private boolean triggerPending;

    public Router(Topology.NodeSpec s, Topology t) { super(s, t); }

    @Override protected void initRoutes() { forwarding = true; initConnected(); }

    @Override protected void onStart() {
        super.onStart();
        schedule();
    }
    private void schedule() {
        sched.schedule(() -> guard(() -> { if (alive && !holding) { sendUpdates(); pushRoutes(); } }), 200 + rnd.nextInt(300), TimeUnit.MILLISECONDS);
        sched.scheduleAtFixedRate(() -> guard(() -> { if (alive && !holding) { sendUpdates(); pushRoutes(); } }),
            rnd.nextInt(PERIOD) + 500, PERIOD, TimeUnit.MILLISECONDS);
        sched.scheduleAtFixedRate(() -> guard(this::expire), 1000, 1000, TimeUnit.MILLISECONDS);
    }
    private void guard(Runnable r) { try { r.run(); } catch (Throwable t) { evt("LOG", "timer error " + t); } }
    private void safeTrigger() { guard(() -> { synchronized (this) { triggerPending = false; } if (alive) { sendUpdates(); pushRoutes(); } }); }

    @Override protected void onRevive() { super.onRevive(); sched.schedule(this::safeTrigger, 300, TimeUnit.MILLISECONDS); }

    private void chg(Route r, String what) { evt("ROUTE", r.cidr() + " " + what); }

    private synchronized void trigger() {
        if (triggerPending || splitMode == 0) return;
        triggerPending = true;
        sched.schedule(this::safeTrigger, 100 + rnd.nextInt(200), TimeUnit.MILLISECONDS);
    }

    // ---------------------------------------------------------------- sending updates
    private synchronized void sendUpdates() {
        if (!alive) return;
        for (Iface out : ifs) {
            if (!out.up) continue;
            List<int[]> es = new ArrayList<>();
            for (Route r : rt.list) {
                int m = Math.min(r.metric, INF);
                if (r.iface == out) {                       // route learned via / attached to this interface
                    if (splitMode == 1) continue;           // simple split horizon: do not advertise back
                    if (splitMode == 2) m = INF;            // poison reverse
                }
                if (m >= INF && splitMode == 0) continue;   // no poisoning: unreachable routes are silently dropped
                es.add(new int[]{r.net, r.len, m});
            }
            if (es.isEmpty()) continue;
            ByteBuffer b = ByteBuffer.allocate(2 + 6 * es.size());
            b.putShort((short) es.size());
            for (int[] e : es) b.putInt(e[0]).put((byte) e[1]).put((byte) e[2]);
            Ip p = new Ip(out.ip, Util.BCAST_IP, 1, Packets.P_RIP, b.array());
            out.send(new Frame(Util.BCAST_MAC, out.mac, Packets.ETH_IP, p.toBytes()));
        }
    }

    // ---------------------------------------------------------------- receiving updates (Bellman-Ford)
    @Override protected void onRip(Iface in, Ip p) {
        ByteBuffer b = ByteBuffer.wrap(p.payload);
        int n = b.getShort() & 0xFFFF;
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (int i = 0; i < n; i++) {
            int net = b.getInt(), len = b.get() & 255, adv = b.get() & 255;
            int m = Math.min(adv + 1, INF);
            Route r = rt.find(net, len);
            if (r == null) {
                if (m < INF) { Route nr = new Route(net, len, p.src, in, m, 'R'); rt.add(nr); chg(nr, "learned via " + Util.ipStr(p.src) + " metric " + m); changed = true; }
                continue;
            }
            if (r.type == 'C') {
                if (r.metric < INF || m >= INF) continue;                 // working connected route wins
                r.type = 'R'; r.nh = p.src; r.iface = in; r.metric = m; r.updated = now; r.garbageAt = 0;
                chg(r, "learned via " + Util.ipStr(p.src) + " metric " + m + " (replaces failed connected route)"); changed = true;
            } else if (r.nh == p.src && r.iface == in) {                  // update from current next hop: always believe it
                r.updated = now;
                if (m != r.metric) {
                    chg(r, "metric " + r.metric + " -> " + m + " via " + Util.ipStr(p.src));
                    r.metric = m; r.garbageAt = (m >= INF) ? now : 0; changed = true;
                }
            } else if (m < r.metric) {                                    // better path through another neighbour
                chg(r, "metric " + r.metric + " -> " + m + " via " + Util.ipStr(p.src) + " (better path)");
                r.nh = p.src; r.iface = in; r.metric = m; r.updated = now; r.garbageAt = 0; changed = true;
            }
        }
        if (changed) { trigger(); pushRoutes(); }
    }

    // ---------------------------------------------------------------- timers / failures
    private void refreshTimers() { long now = System.currentTimeMillis(); for (Route r : rt.list) if (r.type == 'R' && r.metric < INF) r.updated = now; }
    @Override protected void onResume() { refreshTimers(); }

    private synchronized void expire() {
        if (!alive) return;
        if (holding) { refreshTimers(); return; }      // paused: routes must not age
        long now = System.currentTimeMillis();
        boolean ch = false;
        for (Iterator<Route> it = rt.list.iterator(); it.hasNext(); ) {
            Route r = it.next();
            if (r.type != 'R') continue;
            if (r.metric < INF && now - r.updated > TIMEOUT + 6L * delayMs) {
                r.metric = INF; r.garbageAt = now; chg(r, "timed out (no update from " + Util.ipStr(r.nh) + "), marked unreachable"); ch = true;
            } else if (r.metric >= INF && r.garbageAt > 0 && now - r.garbageAt > GC) {
                it.remove(); chg(r, "removed from table"); ch = true;
            }
        }
        if (ch) { trigger(); pushRoutes(); }
    }

    @Override protected void onLinkChange(Iface i, boolean up) {
        long now = System.currentTimeMillis();
        if (!up) {
            for (Route r : rt.list)
                if (r.iface == i && r.metric < INF) {
                    r.metric = INF; if (r.type == 'R') r.garbageAt = now;
                    chg(r, "interface " + i.name + " down -> unreachable");
                }
        } else {
            int net = i.ip & Util.mask(i.prefix);
            Route r = rt.find(net, i.prefix);
            if (r == null) { r = new Route(net, i.prefix, 0, i, 0, 'C'); rt.add(r); }
            else { r.type = 'C'; r.nh = 0; r.iface = i; r.metric = 0; r.updated = now; r.garbageAt = 0; }
            chg(r, "interface " + i.name + " up -> connected");
        }
        trigger(); pushRoutes();
    }

    @Override protected boolean onCommand(String[] a) {
        if (a[0].equalsIgnoreCase("SPLIT")) {
            switch (a[1].toLowerCase()) {
                case "off": splitMode = 0; break;
                case "simple": splitMode = 1; break;
                default: splitMode = 2;
            }
            evt("LOG", "split horizon = " + (splitMode == 0 ? "OFF (no poison, no triggered updates)" : splitMode == 1 ? "simple" : "poison reverse + triggered updates"));
            return true;
        }
        return super.onCommand(a);
    }
}
