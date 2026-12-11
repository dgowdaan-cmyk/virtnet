# Socket programming used in VirtNet (Java, java.net only)

The whole project is written in Java. There is no Python (or any other language) in the source tree.
All communication between devices uses real operating-system sockets from `java.net`.
Nothing is simulated with in-memory method calls between nodes.

## 1. UDP sockets - the virtual links (data plane)
Every interface of every device owns a real `DatagramSocket` bound to its own port (21000 and up).
A link is simply "send to the peer interface's port". One UDP datagram = one Ethernet-style frame.

| API | File / line | Purpose |
|---|---|---|
| `new DatagramSocket(addr, port)` | `Iface.java:21` | bind the interface's port |
| `sock.receive(DatagramPacket)` | `Iface.java:31` | receive loop thread per interface |
| `sock.send(DatagramPacket)` | `Iface.java:45` | transmit a frame to the peer |

Every ping, ARP, RIP update, DNS query and message in the emulation travels through these calls.
A packet from H1 to H4 crosses about 8 UDP sockets.

## 2. TCP sockets - the monitor / control channel (client-server)
The monitor is a multithreaded TCP server. Every node is a TCP client that reports events and receives commands.

| API | File / line | Purpose |
|---|---|---|
| `new ServerSocket(9000)` | `Monitor.java:36` | monitor server |
| `serverSocket.accept()` | `Monitor.java:41` | one reader thread per connected node |
| `new Socket("127.0.0.1", port)` | `MonitorClient.java:14` | node connects as client |
| `BufferedReader` / `PrintWriter` on the socket streams | `Monitor.java`, `MonitorClient.java` | line-based text protocol |

Protocol: node to monitor: `HELLO<TAB>name<TAB>type`, `E<TAB>kind<TAB>node<TAB>detail`.
Monitor to node: `<token><TAB>command`.

## 3. Application layer on top of the sockets
`ping`, `traceroute`, the DNS name gateway (port 53) and the VMsg message service (port 5000) are
client-server applications that run on the emulated network, carried by the UDP sockets above.

## Evidence for the viva
* `java -cp out virtnet.Launcher conf/topology.conf --processes` starts every node as a separate OS process,
  so they communicate only through sockets.
* Wireshark on the loopback interface with filter `udp portrange 21000-21040` shows the real datagrams.
  `tcp.port == 9000` shows the monitor connections.
* Linux: `ss -ulpn | grep java` lists the UDP sockets and `ss -tlpn | grep 9000` lists the TCP server.
