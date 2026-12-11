package virtnet;

import java.util.*;
import virtnet.Packets.Frame;

/** Learning Ethernet switch: learns source MACs, forwards by MAC table, floods unknown/broadcast. */
public class Switch extends Node {
    static final long AGE = Long.getLong("virtnet.macage", 60000);
    private final Map<Long, Object[]> table = new LinkedHashMap<>();   // mac -> {Iface, timestamp}

    public Switch(Topology.NodeSpec s, Topology t) { super(s, t); }

    @Override protected synchronized void onFrame(Iface in, Frame f) {
        long now = System.currentTimeMillis();
        Object[] old = table.put(f.src, new Object[]{in, now});
        if (old == null || old[0] != in) evt("MAC", "learned " + Util.macStr(f.src) + " on port " + in.name);
        Object[] e = f.dst == Util.BCAST_MAC ? null : table.get(f.dst);
        if (e != null && now - (Long) e[1] > AGE) { table.remove(f.dst); e = null; }
        if (e != null) {
            Iface out = (Iface) e[0];
            if (out != in) out.send(f);               // same port: filter
            return;
        }
        for (Iface o : ifs) if (o != in) o.send(f);   // flood
    }

    @Override protected void onLinkChange(Iface i, boolean up) {
        if (!up) table.values().removeIf(v -> v[0] == i);
    }
    @Override protected void onRevive() { table.clear(); }

    @Override protected boolean onCommand(String[] a) {
        if (a[0].equalsIgnoreCase("MACTABLE")) {
            synchronized (this) {
                out("MAC table of " + name + " (" + table.size() + " entries)");
                for (Map.Entry<Long, Object[]> e : table.entrySet())
                    out("  " + Util.macStr(e.getKey()) + "  port " + ((Iface) e.getValue()[0]).name);
            }
            return true;
        }
        return false;
    }
}
