package virtnet;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import virtnet.Packets.Frame;

/** Base class of every emulated device (host, switch, router). */
public abstract class Node {
    public final String name; public final Topology.NodeSpec spec; public final Topology topo;
    protected final List<Iface> ifs = new ArrayList<>();
    protected final Map<String, Iface> ifByName = new HashMap<>();
    public volatile boolean alive = true;
    public volatile int lossPct = 0;
    public volatile int delayMs = 0;          // link delay (slow motion)
    public volatile boolean holding = false;  // pause / step mode
    private ScheduledExecutorService linkSched;
    public final Random rnd = new Random();
    protected ScheduledExecutorService sched;
    private MonitorClient mon;
    public Runnable onMonitorLost = () -> {};

    protected Node(Topology.NodeSpec s, Topology t) {
        spec = s; topo = t; name = s.name;
        for (Topology.IfaceSpec is : s.ifs) { Iface i = new Iface(this, is); ifs.add(i); ifByName.put(i.name.toLowerCase(), i); }
    }

    public static Node create(Topology.NodeSpec s, Topology t) {
        switch (s.type) {
            case "host": return new Host(s, t);
            case "router": return new Router(s, t);
            case "switch": return new Switch(s, t);
            default: throw new IllegalArgumentException("node type " + s.type);
        }
    }

    public void start(int monPort) throws IOException {
        linkSched = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, name + "-link"); t.setDaemon(true); return t; });
        sched = Executors.newScheduledThreadPool(2, r -> { Thread t = new Thread(r, name + "-timer"); t.setDaemon(true); return t; });
        for (Iface i : ifs) i.open();
        mon = new MonitorClient(this, monPort);
        mon.connect();
        synchronized (this) { onStart(); }
        evt("STATE", "up");
    }
    public void stop() {
        if (mon != null) mon.close();
        for (Iface i : ifs) i.close();
        if (sched != null) sched.shutdownNow();
        if (linkSched != null) linkSched.shutdownNow();
    }

    protected abstract void onFrame(Iface in, Frame f);
    protected void onStart() {}
    protected void onKill() {}
    protected void onResume() {}
    ScheduledExecutorService linkSched() { return linkSched; }
    protected void onRevive() {}
    protected void onFlush() {}
    protected void onLinkChange(Iface i, boolean up) {}
    protected boolean onCommand(String[] a) { return false; }

    public void evt(String kind, String detail) {
        if (mon != null) mon.send("E\t" + kind + "\t" + name + "\t" + detail.replace('\n', ' '));
    }
    public void out(String text) { evt("OUT", text); }

    /** A control line from the monitor: "<token>\t<command ...>". Each command runs on its own thread. */
    void control(String line) {
        String[] p = line.split("\t", 2);
        String token = p[0], cmd = p.length > 1 ? p[1] : "";
        Thread t = new Thread(() -> {
            try {
                String[] a = cmd.trim().split("\\s+");
                if (!baseCommand(a) && !onCommand(a) && !token.equals("0")) out("unknown command: " + cmd);
            } catch (Throwable e) { out("error: " + e); }
            finally { if (!token.equals("0")) evt("DONE", token); }
        }, name + "-cmd");
        t.setDaemon(true); t.start();
    }

    private boolean baseCommand(String[] a) {
        switch (a[0].toUpperCase()) {
            case "KILL":
                synchronized (this) { if (!alive) return true; alive = false; onKill(); for (Iface i : ifs) i.dropHeld(); }
                evt("STATE", "down"); return true;
            case "REVIVE":
                synchronized (this) { if (alive) return true; alive = true; onRevive(); }
                evt("STATE", "up"); return true;
            case "LINK": {
                Iface i = ifByName.get(a[1].toLowerCase());
                if (i == null) return true;
                boolean up = a[2].equalsIgnoreCase("up");
                synchronized (this) { i.up = up; onLinkChange(i, up); }
                evt("LINK", i.name + "\t" + (up ? "up" : "down"));
                return true;
            }
            case "SPEED": delayMs = Integer.parseInt(a[1]); return true;
            case "HOLD": {
                boolean on = a[1].equalsIgnoreCase("on");
                holding = on;
                if (!on) { for (Iface i : ifs) i.releaseHeld(delayMs); synchronized (this) { onResume(); } }
                return true;
            }
            case "STEP1": { Iface i = ifByName.get(a[1].toLowerCase()); if (i != null) i.releaseOne(Math.max(delayMs, 300)); return true; }
            case "FLUSH": for (Iface i : ifs) i.dropHeld(); synchronized (this) { onFlush(); } return true;
            case "STEP": for (Iface i : ifs) i.releaseHeld(Math.max(delayMs, 300)); return true;
            case "LOSS": lossPct = Integer.parseInt(a[1]); evt("LOG", "packet loss set to " + lossPct + "%"); return true;
            default: return false;
        }
    }
}
