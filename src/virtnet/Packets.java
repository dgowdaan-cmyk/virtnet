package virtnet;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Wire formats: Ethernet-style frame, ARP, IP-style packet, ICMP, UDP-style datagram. */
public final class Packets {
    private Packets() {}
    public static final int ETH_IP = 0x0800, ETH_ARP = 0x0806;
    public static final int P_ICMP = 1, P_UDP = 17, P_RIP = 200;

    static void putMac(ByteBuffer b, long m) { for (int i = 5; i >= 0; i--) b.put((byte) (m >>> (8 * i))); }
    static long getMac(ByteBuffer b) { long m = 0; for (int i = 0; i < 6; i++) m = (m << 8) | (b.get() & 0xFF); return m; }

    /** dstMAC(6) | srcMAC(6) | etherType(2) | payload | CRC32(4) */
    public static final class Frame {
        public final long dst, src; public final int type; public final byte[] payload;
        public Frame(long dst, long src, int type, byte[] payload) { this.dst = dst; this.src = src; this.type = type; this.payload = payload; }
        public byte[] toBytes() {
            ByteBuffer b = ByteBuffer.allocate(14 + payload.length + 4);
            putMac(b, dst); putMac(b, src); b.putShort((short) type); b.put(payload);
            b.putInt((int) Util.crc(b.array(), 0, b.position()));
            return b.array();
        }
        public static Frame parse(byte[] d, int len) {
            if (len < 18) return null;
            int got = ByteBuffer.wrap(d, len - 4, 4).getInt();
            if ((int) Util.crc(d, 0, len - 4) != got) return null;   // CRC check
            ByteBuffer b = ByteBuffer.wrap(d, 0, len - 4);
            long dst = getMac(b), src = getMac(b); int type = b.getShort() & 0xFFFF;
            byte[] pl = new byte[len - 18]; b.get(pl);
            return new Frame(dst, src, type, pl);
        }
    }

    /** op(1) senderMAC(6) senderIP(4) targetMAC(6) targetIP(4); op 1=request 2=reply */
    public static final class Arp {
        public final int op, sip, tip; public final long smac, tmac;
        public Arp(int op, long smac, int sip, long tmac, int tip) { this.op = op; this.smac = smac; this.sip = sip; this.tmac = tmac; this.tip = tip; }
        public byte[] toBytes() {
            ByteBuffer b = ByteBuffer.allocate(21);
            b.put((byte) op); putMac(b, smac); b.putInt(sip); putMac(b, tmac); b.putInt(tip);
            return b.array();
        }
        public static Arp parse(byte[] d) {
            if (d.length < 21) return null;
            ByteBuffer b = ByteBuffer.wrap(d);
            int op = b.get(); long sm = getMac(b); int sip = b.getInt(); long tm = getMac(b); int tip = b.getInt();
            return new Arp(op, sm, sip, tm, tip);
        }
    }

    /** version(1) ttl(1) proto(1) rsv(1) length(2) checksum(2) src(4) dst(4) | payload */
    public static final class Ip {
        public int src, dst, ttl, proto; public byte[] payload;
        public Ip(int src, int dst, int ttl, int proto, byte[] payload) { this.src = src; this.dst = dst; this.ttl = ttl; this.proto = proto; this.payload = payload; }
        public byte[] toBytes() {
            ByteBuffer b = ByteBuffer.allocate(16 + payload.length);
            b.put((byte) 4).put((byte) ttl).put((byte) proto).put((byte) 0)
             .putShort((short) (16 + payload.length)).putShort((short) 0).putInt(src).putInt(dst).put(payload);
            byte[] a = b.array();
            int cs = Util.checksum(a, 0, 16);
            a[6] = (byte) (cs >> 8); a[7] = (byte) cs;
            return a;
        }
        public static Ip parse(byte[] d) {
            if (d.length < 16 || d[0] != 4) return null;
            int len = ((d[4] & 255) << 8) | (d[5] & 255);
            if (len < 16 || len > d.length) return null;
            int stored = ((d[6] & 255) << 8) | (d[7] & 255);
            byte[] h = Arrays.copyOf(d, 16); h[6] = 0; h[7] = 0;
            if (Util.checksum(h, 0, 16) != stored) return null;         // header checksum
            ByteBuffer b = ByteBuffer.wrap(d, 8, 8);
            int src = b.getInt(), dst = b.getInt();
            return new Ip(src, dst, d[1] & 255, d[2] & 255, Arrays.copyOfRange(d, 16, len));
        }
    }

    /** type(1) code(1) id(2) seq(2) | data */
    public static final class Icmp {
        public static final int ECHO_REPLY = 0, UNREACH = 3, ECHO_REQ = 8, TIME_EXC = 11;
        public final int type, code, id, seq; public final byte[] data;
        public Icmp(int type, int code, int id, int seq, byte[] data) { this.type = type; this.code = code; this.id = id; this.seq = seq; this.data = data; }
        public byte[] toBytes() {
            ByteBuffer b = ByteBuffer.allocate(6 + data.length);
            b.put((byte) type).put((byte) code).putShort((short) id).putShort((short) seq).put(data);
            return b.array();
        }
        public static Icmp parse(byte[] d) {
            if (d.length < 6) return null;
            ByteBuffer b = ByteBuffer.wrap(d);
            int t = b.get() & 255, c = b.get() & 255, id = b.getShort() & 0xFFFF, seq = b.getShort() & 0xFFFF;
            return new Icmp(t, c, id, seq, Arrays.copyOfRange(d, 6, d.length));
        }
        public static String name(int t) {
            switch (t) { case 0: return "echo-reply"; case 3: return "dest-unreachable"; case 8: return "echo-request"; case 11: return "time-exceeded"; default: return "type" + t; }
        }
    }

    /** srcPort(2) dstPort(2) | data */
    public static final class Udp {
        public final int sport, dport; public final byte[] data;
        public Udp(int sport, int dport, byte[] data) { this.sport = sport; this.dport = dport; this.data = data; }
        public byte[] toBytes() {
            ByteBuffer b = ByteBuffer.allocate(4 + data.length);
            b.putShort((short) sport).putShort((short) dport).put(data);
            return b.array();
        }
        public static Udp parse(byte[] d) {
            if (d.length < 4) return null;
            ByteBuffer b = ByteBuffer.wrap(d);
            int s = b.getShort() & 0xFFFF, p = b.getShort() & 0xFFFF;
            return new Udp(s, p, Arrays.copyOfRange(d, 4, d.length));
        }
        public String text() { return new String(data, StandardCharsets.UTF_8); }
    }

    /** Returns {tag, text} describing a frame for the monitor/trace. */
    public static String[] describe(Frame f) {
        String l2 = "  [" + Util.macStr(f.src) + " > " + (f.dst == Util.BCAST_MAC ? "FF:FF:FF:FF:FF:FF" : Util.macStr(f.dst)) + "]";
        if (f.type == ETH_ARP) {
            Arp a = Arp.parse(f.payload);
            if (a == null) return new String[]{"ARP", "malformed" + l2};
            String t = a.op == 1 ? "ARP who-has " + Util.ipStr(a.tip) + " tell " + Util.ipStr(a.sip)
                                  : "ARP reply " + Util.ipStr(a.sip) + " is-at " + Util.macStr(a.smac);
            return new String[]{"ARP", t + l2};
        }
        Ip p = Ip.parse(f.payload);
        if (p == null) return new String[]{"IP", "bad packet" + l2};
        String ends = Util.ipStr(p.src) + " > " + (p.dst == Util.BCAST_IP ? "BROADCAST" : Util.ipStr(p.dst)) + " ttl=" + p.ttl;
        if (p.proto == P_ICMP) {
            Icmp i = Icmp.parse(p.payload);
            return new String[]{"ICMP", "ICMP " + (i == null ? "?" : Icmp.name(i.type)) + " " + ends + l2};
        }
        if (p.proto == P_UDP) {
            Udp u = Udp.parse(p.payload);
            return new String[]{"UDP", "UDP " + ends + (u == null ? "" : " ports " + u.sport + ">" + u.dport) + l2};
        }
        if (p.proto == P_RIP) return new String[]{"RIP", "RIP update " + ends + l2};
        return new String[]{"IP", "proto " + p.proto + " " + ends + l2};
    }
}
