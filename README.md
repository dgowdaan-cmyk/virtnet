# VirtNet - Socket-Based Virtual Network Emulator

Hosts, learning switches and RIP routers run as independent Java nodes. Every interface is a UDP socket on
127.0.0.1 and every datagram carries one Ethernet-style frame. Each node implements its own protocol stack;
no OS networking features are used. A central TCP monitor collects events from all nodes and drives the GUI.

See `docs/SOCKETS.md` for exactly where real Java sockets are used.

## Build and run
Requires a JDK (Java 11+).

    ./build.sh                          (Windows: build.bat)
    ./run.sh                            GUI + console
    ./run.sh --demo                     GUI + scripted demo (add --fast for 1 s routing updates)
    ./run.sh --headless --demo --fast   console only (works over SSH)
    ./run.sh --processes                every node as a separate OS process

Sample output of the full demo: `docs/sample_demo_output.txt`.

## Packet-Tracer-style GUI
`./run.sh` opens the simulator. Switch between **Realtime** and **Simulation** with the buttons at the top.

* **Best way to learn:** Simulation mode, press **Ping**, then press **Next packet >** repeatedly. Each click moves exactly ONE packet across ONE cable (about 2.7 s, slow). The Slow<->Fast slider changes the travel time. Read the PDU Information panel and the Explanation tab after every click.
* **Simulation mode:** every packet waits at the device that sends it (little envelope above the device).
  **Capture / Forward** moves all waiting packets exactly one hop; **Auto Play** does it on a timer; **Reset Simulation** discards waiting packets.
* **Event List:** one row per hop (time, last device, at device, type, info). Click a row to see **PDU Information**:
  plain-English explanation, then Ethernet / ARP / IP / ICMP / UDP / RIP fields decoded from the real bytes, and a hex dump.
* **Scenario - PDU List:** pick a source, type a target (`h4.virt` or an IP) and press Ping, Traceroute or Message. Status shows Successful / Failed.
* **Double-click a device** to open its console: `ping`, `traceroute`, `msg`, `lookup`, `routes`, `arp`, `mactable`.
* **Top bar:** Power Off / On a device, Cut / Restore a cable, packet loss, split-horizon mode.
* **Explanation tab** (bottom) narrates every step in plain English; **Technical log** shows raw events.
* `./run.sh --sim` opens directly in Simulation mode (after routing has converged).
* Console equivalents: `speed <ms>`, `pause`, `step`, `resume`, `reset`.

## Topology (`conf/topology.conf`)

    192.168.1.0/24                                      192.168.3.0/24
    H1,H2 -- SW1 -- R1 ======10.0.13.0/30====== R3 -- SW3 -- H4
                      \                         /
                 10.0.12.0/30            10.0.23.0/30
                        \                   /
                         R2 ---------------
                         |   (also hosts the DNS name gateway)
                        SW2 -- H3     192.168.2.0/24

Edit the file to build any other network (hosts, switches, routers, links, positions). Switch-based
topologies must be loop-free (no spanning tree is implemented).

## Layers implemented
| Layer | Implementation | Source |
|---|---|---|
| Link | Frame `dstMAC / srcMAC / etherType / payload / CRC32`; learning switch (MAC table, ageing, flooding); ARP request/reply, cache with timeout, pending queue with retries | `Packets`, `Switch`, `IpNode` |
| Network | IPv4-style header with checksum, CIDR masks, longest-prefix-match table, TTL decrement, forwarding | `Packets`, `RouteTable`, `IpNode` |
| ICMP | Echo request/reply, Time Exceeded (11), Destination Unreachable (net/host/port) | `IpNode` |
| Routing | RIP-style distance vector: periodic + triggered updates, Bellman-Ford, split horizon / poison reverse, route timeout + garbage collection, link-down detection | `Router` |
| Transport | UDP-style datagrams with ports (DNS 53, VMsg 5000); TCP between nodes and monitor | `IpNode`, `Monitor` |
| Application | `ping`, `traceroute`, `VMsg` messaging with ACK, DNS name gateway (`h4.virt`) | `IpNode` |
| Monitor | Event collection, remote control (kill / revive / cut link / loss / split horizon), Swing GUI with animated packets | `Monitor`, `VirtNetGui`, `Cli` |

Timers (change with `-Dvirtnet.period=ms`): update period 3 s (1 s with `--fast`), route timeout 3 periods,
garbage collection 2 periods, infinity = 16, ARP cache 30 s, MAC ageing 60 s.

## Console commands (type `help`)
    ping H1 h4.virt 3          traceroute H1 h4.virt        msg H1 h3.virt hello
    lookup H1 h4.virt          routes R1     arp H1     mactable SW1
    kill R2    revive R2       cutlink R1 R3    restorelink R1 R3
    loss 20                    splithorizon off|simple|poison
    trace arp icmp udp rip fwd mac loss     (packet-level view, `trace off` to stop)

## Demo script (what `demo` does)
1. RIP converges; routing tables printed.
2. `ping h4.virt`: DNS query to R2, ARP resolution, per-hop forwarding with TTL decrement and MAC rewrite (trace on).
3. `traceroute`: TTL 1, 2, 3 ... each router answers with Time Exceeded.
4. `msg` between hosts across the network.
5. Cut R1-R3: routes reconverge through R2, traceroute shows the new path; restore the link.
6. Count-to-infinity: split horizon OFF, cut R3's LAN. Metrics climb 2, 3, 4 ... 16, ping dies with "TTL exceeded" (routing loop).
7. Same failure with poison reverse + triggered updates: converges at once, "Destination unreachable".
8. Kill router R2: neighbours time out its routes after 3 update periods; revive it and routes return.

## Wireshark
Capture the loopback interface with filter `udp portrange 21000-21040`. Each UDP payload is one frame:
bytes 0-5 dst MAC, 6-11 src MAC, 12-13 EtherType (0800 IP / 0806 ARP), then the IP header (16 bytes:
version, ttl, proto, reserved, length, checksum, src, dst), then ICMP/UDP/RIP, last 4 bytes CRC32.
Monitor traffic is TCP port 9000.

## Class overview
`Launcher` (start-up) - `Topology` (config parser) - `Node` (base, control channel) - `Iface` (UDP wire) -
`Switch` / `IpNode` -> `Host` / `Router` - `RouteTable` - `Packets` (all wire formats) - `Monitor` -
`MonitorClient` - `Cli` - `VirtNetGui` - `NodeMain` (one node per process).

## Ideas for extension
NAT/PAT on the edge router, OSPF, VLANs, spanning tree, static routes in the config, a TCP-like transport on hosts.
