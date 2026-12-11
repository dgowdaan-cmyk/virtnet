package virtnet;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Central TCP monitor: every node connects here, sends events, and receives control commands. */
public class Monitor {
    public static final class Event {
        public final long t = System.currentTimeMillis();
        public final String kind, node, detail;
        Event(String k, String n, String d) { kind = k; node = n; detail = d; }
    }
    private static final class Conn {
        final Socket s; final PrintWriter w; String name;
        Conn(Socket s) throws IOException { this.s = s; w = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)); }
        synchronized void send(String l) { w.print(l + "\n"); w.flush(); }
    }

    public final Topology topo;
    public int port;
    private ServerSocket ss;
    private final Map<String, Conn> conns = new ConcurrentHashMap<>();
    private final List<Consumer<Event>> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, CountDownLatch> latches = new ConcurrentHashMap<>();
    private final Map<String, String> states = new ConcurrentHashMap<>(), linkStates = new ConcurrentHashMap<>(), routes = new ConcurrentHashMap<>();
    private final AtomicInteger tok = new AtomicInteger(1);

    public Monitor(Topology t) { topo = t; }

    public Monitor start(int preferredPort) throws IOException {
        try { ss = new ServerSocket(preferredPort, 50, InetAddress.getLoopbackAddress()); }
        catch (IOException e) { ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress()); }
        port = ss.getLocalPort();
        Thread t = new Thread(() -> {
            while (!ss.isClosed()) {
                try { Conn c = new Conn(ss.accept()); Thread r = new Thread(() -> read(c), "mon-reader"); r.setDaemon(true); r.start(); }
                catch (IOException e) { break; }
            }
        }, "mon-accept");
        t.setDaemon(true); t.start();
        return this;
    }

    private void read(Conn c) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.s.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t", 4);
                if (p[0].equals("HELLO") && p.length >= 2) { c.name = p[1]; conns.put(c.name, c); }
                else if (p[0].equals("E") && p.length >= 3) handle(new Event(p[1], p[2], p.length > 3 ? p[3] : ""));
            }
        } catch (IOException e) { /* closed */ }
        if (c.name != null) conns.remove(c.name, c);
    }

    private void handle(Event e) {
        switch (e.kind) {
            case "STATE": states.put(e.node, e.detail); break;
            case "LINK": { String[] d = e.detail.split("\t"); linkStates.put(e.node + "." + d[0], d[1]); break; }
            case "RT": routes.put(e.node, e.detail); break;
            case "HOLD": { String[] d = e.detail.split("\t", 4); waitQ.add(new String[]{e.node, d[0], d.length > 1 ? d[1] : ""}); break; }
            case "DONE": { CountDownLatch l = latches.get(e.detail); if (l != null) l.countDown(); break; }
            default: break;
        }
        for (Consumer<Event> l : listeners) { try { l.accept(e); } catch (Throwable ignored) { } }
    }

    public void addListener(Consumer<Event> l) { listeners.add(l); }
    public boolean isAlive(String node) { return !"down".equals(states.get(node)); }
    public boolean linkDown(Topology.IfaceSpec i) { return "down".equals(linkStates.get(i.full())); }
    public String routesOf(String node) { return routes.get(node); }
    public int connected() { return conns.size(); }

    public boolean awaitNodes(int n, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (conns.size() < n && System.currentTimeMillis() < end) { try { Thread.sleep(50); } catch (InterruptedException e) { return false; } }
        return conns.size() >= n;
    }

    /** Run a command on a node and wait for it to finish. */
    public boolean exec(String node, String cmd, long timeoutMs) {
        if (node == null) return false;
        Conn c = conns.get(node);
        if (c == null) return false;
        String t = String.valueOf(tok.getAndIncrement());
        CountDownLatch l = new CountDownLatch(1);
        latches.put(t, l);
        c.send(t + "\t" + cmd);
        try { return l.await(timeoutMs, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { return false; }
        finally { latches.remove(t); }
    }
    public volatile boolean holding; public volatile int speed;
    private final java.util.concurrent.ConcurrentLinkedQueue<String[]> waitQ = new java.util.concurrent.ConcurrentLinkedQueue<>();   // {node, iface, tag}
    /** Release ONLY the oldest waiting packet (one hop of one packet). Returns false if nothing is waiting. */
    public boolean stepOne() { return stepOne(true); }
    public boolean stepOne(boolean includeRip) {
        while (true) {
            String[] w = waitQ.poll();
            if (w == null) return false;
            if (!isAlive(w[0])) continue;
            if (!includeRip && "RIP".equals(w[2])) {
                post(w[0], "STEP1 " + w[1]);
                continue;
            }
            post(w[0], "STEP1 " + w[1]);
            handle(new Event("MODE", w[0], "step1\t" + w[2]));
            return true;
        }
    }
    /** Slow motion: delay (ms) every frame spends on each link. */
    public void setSpeed(int ms) { speed = ms; broadcast("SPEED " + ms); handle(new Event("MODE", "*", "speed\t" + ms)); }
    /** Pause: every frame is held at its sender until step() or resume. */
    public void setHold(boolean on) { holding = on; if (!on) waitQ.clear(); broadcast("HOLD " + (on ? "on" : "off")); handle(new Event("MODE", "*", on ? "hold" : "live")); }
    /** Release every waiting frame by exactly one hop. */
    public void step() { waitQ.clear(); broadcast("STEP"); handle(new Event("MODE", "*", "step")); }
    /** Discard every frame that is waiting at a sender (Packet Tracer 'Reset Simulation'). */
    public void reset() { broadcast("FLUSH"); waitQ.clear(); handle(new Event("MODE", "*", "reset")); }
    public void post(String node, String cmd) { Conn c = conns.get(node); if (c != null) c.send("0\t" + cmd); }
    public void broadcast(String cmd) { for (Conn c : conns.values()) c.send("0\t" + cmd); }
    public void setLink(Topology.IfaceSpec[] l, boolean up) {
        if (l == null) return;
        for (Topology.IfaceSpec i : l) exec(i.node, "LINK " + i.name + " " + (up ? "up" : "down"), 5000);
    }
    public Topology.IfaceSpec[] findLink(String a, String b) {
        for (Topology.IfaceSpec[] l : topo.links)
            if ((l[0].node.equalsIgnoreCase(a) && l[1].node.equalsIgnoreCase(b)) || (l[0].node.equalsIgnoreCase(b) && l[1].node.equalsIgnoreCase(a))) return l;
        return null;
    }
    public void close() { try { ss.close(); } catch (Exception e) { } }
}
