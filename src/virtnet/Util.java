package virtnet;

import java.util.zip.CRC32;

/** Address helpers, CRC32 and the Internet (ones-complement) checksum. */
public final class Util {
    private Util() {}
    public static final long BCAST_MAC = 0xFFFFFFFFFFFFL;
    public static final int BCAST_IP = 0xFFFFFFFF;

    public static int ip(String s) {
        String[] p = s.trim().split("\\.");
        if (p.length != 4) throw new IllegalArgumentException("bad IP: " + s);
        int v = 0;
        for (String x : p) {
            int o = Integer.parseInt(x);
            if (o < 0 || o > 255) throw new IllegalArgumentException("bad IP: " + s);
            v = (v << 8) | o;
        }
        return v;
    }
    public static String ipStr(int v) {
        return ((v >>> 24) & 255) + "." + ((v >>> 16) & 255) + "." + ((v >>> 8) & 255) + "." + (v & 255);
    }
    public static boolean isIp(String s) { return s.matches("\\d+\\.\\d+\\.\\d+\\.\\d+"); }
    public static int mask(int len) { return len == 0 ? 0 : (-1 << (32 - len)); }
    public static String cidr(int net, int len) { return ipStr(net) + "/" + len; }
    public static long mac(int node, int idx) { return 0x020000000000L | ((long) node << 8) | idx; }
    public static String macStr(long m) {
        StringBuilder sb = new StringBuilder();
        for (int i = 5; i >= 0; i--) {
            if (sb.length() > 0) sb.append(':');
            sb.append(String.format("%02X", (m >>> (8 * i)) & 0xFF));
        }
        return sb.toString();
    }
    public static String hex(byte[] b) { StringBuilder sb = new StringBuilder(); for (byte x : b) sb.append(String.format("%02X", x)); return sb.toString(); }
    public static long crc(byte[] b, int off, int len) {
        CRC32 c = new CRC32();
        c.update(b, off, len);
        return c.getValue();
    }
    /** 16-bit ones-complement checksum (RFC 1071). */
    public static int checksum(byte[] b, int off, int len) {
        long sum = 0;
        for (int i = 0; i < len; i += 2) {
            int hi = b[off + i] & 0xFF;
            int lo = (i + 1 < len) ? (b[off + i + 1] & 0xFF) : 0;
            sum += (hi << 8) | lo;
        }
        while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
        return (int) (~sum) & 0xFFFF;
    }
}
