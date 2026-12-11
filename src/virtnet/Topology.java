package virtnet;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Parses the topology file: nodes, interfaces, addresses, links, UDP ports, DNS records. */
public class Topology {
    public static class IfaceSpec {
        public String node, name; public int ip, prefix; public long mac; public int port; public IfaceSpec peer;
        public String full() { return node + "." + name; }
    }
    public static class NodeSpec {
        public String name, type; public int index, gw, x = -1, y = -1;
        public final List<IfaceSpec> ifs = new ArrayList<>();
        public IfaceSpec iface(String n) { for (IfaceSpec i : ifs) if (i.name.equalsIgnoreCase(n)) return i; return null; }
    }

    public static final int BASE_PORT = 21000;
    public final Map<String, NodeSpec> nodes = new LinkedHashMap<>();
    public final List<IfaceSpec[]> links = new ArrayList<>();
    public String dnsNode; public int dnsIp;
    public final Map<Integer, String> ipOwner = new HashMap<>();
    public final Map<String, Integer> dnsRecords = new LinkedHashMap<>();

    public NodeSpec find(String n) {
        for (NodeSpec s : nodes.values()) if (s.name.equalsIgnoreCase(n)) return s;
        return null;
    }

    public static Topology load(String path) throws IOException {
        Topology t = new Topology();
        List<String[]> rawLinks = new ArrayList<>();
        for (String line : Files.readAllLines(Paths.get(path))) {
            int h = line.indexOf('#'); if (h >= 0) line = line.substring(0, h);
            line = line.trim(); if (line.isEmpty()) continue;
            String[] tk = line.split("\\s+");
            switch (tk[0].toLowerCase()) {
                case "host": case "switch": case "router": {
                    NodeSpec n = new NodeSpec(); n.type = tk[0].toLowerCase(); n.name = tk[1];
                    for (int i = 2; i < tk.length; i++) {
                        if (tk[i].equals("gw")) n.gw = Util.ip(tk[++i]);
                        else if (tk[i].equals("pos")) { n.x = Integer.parseInt(tk[++i]); n.y = Integer.parseInt(tk[++i]); }
                        else if (tk[i].contains("/")) {
                            IfaceSpec s = new IfaceSpec(); s.node = n.name; s.name = "eth" + n.ifs.size();
                            String[] a = tk[i].split("/"); s.ip = Util.ip(a[0]); s.prefix = Integer.parseInt(a[1]);
                            n.ifs.add(s);
                        }
                    }
                    t.nodes.put(n.name, n); break;
                }
                case "link": rawLinks.add(new String[]{tk[1], tk[2]}); break;
                case "dns": t.dnsNode = tk[1]; break;
                default: throw new IOException("unknown directive: " + line);
            }
        }
        int idx = 1;
        for (NodeSpec n : t.nodes.values()) n.index = idx++;
        for (String[] l : rawLinks) {
            IfaceSpec a = t.endpoint(l[0]), b = t.endpoint(l[1]);
            a.peer = b; b.peer = a; t.links.add(new IfaceSpec[]{a, b});
        }
        int port = BASE_PORT;
        for (NodeSpec n : t.nodes.values()) {
            int k = 0;
            for (IfaceSpec i : n.ifs) { i.mac = Util.mac(n.index, k++); i.port = port++; }
        }
        for (NodeSpec n : t.nodes.values()) {
            for (IfaceSpec i : n.ifs) if (i.ip != 0) t.ipOwner.put(i.ip, n.name);
            if (!n.type.equals("switch") && !n.ifs.isEmpty())
                t.dnsRecords.put(n.name.toLowerCase() + ".virt", n.ifs.get(0).ip);
        }
        if (t.dnsNode != null) {
            NodeSpec d = t.find(t.dnsNode);
            if (d == null) throw new IOException("dns node not found: " + t.dnsNode);
            t.dnsNode = d.name; t.dnsIp = d.ifs.get(0).ip;
        }
        return t;
    }

    private IfaceSpec endpoint(String s) throws IOException {
        String[] p = s.split("\\.", 2);
        NodeSpec n = find(p[0]);
        if (n == null) throw new IOException("link: unknown node " + p[0]);
        if (p.length == 2) {
            IfaceSpec i = n.iface(p[1]);
            if (i == null && n.type.equals("switch")) i = newPort(n, p[1]);
            if (i == null) throw new IOException("link: unknown interface " + s);
            if (i.peer != null) throw new IOException("link: interface already linked " + s);
            return i;
        }
        for (IfaceSpec i : n.ifs) if (i.peer == null) return i;
        if (n.type.equals("switch")) return newPort(n, "p" + (n.ifs.size() + 1));
        throw new IOException("link: no free interface on " + n.name);
    }
    private IfaceSpec newPort(NodeSpec n, String name) {
        IfaceSpec i = new IfaceSpec(); i.node = n.name; i.name = name; n.ifs.add(i); return i;
    }
}
