package virtnet;

import java.util.*;

/** Forwarding table with longest-prefix-match lookup. Callers synchronise on the owning node. */
public class RouteTable {
    public static final int INF = 16;
    public static class Route {
        public int net, len, nh, metric; public Iface iface; public char type; // C connected, R rip, S static
        public long updated, garbageAt;
        public Route(int net, int len, int nh, Iface iface, int metric, char type) {
            this.net = net; this.len = len; this.nh = nh; this.iface = iface; this.metric = metric; this.type = type;
            updated = System.currentTimeMillis();
        }
        public String cidr() { return Util.cidr(net, len); }
    }
    public final List<Route> list = new ArrayList<>();

    public void add(Route r) { list.add(r); }
    public void clear() { list.clear(); }
    public Route find(int net, int len) {
        for (Route r : list) if (r.net == net && r.len == len) return r;
        return null;
    }
    /** Longest-prefix match over usable routes (metric < 16, interface up). */
    public Route lookup(int dst) {
        Route best = null;
        for (Route r : list) {
            if (r.metric >= INF) continue;
            if (r.iface != null && !r.iface.up) continue;
            if ((dst & Util.mask(r.len)) != r.net) continue;
            if (best == null || r.len > best.len || (r.len == best.len && r.metric < best.metric)) best = r;
        }
        return best;
    }
}
