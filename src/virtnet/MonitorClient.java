package virtnet;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** TCP connection from a node to the central monitor: events go up, control commands come down. */
final class MonitorClient {
    private final Node node; private final int port;
    private Socket sock; private PrintWriter out;
    MonitorClient(Node n, int port) { node = n; this.port = port; }

    void connect() throws IOException {
        sock = new Socket("127.0.0.1", port);
        out = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));
        send("HELLO\t" + node.name + "\t" + node.spec.type);
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) node.control(line);
            } catch (IOException e) { /* closed */ }
            node.onMonitorLost.run();
        }, node.name + "-ctl");
        t.setDaemon(true); t.start();
    }
    synchronized void send(String line) { out.print(line + "\n"); out.flush(); }
    void close() { try { sock.close(); } catch (Exception e) { } }
}
