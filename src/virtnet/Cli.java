package virtnet;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/** Command-line control console and the scripted demo. */
public class Cli {
    private final Monitor mon; private final Topology topo;
    private final Set<String> trace = ConcurrentHashMap.newKeySet();
    private static final String HELP =
        "Commands:\n"
      + "  ping <host> <target> [count]       target = name (h4.virt) or IP\n"
      + "  traceroute <host> <target>\n"
      + "  msg <from> <to> <text...>          send a VMsg message (to = h4.virt or IP)\n"
      + "  lookup <host> <name>               DNS query via the name gateway\n"
      + "  routes <node>   arp <node>   mactable <switch>\n"
      + "  kill <node>   revive <node>        crash / restart a device\n"
      + "  cutlink <a> <b>   restorelink <a> <b>\n"
      + "  loss <percent>                     inject packet loss on every interface\n"
      + "  splithorizon off|simple|poison     routing-protocol mode (off = count-to-infinity demo)\n"
      + "  trace <arp|icmp|udp|rip|fwd|mac|loss ...>|off   show packet-level events\n"
      + "  speed <ms>                         slow motion: delay per link (0 = full speed)\n"
      + "  pause / step / resume              hold every packet at its sender, release one hop per 'step'\n"
      + "  status   topo   demo   help   quit";

    public Cli(Monitor m, Topology t) { mon = m; topo = t; mon.addListener(this::print); }

    private void print(Monitor.Event e) {
        switch (e.kind) {
            case "OUT": System.out.println("[" + e.node + "] " + e.detail); break;
            case "HELLO": case "DONE": case "RT": case "CFG": break;
            case "MODE": {
                String[] m = e.detail.split("\t");
                if (m[0].equals("hold")) System.out.println("   == PAUSED: packets wait at their sender. Type 'step' to move them one hop, 'resume' to continue.");
                else if (m[0].equals("live")) System.out.println("   == RESUMED");
                else if (m[0].equals("reset")) System.out.println("   == simulation reset (waiting packets discarded)");
                else if (m[0].equals("step")) System.out.println("   == STEP: every waiting packet moves one hop");
                else if (m[0].equals("speed")) System.out.println("   == link delay " + m[1] + " ms");
                break;
            }
            case "HOLD": {
                String[] p = e.detail.split("\t", 4);
                if (p.length >= 3 && (!p[1].equals("RIP") || trace.contains("rip"))) System.out.println("   [waiting] " + e.node + "." + p[0] + " : " + p[2]);
                break;
            }
            case "TX": {
                String[] p = e.detail.split("\t", 4);
                if (p.length >= 3 && trace.contains(p[1].toLowerCase())) System.out.println("   ~ " + e.node + "." + p[0] + " : " + p[2]);
                break;
            }
            case "FWD": case "ARP": case "ICMP": case "MAC": case "LOSS":
                if (trace.contains(e.kind.toLowerCase())) System.out.println("   . " + e.node + " " + e.kind.toLowerCase() + ": " + e.detail.replace('\t', ' '));
                break;
            default: System.out.println(String.format("   * %-3s %-5s %s", e.node, e.kind, e.detail.replace('\t', ' ')));
        }
    }

    private String node(String s) { Topology.NodeSpec n = topo.find(s); return n == null ? null : n.name; }

    /** Executes one command line. Returns false when the user asked to quit. */
    public boolean run(String line) {
        line = line.trim();
        if (line.isEmpty()) return true;
        String[] a = line.split("\\s+");
        String c = a[0].toLowerCase();
        try {
            switch (c) {
                case "help": case "?": System.out.println(HELP); break;
                case "quit": case "exit": return false;
                case "demo": demo(); break;
                case "topo": for (Topology.NodeSpec n : topo.nodes.values()) {
                        StringBuilder sb = new StringBuilder();
                        for (Topology.IfaceSpec i : n.ifs) sb.append(i.name).append(i.ip != 0 ? "=" + Util.cidr(i.ip, i.prefix) : "").append("<->").append(i.peer == null ? "-" : i.peer.full()).append("  ");
                        System.out.printf("%-7s %-6s %s%n", n.name, n.type, sb); }
                    break;
                case "status":
                    for (Topology.NodeSpec n : topo.nodes.values()) System.out.printf("%-4s %s%n", n.name, mon.isAlive(n.name) ? "up" : "DOWN");
                    for (Topology.IfaceSpec[] l : topo.links) if (mon.linkDown(l[0]) || mon.linkDown(l[1])) System.out.println("link " + l[0].full() + " <-> " + l[1].full() + " is DOWN");
                    break;
                case "trace":
                    trace.clear();
                    for (int i = 1; i < a.length; i++) if (!a[i].equalsIgnoreCase("off")) trace.add(a[i].toLowerCase());
                    System.out.println("trace: " + (trace.isEmpty() ? "off" : trace)); break;
                case "speed": mon.setSpeed(Integer.parseInt(a[1])); break;
                case "pause": mon.setHold(true); break;
                case "resume": mon.setHold(false); break;
                case "step": mon.step(); break;
                case "reset": mon.reset(); break;
                case "loss": mon.broadcast("LOSS " + Integer.parseInt(a[1])); break;
                case "splithorizon": mon.broadcast("SPLIT " + a[1]); break;
                case "kill": case "revive": { String n = node(a[1]); if (n == null) { System.out.println("unknown node"); break; } mon.exec(n, c.toUpperCase(), 5000); break; }
                case "cutlink": case "restorelink": {
                    Topology.IfaceSpec[] l = mon.findLink(a[1], a[2]);
                    if (l == null) { System.out.println("no such link"); break; }
                    mon.setLink(l, c.equals("restorelink")); break;
                }
                case "ping": case "traceroute": case "msg": case "lookup": case "routes": case "arp": case "mactable": {
                    final String n = node(a[1]);
                    if (n == null) { System.out.println("unknown node " + a[1]); break; }
                    String cmd = c.equals("traceroute") ? "TRACE" : c.toUpperCase();
                    StringBuilder sb = new StringBuilder(cmd);
                    for (int i = 2; i < a.length; i++) sb.append(' ').append(a[i]);
                    final String full = sb.toString();
                    if (mon.holding && !c.equals("routes") && !c.equals("arp") && !c.equals("mactable")) {   // paused: run in background so you can 'step'
                        Thread th = new Thread(() -> mon.exec(n, full, 600000)); th.setDaemon(true); th.start();
                    } else if (!mon.exec(n, full, 90000)) System.out.println("(command timed out or node not connected)");
                    break;
                }
                default: System.out.println("unknown command, type 'help'");
            }
        } catch (ArrayIndexOutOfBoundsException e) { System.out.println("missing argument, type 'help'");
        } catch (Exception e) { System.out.println("error: " + e); }
        return true;
    }

    /** Returns true if the user typed quit/exit, false on stdin EOF. */
    public boolean loop() {
        System.out.println("VirtNet console ready. Type 'help'.");
        Scanner sc = new Scanner(System.in);
        while (true) {
            System.out.print("virtnet> ");
            if (!sc.hasNextLine()) return false;
            if (!run(sc.nextLine())) return true;
        }
    }

    // ---------------------------------------------------------------- scripted demo
    private void banner(String s) { System.out.println("\n==================================================================\n " + s + "\n=================================================================="); }
    private void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { } }
    private void cmd(String s) { System.out.println("\nvirtnet> " + s); run(s); }
    private boolean waitUntil(BooleanSupplier c, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (c.getAsBoolean()) return true; sleep(200); }
        return false;
    }
    private boolean unreachable(String node, String cidr) {
        String rt = mon.routesOf(node);
        if (rt == null) return false;
        for (String row : rt.split("\\|")) { String[] f = row.split(";"); if (f.length == 5 && f[1].equals(cidr)) return Integer.parseInt(f[4]) >= 16; }
        return true;   // no entry at all
    }

    public void demo() {
        int P = Router.PERIOD;
        mon.awaitNodes(topo.nodes.size(), 10000);
        banner("STEP 1 - Distance-vector routing converges (update every " + P + " ms)");
        sleep(P * 2 + 1000);
        cmd("routes R1"); cmd("routes R3");

        banner("STEP 2 - ping h4.virt from H1: DNS gateway lookup, ARP, hop-by-hop forwarding, TTL decrement");
        cmd("trace arp icmp udp fwd");
        cmd("ping H1 h4.virt 2");
        cmd("trace off");
        cmd("arp H1");

        banner("STEP 3 - traceroute (TTL 1,2,3... and ICMP Time Exceeded from each router)");
        cmd("traceroute H1 h4.virt");

        banner("STEP 4 - application message between hosts");
        cmd("msg H1 h3.virt hello from H1 across the virtual network");

        banner("STEP 5 - FAULT: cut the R1-R3 link; routes reconverge through R2");
        cmd("cutlink R1 R3");
        sleep(P + 1500);
        cmd("routes R1");
        cmd("ping H1 h4.virt 3");
        cmd("traceroute H1 h4.virt");
        cmd("restorelink R1 R3");
        sleep(P * 2);
        cmd("traceroute H1 h4.virt");

        banner("STEP 6 - COUNT-TO-INFINITY: split horizon OFF, then cut R3's LAN link (H4's subnet)");
        cmd("splithorizon off");
        cmd("cutlink R3 SW3");
        sleep(P * 2);
        cmd("ping H1 h4.virt 2");
        System.out.println("\n(waiting for metrics to count up to 16 ... watch the ROUTE lines above)");
        waitUntil(() -> unreachable("R1", "192.168.3.0/24"), P * 20L);
        cmd("routes R1");

        banner("STEP 7 - Same failure with POISON REVERSE + triggered updates: converges immediately");
        cmd("restorelink R3 SW3");
        cmd("splithorizon poison");
        sleep(P * 3);
        cmd("cutlink R3 SW3");
        sleep(P);
        cmd("routes R1");
        cmd("ping H1 h4.virt 2");
        cmd("restorelink R3 SW3");
        sleep(P * 2);

        banner("STEP 8 - Router crash: kill R2, neighbours time out its routes");
        cmd("kill R2");
        waitUntil(() -> unreachable("R1", "192.168.2.0/24"), P * 8L);
        cmd("routes R1");
        cmd("ping H1 h4.virt 2");
        cmd("ping H1 192.168.2.10 1");
        cmd("revive R2");
        sleep(P * 3);
        cmd("ping H1 192.168.2.10 2");
        banner("DEMO COMPLETE");
    }
}
