package virtnet;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.regex.*;
import javax.swing.*;
import javax.swing.table.*;
import virtnet.Packets.Arp;
import virtnet.Packets.Icmp;
import virtnet.Packets.Ip;
import virtnet.Packets.Udp;

/**
 * Packet-Tracer-style front end.
 *  - Realtime mode: the network runs live at fast speed.
 *  - Simulation mode: every packet waits at its sender; "Capture / Forward" moves all waiting packets one hop,
 *    "Next packet >" moves ONE packet one hop, and "Auto Play" advances on a timer.
 *  - Double-click a device for its console (ping, traceroute, routes, ARP / MAC tables).
 */
public class VirtNetGui extends JFrame {
    private static final long serialVersionUID = 1L;
    private static final double VW = 920, VH = 520;

    private final Monitor mon; private final Topology topo;
    private final Map<String, Point2D.Double> pos = new HashMap<>();
    private final List<Pkt> flying = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, List<Color>> waiting = new HashMap<>();
    private final List<Ev> evs = new ArrayList<>();
    private final List<Consumer<Monitor.Event>> taps = new CopyOnWriteArrayList<>();

    private final DefaultTableModel evModel = new DefaultTableModel(new String[]{"Vis.", "Hop / s", "Last Device", "At Device", "Type", "Info"}, 0) {
        private static final long serialVersionUID = 1L;
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTable evTable = new JTable(evModel);
    private final DefaultTableModel pduModel = new DefaultTableModel(new String[]{"Fire", "Last Status", "Source", "Destination", "Type", "Time (s)"}, 0) {
        private static final long serialVersionUID = 1L;
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTextArea pduInfo = new JTextArea(), explain = new JTextArea(), log = new JTextArea();
    private final JCheckBox showRip = new JCheckBox("Show RIP updates");
    private final JToggleButton rtBtn = new JToggleButton("Realtime", true), simBtn = new JToggleButton("Simulation");
    private final JButton playBtn = new JButton("Auto Play"), stepBtn = new JButton("Capture / Forward >>"), nextBtn = new JButton("Next packet >"), resetBtn = new JButton("Reset Sim");
    private final JSlider playSpeed = new JSlider(1, 10, 10);
    private final JLabel speedVal = new JLabel("150 ms/hop");
    private final JLabel status = new JLabel("  REALTIME");
    private final TopoPanel canvas = new TopoPanel();
    private final long t0 = System.currentTimeMillis();
    private boolean paused = false, hintShown = false, updatingSpeed = false;
    private int rtSlider = 10, simSlider = 4, stepNo = 0;
    private String selected = null, highlight = null;
    private JComboBox<String> nodeSelector, linkSelector;
    private final javax.swing.Timer autoTimer;

    private static final class Ev { double t; String last, at, iface, tag, info, hex, text; }
    private static final class Pkt { final Point2D.Double a, b; final Color c; final int dur; final long t0 = System.currentTimeMillis();
        Pkt(Point2D.Double a, Point2D.Double b, Color c, int dur) { this.a = a; this.b = b; this.c = c; this.dur = dur; } }

    static {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) { }
    }

    // ================================================================ construction
    public VirtNetGui(Monitor m, Topology t) {
        super("VirtNet - Virtual Network Simulator");
        mon = m; topo = t;
        layoutNodes();
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        Rectangle bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        int winW = Math.min(1380, Math.max(960, bounds.width - 20));
        int winH = Math.min(860, Math.max(660, bounds.height - 20));
        setSize(winW, winH);
        setMinimumSize(new Dimension(920, 620));
        setLocationRelativeTo(null);
        setLayout(new BorderLayout(4, 4));
        add(topBar(), BorderLayout.NORTH);

        canvas.setPreferredSize(new Dimension((int) (winW * 0.58), 500));
        JComponent right = rightPanel();
        JSplitPane centerSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, canvas, right);
        centerSplit.setResizeWeight(0.58);
        centerSplit.setDividerLocation((int) (winW * 0.58));
        centerSplit.setContinuousLayout(true);

        JSplitPane mainSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, centerSplit, southTabs());
        mainSplit.setResizeWeight(0.76);
        mainSplit.setDividerLocation((int) (winH * 0.72));
        mainSplit.setContinuousLayout(true);
        add(mainSplit, BorderLayout.CENTER);

        autoTimer = new javax.swing.Timer(2000, e -> { if (paused) mon.step(); });
        mon.addListener(e -> SwingUtilities.invokeLater(() -> onEvent(e)));
        mon.setSpeed(animMs());
        updateSimButtons();
        new javax.swing.Timer(30, e -> canvas.repaint()).start();
    }

    private void layoutNodes() {
        int k = 0, n = Math.max(1, topo.nodes.size());
        for (Topology.NodeSpec s : topo.nodes.values()) {
            if (s.x >= 0) pos.put(s.name, new Point2D.Double(s.x, s.y));
            else { double a = 2 * Math.PI * k / n; pos.put(s.name, new Point2D.Double(VW / 2 + 300 * Math.cos(a), VH / 2 + 190 * Math.sin(a))); }
            k++;
        }
    }

    public void setSimulationMode(boolean on) {
        if (on) {
            rtBtn.setSelected(false); simBtn.setSelected(true);
            setSliderForMode(true);
            mon.setSpeed(animMs()); mon.setHold(true);
        } else {
            simBtn.setSelected(false); rtBtn.setSelected(true);
            setSliderForMode(false);
            mon.setSpeed(animMs()); mon.setHold(false);
        }
    }

    private void setSliderForMode(boolean sim) {
        updatingSpeed = true;
        playSpeed.setValue(sim ? simSlider : rtSlider);
        speedVal.setText(animMs() + " ms/hop");
        updatingSpeed = false;
    }

    private JPanel topBar() {
        String[] names = topo.nodes.keySet().toArray(new String[0]);
        List<String> links = new ArrayList<>();
        for (Topology.IfaceSpec[] l : topo.links) links.add(l[0].full() + " <-> " + l[1].full());
        JComboBox<String> nodeBox = new JComboBox<>(names);
        JComboBox<String> linkBox = new JComboBox<>(links.toArray(new String[0]));
        JComboBox<String> splitBox = new JComboBox<>(new String[]{"poison", "simple", "off"});
        JSlider loss = new JSlider(0, 50, 0); loss.setPreferredSize(new Dimension(90, 22));
        JLabel lossVal = new JLabel("0%");

        ButtonGroup bg = new ButtonGroup(); bg.add(rtBtn); bg.add(simBtn);
        rtBtn.setFocusPainted(false); simBtn.setFocusPainted(false);
        rtBtn.setMargin(new Insets(3, 10, 3, 10));
        simBtn.setMargin(new Insets(3, 10, 3, 10));
        rtBtn.addActionListener(e -> { stopAuto(); setSliderForMode(false); mon.setSpeed(animMs()); mon.setHold(false); });
        simBtn.addActionListener(e -> { setSliderForMode(true); mon.setSpeed(animMs()); mon.setHold(true); });

        nodeBox.addActionListener(e -> { selected = (String) nodeBox.getSelectedItem(); canvas.repaint(); });
        splitBox.addActionListener(e -> mon.broadcast("SPLIT " + splitBox.getSelectedItem()));
        loss.addChangeListener(e -> {
            lossVal.setText(loss.getValue() + "%");
            if (!loss.getValueIsAdjusting()) mon.broadcast("LOSS " + loss.getValue());
        });

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        row1.add(new JLabel("<html><b>Mode:</b></html>")); row1.add(rtBtn); row1.add(simBtn);
        row1.add(Box.createHorizontalStrut(8));
        row1.add(new JLabel("Device:")); row1.add(nodeBox);
        row1.add(action("Power Off", () -> mon.exec((String) nodeBox.getSelectedItem(), "KILL", 5000)));
        row1.add(action("Power On", () -> mon.exec((String) nodeBox.getSelectedItem(), "REVIVE", 5000)));
        JButton consoleBtn = new JButton("Console");
        consoleBtn.setToolTipText("Open device CLI console (or double-click device)");
        consoleBtn.addActionListener(e -> { String n = (String) nodeBox.getSelectedItem(); if (n != null) openDevice(n); });
        row1.add(consoleBtn);
        row1.add(Box.createHorizontalStrut(8));
        row1.add(new JLabel("Cable:")); row1.add(linkBox);
        row1.add(action("Cut", () -> { int idx = linkBox.getSelectedIndex(); if (idx >= 0) mon.setLink(topo.links.get(idx), false); }));
        row1.add(action("Restore", () -> { int idx = linkBox.getSelectedIndex(); if (idx >= 0) mon.setLink(topo.links.get(idx), true); }));

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        row2.add(new JLabel("Split horizon:")); row2.add(splitBox);
        row2.add(Box.createHorizontalStrut(8));
        row2.add(new JLabel("Packet loss:")); row2.add(loss); row2.add(lossVal);
        row2.add(Box.createHorizontalStrut(8));
        row2.add(showRip);
        row2.add(Box.createHorizontalStrut(8));
        JButton clearEv = new JButton("Clear Events");
        clearEv.addActionListener(e -> { evModel.setRowCount(0); evs.clear(); pduInfo.setText(""); highlight = null; });
        row2.add(clearEv);

        JPanel bar = new JPanel();
        bar.setLayout(new BoxLayout(bar, BoxLayout.Y_AXIS));
        bar.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(210, 210, 210)));
        bar.add(row1);
        bar.add(row2);
        nodeSelector = nodeBox;
        linkSelector = linkBox;
        if (names.length > 0) selected = names[0];
        return bar;
    }

    private JButton action(String label, Runnable r) {
        JButton b = new JButton(label);
        b.setMargin(new Insets(3, 8, 3, 8));
        b.addActionListener(e -> { Thread t = new Thread(r, "ui-act"); t.setDaemon(true); t.start(); });
        return b;
    }

    private JComponent rightPanel() {
        // ---- simulation panel: controls + event list
        JPanel sim = new JPanel(new BorderLayout(3, 3));
        sim.setBorder(BorderFactory.createTitledBorder("Simulation Panel - Event List"));

        JPanel ctl1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        resetBtn.setMargin(new Insets(3, 7, 3, 7));
        nextBtn.setMargin(new Insets(3, 7, 3, 7));
        stepBtn.setMargin(new Insets(3, 7, 3, 7));
        playBtn.setMargin(new Insets(3, 7, 3, 7));
        nextBtn.setFont(nextBtn.getFont().deriveFont(Font.BOLD));
        nextBtn.setToolTipText("Moves ONE waiting packet by ONE hop - best for learning");
        ctl1.add(resetBtn); ctl1.add(nextBtn); ctl1.add(stepBtn); ctl1.add(playBtn);

        JPanel ctl2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 1));
        ctl2.add(new JLabel("Speed (Slow <-> Fast):"));
        playSpeed.setPreferredSize(new Dimension(110, 22));
        speedVal.setPreferredSize(new Dimension(88, 20));
        ctl2.add(playSpeed);
        ctl2.add(speedVal);

        nextBtn.addActionListener(e -> {
            if (paused && !mon.stepOne(showRip.isSelected()))
                append(explain, "(nothing to move yet: either send a Ping/Message first or wait for the current packet to finish crossing the cable)");
        });
        resetBtn.addActionListener(e -> {
            stopAuto();
            evModel.setRowCount(0); evs.clear(); pduInfo.setText(""); highlight = null;
            mon.reset();
        });
        stepBtn.addActionListener(e -> { if (paused) mon.step(); });
        playBtn.addActionListener(e -> { if (!paused) return; if (autoTimer.isRunning()) stopAuto(); else startAuto(); });
        playSpeed.addChangeListener(e -> {
            if (updatingSpeed) return;
            if (paused) simSlider = playSpeed.getValue(); else rtSlider = playSpeed.getValue();
            int ms = animMs();
            speedVal.setText(ms + " ms/hop");
            autoTimer.setDelay(ms + 500);
            if (!playSpeed.getValueIsAdjusting()) mon.setSpeed(ms);
        });
        status.setFont(status.getFont().deriveFont(Font.BOLD));

        JPanel statusRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        statusRow.add(status);

        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        ctl1.setAlignmentX(Component.LEFT_ALIGNMENT);
        ctl2.setAlignmentX(Component.LEFT_ALIGNMENT);
        statusRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        top.add(ctl1);
        top.add(ctl2);
        top.add(statusRow);
        sim.add(top, BorderLayout.NORTH);

        evTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        evTable.setFillsViewportHeight(true);
        int[] w = {32, 52, 68, 68, 48, 240};
        for (int i = 0; i < w.length; i++) evTable.getColumnModel().getColumn(i).setPreferredWidth(w[i]);
        evTable.getColumnModel().getColumn(0).setCellRenderer(new DefaultTableCellRenderer() {
            private static final long serialVersionUID = 1L;
            @Override public Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean foc, int r, int c) {
                JLabel l = (JLabel) super.getTableCellRendererComponent(tb, "", sel, foc, r, c);
                l.setOpaque(true);
                if (v instanceof Color) l.setBackground((Color) v);
                return l;
            }
        });
        evTable.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) showPdu(evTable.getSelectedRow()); });
        sim.add(new JScrollPane(evTable), BorderLayout.CENTER);

        // ---- PDU information
        pduInfo.setEditable(false); pduInfo.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12)); pduInfo.setLineWrap(true); pduInfo.setWrapStyleWord(true);
        JScrollPane pduScroll = new JScrollPane(pduInfo);
        pduScroll.setBorder(BorderFactory.createTitledBorder("PDU Information (select an event above)"));

        // ---- PDU list / creation
        JPanel pdu = new JPanel(new BorderLayout(3, 3));
        pdu.setBorder(BorderFactory.createTitledBorder("Scenario - PDU List (send traffic)"));
        List<String> hosts = new ArrayList<>();
        List<String> targets = new ArrayList<>();
        for (Topology.NodeSpec s : topo.nodes.values()) {
            if (!s.type.equals("switch")) {
                hosts.add(s.name);
                if (s.type.equals("host") && !s.ifs.isEmpty()) targets.add(s.name.toLowerCase() + ".virt");
            }
        }
        Collections.reverse(targets); // h4.virt first as convenient default
        for (Topology.NodeSpec s : topo.nodes.values())
            if (!s.type.equals("switch") && !s.ifs.isEmpty()) targets.add(Util.ipStr(s.ifs.get(0).ip));

        JComboBox<String> src = new JComboBox<>(hosts.toArray(new String[0]));
        JComboBox<String> dst = new JComboBox<>(targets.toArray(new String[0]));
        dst.setEditable(true);
        dst.setPreferredSize(new Dimension(125, 24));
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        row.add(new JLabel("From:")); row.add(src); row.add(new JLabel("To:")); row.add(dst);
        row.add(action("Ping", () -> firePdu((String) src.getSelectedItem(), dstText(dst), "ICMP ping")));
        row.add(action("Traceroute", () -> firePdu((String) src.getSelectedItem(), dstText(dst), "Traceroute")));
        row.add(action("Message", () -> firePdu((String) src.getSelectedItem(), dstText(dst), "Message")));
        pdu.add(row, BorderLayout.NORTH);

        JTable pt = new JTable(pduModel);
        pt.setFillsViewportHeight(true);
        pt.getColumnModel().getColumn(0).setPreferredWidth(36);
        pt.getColumnModel().getColumn(1).setPreferredWidth(84);
        pt.getColumnModel().getColumn(0).setCellRenderer(new DefaultTableCellRenderer() {
            private static final long serialVersionUID = 1L;
            @Override public Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean foc, int r, int c) {
                JLabel l = (JLabel) super.getTableCellRendererComponent(tb, v, sel, foc, r, c);
                l.setHorizontalAlignment(SwingConstants.CENTER);
                l.setForeground(new Color(20, 90, 180));
                return l;
            }
        });
        pt.getColumnModel().getColumn(1).setCellRenderer(new DefaultTableCellRenderer() {
            private static final long serialVersionUID = 1L;
            @Override public Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean foc, int r, int c) {
                JLabel l = (JLabel) super.getTableCellRendererComponent(tb, v, sel, foc, r, c);
                String s = String.valueOf(v);
                if ("Successful".equals(s)) l.setForeground(new Color(0, 140, 50));
                else if ("Failed".equals(s) || "Reset".equals(s)) l.setForeground(new Color(200, 30, 30));
                else l.setForeground(new Color(180, 110, 0));
                return l;
            }
        });
        pt.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                int r = pt.rowAtPoint(e.getPoint()), c = pt.columnAtPoint(e.getPoint());
                if (r >= 0 && (c == 0 || e.getClickCount() == 2)) {
                    String s = String.valueOf(pduModel.getValueAt(r, 2));
                    String d = String.valueOf(pduModel.getValueAt(r, 3));
                    String t = String.valueOf(pduModel.getValueAt(r, 4));
                    Thread th = new Thread(() -> firePdu(s, d, t), "ui-refire");
                    th.setDaemon(true); th.start();
                }
            }
        });
        pdu.add(new JScrollPane(pt), BorderLayout.CENTER);

        JSplitPane lower = new JSplitPane(JSplitPane.VERTICAL_SPLIT, pduScroll, pdu);
        lower.setResizeWeight(0.62);
        lower.setContinuousLayout(true);
        JSplitPane all = new JSplitPane(JSplitPane.VERTICAL_SPLIT, sim, lower);
        all.setResizeWeight(0.38);
        all.setContinuousLayout(true);
        all.setPreferredSize(new Dimension(560, 100));
        return all;
    }

    private static String dstText(JComboBox<String> dst) {
        Object ed = dst.getEditor().getItem();
        return ed == null ? "" : ed.toString().trim();
    }

    private JComponent southTabs() {
        explain.setEditable(false); explain.setLineWrap(true); explain.setWrapStyleWord(true); explain.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        log.setEditable(false); log.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Explanation (plain English)", new JScrollPane(explain));
        tabs.addTab("Technical log", new JScrollPane(log));
        tabs.setPreferredSize(new Dimension(100, 175));
        return tabs;
    }

    private void updateSimButtons() {
        nextBtn.setEnabled(paused);
        stepBtn.setEnabled(paused);
        playBtn.setEnabled(paused);
        resetBtn.setEnabled(true);
    }

    private void startAuto() { autoTimer.setDelay(animMs() + 500); autoTimer.start(); playBtn.setText("Stop Auto Play"); mon.step(); }
    /** How long a packet takes to cross a cable (ms). Slider 1 = slow (2400 ms) ... 10 = fast (150 ms). */
    private int animMs() { return 150 + (10 - playSpeed.getValue()) * 250; }
    private void stopAuto() { autoTimer.stop(); playBtn.setText("Auto Play"); }

    // ================================================================ events
    private void onEvent(Monitor.Event e) {
        for (Consumer<Monitor.Event> t : taps) t.accept(e);
        switch (e.kind) {
            case "TX": onTx(e); break;
            case "HOLD": onHold(e); break;
            case "MODE": onMode(e); break;
            case "OUT": append(log, "[" + e.node + "] " + e.detail); append(explain, "RESULT at " + e.node + ":  " + e.detail); break;
            case "FWD": case "ARP": case "ICMP": case "TTL": case "MAC": case "DNS": case "ROUTE": case "LINK": case "STATE": case "LOG": case "DROP": case "LOSS": {
                String d = e.detail.replace('\t', ' ');
                append(log, String.format("%-3s %-5s %s", e.node, e.kind, d));
                String n = narrate(e);
                if (n != null) append(explain, n);
                break;
            }
            default: break;
        }
    }

    private void onMode(Monitor.Event e) {
        String[] m = e.detail.split("\t", 2);
        switch (m[0]) {
            case "hold":
                paused = true; hintShown = false; rtBtn.setSelected(false); simBtn.setSelected(true);
                rtBtn.setFont(rtBtn.getFont().deriveFont(Font.PLAIN)); simBtn.setFont(simBtn.getFont().deriveFont(Font.BOLD));
                setSliderForMode(true); updateSimButtons();
                append(explain, "\n=== SIMULATION MODE: packets now wait at their sender. Use Next packet > or Capture / Forward >> to move them. ===");
                break;
            case "live":
                paused = false; waiting.clear(); stopAuto(); simBtn.setSelected(false); rtBtn.setSelected(true);
                simBtn.setFont(simBtn.getFont().deriveFont(Font.PLAIN)); rtBtn.setFont(rtBtn.getFont().deriveFont(Font.BOLD));
                setSliderForMode(false); updateSimButtons();
                append(explain, "\n=== REALTIME MODE ===");
                break;
            case "step":
                stepNo++; waiting.clear(); hintShown = false;
                append(explain, "\n--- Step " + stepNo + ": every waiting packet moves one hop ---");
                break;
            case "step1": {
                stepNo++; hintShown = false;
                List<Color> l = waiting.get(e.node);
                if (l != null && !l.isEmpty()) {
                    Color target = m.length > 1 && !m[1].isEmpty() ? tagColor(m[1]) : null;
                    if (target == null || !l.remove(target)) l.remove(0);
                }
                append(explain, "\n--- Hop " + stepNo + ": ONE packet leaves " + e.node + " (watch the cable) ---");
                break;
            }
            case "reset":
                waiting.clear(); flying.clear(); stepNo = 0; highlight = null;
                append(explain, "\n=== Simulation reset ===");
                break;
            default: break;
        }
        updateStatus();
    }

    private int heldCount() { int n = 0; for (List<Color> l : waiting.values()) n += l.size(); return n; }
    private void updateStatus() {
        if (paused) {
            status.setText("  SIMULATION - " + heldCount() + " packet(s) waiting" + (autoTimer.isRunning() ? "  [auto play on]" : ""));
            status.setForeground(new Color(200, 60, 0));
        } else {
            status.setText("  REALTIME (live)");
            status.setForeground(new Color(0, 120, 40));
        }
    }

    private String[] split(Monitor.Event e) { return e.detail.split("\t", 4); }
    private String peerOf(String node, String iface) {
        Topology.NodeSpec ns = topo.find(node); Topology.IfaceSpec is = ns == null ? null : ns.iface(iface);
        return is == null || is.peer == null ? null : is.peer.node;
    }

    private void onHold(Monitor.Event e) {
        String[] p = split(e);
        if (p.length < 3 || (p[1].equals("RIP") && !showRip.isSelected())) return;
        waiting.computeIfAbsent(e.node, k -> new ArrayList<>()).add(tagColor(p[1]));
        String n = narrateTx(e.node, p[0], p[1], p[2], true);
        if (n != null) append(explain, n + (hintShown ? "" : "   -> press Next packet > or Capture / Forward >>"));
        hintShown = true;
        updateStatus();
    }

    private void onTx(Monitor.Event e) {
        String[] p = split(e);
        if (p.length < 4 || (p[1].equals("RIP") && !showRip.isSelected())) return;
        String peer = peerOf(e.node, p[0]);
        Point2D.Double a = pos.get(e.node), b = peer == null ? null : pos.get(peer);
        int dur = paused ? Math.max(mon.speed, 300) : Math.max(mon.speed, 120);
        if (a != null && b != null) flying.add(new Pkt(a, b, tagColor(p[1]), dur));
        Ev ev = new Ev();
        ev.t = (System.currentTimeMillis() - t0) / 1000.0; ev.last = e.node; ev.at = peer == null ? "-" : peer; ev.iface = p[0];
        ev.tag = p[1]; ev.text = p[2]; ev.hex = p[3]; ev.info = p[2].replaceAll("\\s*\\[.*\\]\\s*$", "");
        evs.add(ev);
        evModel.addRow(new Object[]{tagColor(ev.tag), paused ? ("#" + stepNo) : String.format("%.1f", ev.t), ev.last, ev.at, ev.tag, ev.info});
        if (evs.size() > 3000) { evs.remove(0); evModel.removeRow(0); }
        if (paused) {
            int r = evModel.getRowCount() - 1;
            evTable.setRowSelectionInterval(r, r);
            evTable.scrollRectToVisible(evTable.getCellRect(r, 0, true));
        }
        if (!paused) { String n = narrateTx(e.node, p[0], p[1], p[2], false); if (n != null) append(explain, n); }
    }

    private void append(JTextArea a, String s) {
        a.append(s + "\n");
        if (a.getLineCount() > 1200) { try { a.replaceRange("", 0, a.getLineStartOffset(300)); } catch (Exception ex) { } }
        a.setCaretPosition(a.getDocument().getLength());
    }

    private static Color tagColor(String tag) {
        switch (tag) {
            case "ARP": return new Color(160, 60, 200);
            case "ICMP": return new Color(30, 170, 70);
            case "UDP": return new Color(40, 110, 230);
            case "RIP": return new Color(140, 140, 140);
            default: return new Color(90, 90, 90);
        }
    }

    // ================================================================ plain-English narration
    private String type(String node) { Topology.NodeSpec s = topo.find(node); return s == null ? "" : s.type; }

    private String narrateTx(String node, String iface, String tag, String text, boolean hold) {
        String pre = hold ? "[waiting] " : "";
        String smac = "", dmac = "";
        Matcher mm = Pattern.compile("\\[([0-9A-F:]+) > ([0-9A-F:]+)\\]").matcher(text);
        if (mm.find()) { smac = mm.group(1); dmac = mm.group(2); }
        String ty = type(node);
        if (ty.equals("switch")) return pre + node + " (switch) sends the frame out of port " + iface + ". A switch only reads the MAC addresses (layer 2): it floods unknown or broadcast destinations and forwards known ones to a single port.";
        Matcher m;
        if (tag.equals("ARP")) {
            m = Pattern.compile("ARP who-has (\\S+) tell (\\S+)").matcher(text);
            if (m.find()) return pre + node + " does not know the MAC address of " + m.group(1) + ", so it broadcasts an ARP request on " + iface + ": \"Who has " + m.group(1) + "? Tell " + m.group(2) + ".\" The frame is addressed to FF:FF:FF:FF:FF:FF, so every device on this LAN receives it.";
            m = Pattern.compile("ARP reply (\\S+) is-at (\\S+)").matcher(text);
            if (m.find()) return pre + node + " owns " + m.group(1) + ", so it answers the ARP request directly (unicast): \"" + m.group(1) + " is at " + m.group(2) + "\".";
        }
        if (tag.equals("RIP")) return pre + node + " advertises its routing table to its neighbours out of " + iface + " (RIP distance-vector update).";
        String macs = "Ethernet frame: " + smac + " -> " + dmac + ".";
        m = Pattern.compile("ICMP (\\S+) (\\S+) > (\\S+) ttl=(\\d+)").matcher(text);
        if (m.find()) {
            String what = m.group(1).equals("echo-request") ? "an ICMP Echo Request (ping)" : m.group(1).equals("echo-reply") ? "an ICMP Echo Reply"
                : m.group(1).equals("time-exceeded") ? "an ICMP Time Exceeded message" : "an ICMP Destination Unreachable message";
            if (ty.equals("router")) return pre + node + " (router) transmits " + what + " (" + m.group(2) + " -> " + m.group(3) + ", TTL " + m.group(4) + ") out of " + iface + ". " + macs + " The MAC addresses are rewritten at every hop, the IP addresses stay the same.";
            return pre + node + " sends " + what + ": " + m.group(2) + " -> " + m.group(3) + ", TTL " + m.group(4) + ". " + macs;
        }
        m = Pattern.compile("UDP (\\S+) > (\\S+) ttl=(\\d+) ports (\\d+)>(\\d+)").matcher(text);
        if (m.find()) {
            String app = m.group(5).equals("53") ? "DNS query" : m.group(4).equals("53") ? "DNS answer" : m.group(5).equals("5000") ? "VMsg message" : m.group(4).equals("5000") ? "VMsg acknowledgement" : "UDP datagram";
            if (ty.equals("router") && !app.startsWith("DNS answer")) return pre + node + " (router) forwards the " + app + " (" + m.group(1) + " -> " + m.group(2) + ", TTL " + m.group(3) + ") out of " + iface + ". " + macs;
            return pre + node + " sends a " + app + " from " + m.group(1) + " to " + m.group(2) + " (UDP ports " + m.group(4) + " -> " + m.group(5) + "). " + macs;
        }
        return pre + node + " sends a frame out of " + iface + ".";
    }

    private String narrate(Monitor.Event e) {
        String d = e.detail, n = e.node;
        Matcher m;
        switch (e.kind) {
            case "FWD":
                m = Pattern.compile("(\\S+) > (\\S+) ttl=(\\d+) matched (\\S+) -> (\\S+) via (\\S+)").matcher(d);
                if (m.find()) return n + " (router) receives a packet for " + m.group(2) + ". It looks in its routing table: the longest-prefix match is " + m.group(4) + ". It lowers the TTL to " + m.group(3) + " and sends the packet out of " + m.group(5) + " to next hop " + m.group(6) + ".";
                return null;
            case "ARP":
                m = Pattern.compile("cache: (\\S+) is-at (\\S+)").matcher(d);
                if (m.find()) return n + " learns " + m.group(1) + " = " + m.group(2) + " and stores it in its ARP cache.";
                return n + ": " + d;
            case "ICMP":
                if (d.startsWith("echo request")) return n + " sees that the Echo Request is addressed to itself, so it builds an Echo Reply and sends it back.";
                return n + " creates an ICMP error message (" + d + ").";
            case "TTL": return n + " finds the TTL has reached 0, so it DISCARDS the packet and tells the sender with ICMP Time Exceeded. (Traceroute uses exactly this to discover every router.)";
            case "MAC":
                m = Pattern.compile("learned (\\S+) on port (\\S+)").matcher(d);
                if (m.find()) return n + " (switch) learns that " + m.group(1) + " is reachable through port " + m.group(2) + " and adds it to its MAC table.";
                return null;
            case "DNS": return n + " (DNS): " + d;
            case "ROUTE": return n + " routing table change: " + d;
            case "LINK": return n + ": interface " + d.replace('\t', ' ');
            case "STATE": return "Device " + n + " is now " + d.toUpperCase() + ".";
            case "LOG": return n + ": " + d;
            case "DROP": return n + " drops a damaged frame (" + d + ").";
            case "LOSS": return n + " simulated packet loss dropped a frame (" + d.replace('\t', ' ') + ").";
            default: return null;
        }
    }

    // ================================================================ PDU information (OSI layers)
    private static byte[] unhex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
    private static String hexDump(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i += 16) {
            sb.append(String.format("  %04X  ", i));
            for (int j = i; j < Math.min(i + 16, b.length); j++) sb.append(String.format("%02X ", b[j]));
            sb.append('\n');
        }
        return sb.toString();
    }

    private void showPdu(int row) {
        highlight = null;
        if (row < 0 || row >= evs.size()) { pduInfo.setText(""); return; }
        Ev ev = evs.get(row);
        highlight = ev.at;
        StringBuilder s = new StringBuilder();
        s.append("At Device : ").append(ev.at).append("      Last Device : ").append(ev.last).append("  (out of ").append(ev.iface).append(")\n");
        s.append("Time      : ").append(String.format("%.3f s", ev.t)).append("\n\n");
        String n = narrateTx(ev.last, ev.iface, ev.tag, ev.text, false);
        if (n != null) s.append("WHAT IS HAPPENING\n  ").append(n).append("\n\n");
        byte[] raw = unhex(ev.hex);
        Packets.Frame f = Packets.Frame.parse(raw, raw.length);
        Topology.NodeSpec ns = topo.find(ev.last);
        Topology.IfaceSpec is = ns == null ? null : ns.iface(ev.iface);
        String wireInfo = is != null && is.peer != null ? " (127.0.0.1:" + is.port + " -> 127.0.0.1:" + is.peer.port + ")" : "";
        s.append("LAYER 1 (Physical)  ").append(raw.length).append(" bytes sent as one UDP datagram on the virtual cable ")
         .append(ev.last).append(".").append(ev.iface).append(" -> ").append(ev.at).append(wireInfo).append("\n");
        if (f == null) { s.append("Frame CRC invalid!\n"); pduInfo.setText(s.toString()); pduInfo.setCaretPosition(0); return; }
        s.append("LAYER 2 (Data link)  Ethernet II\n")
         .append("    Destination MAC : ").append(f.dst == Util.BCAST_MAC ? "FF:FF:FF:FF:FF:FF (broadcast)" : Util.macStr(f.dst)).append("\n")
         .append("    Source MAC      : ").append(Util.macStr(f.src)).append("\n")
         .append("    EtherType       : 0x").append(String.format("%04X", f.type)).append(f.type == Packets.ETH_IP ? " (IPv4)" : f.type == Packets.ETH_ARP ? " (ARP)" : "").append("\n")
         .append("    CRC32           : valid\n");
        if (f.type == Packets.ETH_ARP) {
            Arp a = Arp.parse(f.payload);
            if (a != null) s.append("ARP  ").append(a.op == 1 ? "Request" : "Reply").append("\n")
                .append("    Sender : ").append(Util.ipStr(a.sip)).append("  ").append(Util.macStr(a.smac)).append("\n")
                .append("    Target : ").append(Util.ipStr(a.tip)).append("  ").append(a.op == 1 ? "(unknown yet)" : Util.macStr(a.tmac)).append("\n");
        } else {
            Ip p = Ip.parse(f.payload);
            if (p == null) s.append("IP header checksum invalid!\n");
            else {
                s.append("LAYER 3 (Network)  IPv4\n")
                 .append("    Source IP       : ").append(Util.ipStr(p.src)).append("\n")
                 .append("    Destination IP  : ").append(p.dst == Util.BCAST_IP ? "255.255.255.255 (broadcast)" : Util.ipStr(p.dst)).append("\n")
                 .append("    TTL             : ").append(p.ttl).append("   (decreases by 1 at every router)\n")
                 .append("    Protocol        : ").append(p.proto == Packets.P_ICMP ? "1 (ICMP)" : p.proto == Packets.P_UDP ? "17 (UDP)" : p.proto == Packets.P_RIP ? "200 (RIP routing update)" : String.valueOf(p.proto)).append("\n")
                 .append("    Header checksum : valid\n");
                if (p.proto == Packets.P_ICMP) {
                    Icmp i = Icmp.parse(p.payload);
                    if (i != null) s.append("LAYER 4 / ICMP\n    Type : ").append(i.type).append(" (").append(Icmp.name(i.type)).append(")   Code : ").append(i.code).append("\n    Identifier : ").append(i.id).append("   Sequence : ").append(i.seq).append("\n");
                } else if (p.proto == Packets.P_UDP) {
                    Udp u = Udp.parse(p.payload);
                    if (u != null) {
                        s.append("LAYER 4 (Transport)  UDP\n    Source port : ").append(u.sport).append("\n    Dest. port  : ").append(u.dport)
                         .append(u.dport == 53 || u.sport == 53 ? "   (DNS)" : u.dport == 5000 || u.sport == 5000 ? "   (VMsg)" : "").append("\n");
                        s.append("LAYER 7 (Application)\n    Data : \"").append(u.text().replaceAll("[^\\x20-\\x7E]", ".")).append("\"\n");
                    }
                } else if (p.proto == Packets.P_RIP && p.payload.length >= 2) {
                    java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(p.payload);
                    int cnt = b.getShort() & 0xFFFF;
                    s.append("LAYER 7 (Routing protocol)  RIP, ").append(cnt).append(" route(s) advertised\n");
                    for (int k = 0; k < cnt && b.remaining() >= 6; k++) { int net = b.getInt(), len = b.get() & 255, met = b.get() & 255; s.append("    ").append(Util.cidr(net, len)).append("   metric ").append(met).append(met >= 16 ? " (unreachable)" : "").append("\n"); }
                }
            }
        }
        s.append("\nRAW BYTES\n").append(hexDump(raw));
        pduInfo.setText(s.toString()); pduInfo.setCaretPosition(0);
    }

    // ================================================================ PDU list (send traffic)
    private void firePdu(String src, String dst, String type) {
        if (src == null || dst.isEmpty()) return;
        String cmd = type.startsWith("Trace") ? "TRACE " + dst : type.equals("Message") ? "MSG " + dst + " hello from " + src : "PING " + dst + " 1";
        String ok = type.startsWith("Trace") ? "destination reached" : type.equals("Message") ? "ack received" : "Reply from";
        long start = System.currentTimeMillis();
        StringBuffer cap = new StringBuffer();
        final int[] row = new int[1];
        Consumer<Monitor.Event> tap = ev -> { if (ev.kind.equals("OUT") && ev.node.equals(src)) cap.append(ev.detail).append('\n'); };
        taps.add(tap);
        try {
            SwingUtilities.invokeAndWait(() -> {
                append(explain, "\n>>> You sent a " + type + " from " + src + " to " + dst);
                row[0] = pduModel.getRowCount();
                pduModel.addRow(new Object[]{">", "In progress", src, dst, type, "-"});
            });
        } catch (Exception ignored) { }
        mon.exec(src, cmd, 900000);
        SwingUtilities.invokeLater(() -> {
            taps.remove(tap);
            boolean success = cap.toString().contains(ok);
            if (row[0] < pduModel.getRowCount()) {
                pduModel.setValueAt(success ? "Successful" : "Failed", row[0], 1);
                pduModel.setValueAt(String.format("%.1f", (System.currentTimeMillis() - start) / 1000.0), row[0], 5);
            }
        });
    }

    // ================================================================ device console (double-click a device)
    private final class DeviceWindow extends JDialog {
        private static final long serialVersionUID = 1L;
        final String node; final JTextArea out = new JTextArea(); final JTextField in = new JTextField();
        final Consumer<Monitor.Event> tap;
        DeviceWindow(String node) {
            super(VirtNetGui.this, node + " - device console", false);
            this.node = node;
            setDefaultCloseOperation(DISPOSE_ON_CLOSE);
            setSize(660, 460); setLocationRelativeTo(VirtNetGui.this);
            out.setEditable(false); out.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13)); out.setBackground(new Color(18, 20, 24)); out.setForeground(new Color(130, 255, 140));
            Topology.NodeSpec s = topo.find(node);
            StringBuilder hdr = new StringBuilder("Device " + node + "  (" + s.type + ")\n");
            for (Topology.IfaceSpec i : s.ifs)
                hdr.append(String.format("  %-5s %-18s MAC %s  UDP:%d <-> %s%n", i.name, i.ip == 0 ? "(no IP)" : Util.cidr(i.ip, i.prefix), Util.macStr(i.mac), i.port, i.peer == null ? "-" : i.peer.full()));
            hdr.append("\nCommands: ").append(s.type.equals("switch") ? "mactable" : "ping <host|ip> [n]   traceroute <host|ip>   msg <host> <text>   lookup <name>   routes   arp").append("   clear\n\n");
            out.setText(hdr.toString());
            JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
            if (s.type.equals("switch")) bar.add(btn("MAC table", "mactable"));
            else { bar.add(btn("Routing table", "routes")); bar.add(btn("ARP table", "arp")); }
            JButton clr = new JButton("Clear"); clr.addActionListener(e -> out.setText("")); bar.add(clr);
            setLayout(new BorderLayout());
            add(bar, BorderLayout.NORTH); add(new JScrollPane(out), BorderLayout.CENTER);
            JPanel bottom = new JPanel(new BorderLayout()); bottom.add(new JLabel(" " + node + "> "), BorderLayout.WEST); bottom.add(in, BorderLayout.CENTER);
            add(bottom, BorderLayout.SOUTH);
            tap = ev -> { if (ev.kind.equals("OUT") && ev.node.equals(node)) { out.append(ev.detail + "\n"); out.setCaretPosition(out.getDocument().getLength()); } };
            taps.add(tap);
            addWindowListener(new WindowAdapter() { @Override public void windowClosed(WindowEvent e) { taps.remove(tap); } });
            in.addActionListener(e -> { String l = in.getText().trim(); in.setText(""); run(l); });
            if (!s.type.equals("switch")) run("routes");
        }
        JButton btn(String label, String cmd) { JButton b = new JButton(label); b.addActionListener(e -> run(cmd)); return b; }
        void run(String line) {
            if (line.isEmpty()) return;
            out.append(node + "> " + line + "\n");
            String[] a = line.split("\\s+"); String c = a[0].toLowerCase(), rest = line.substring(a[0].length()).trim(), cmd;
            switch (c) {
                case "ping": cmd = "PING " + rest; break;
                case "traceroute": case "tracert": cmd = "TRACE " + rest; break;
                case "msg": cmd = "MSG " + rest; break;
                case "lookup": case "nslookup": cmd = "LOOKUP " + rest; break;
                case "routes": case "route": cmd = "ROUTES"; break;
                case "arp": cmd = "ARP"; break;
                case "mactable": cmd = "MACTABLE"; break;
                case "clear": out.setText(""); return;
                default: out.append("unknown command\n"); return;
            }
            if (rest.isEmpty() && !cmd.equals("ROUTES") && !cmd.equals("ARP") && !cmd.equals("MACTABLE")) { out.append("missing argument\n"); return; }
            final String send = cmd;
            Thread t = new Thread(() -> mon.exec(node, send, 900000), "dev-cmd"); t.setDaemon(true); t.start();
        }
    }
    private final Map<String, DeviceWindow> windows = new HashMap<>();
    private void openDevice(String node) {
        DeviceWindow w = windows.get(node);
        if (w == null || !w.isDisplayable()) { w = new DeviceWindow(node); windows.put(node, w); }
        w.setVisible(true); w.toFront();
    }

    // ================================================================ topology canvas
    private final class TopoPanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private static final int LEGEND_H = 26;

        TopoPanel() {
            setBackground(new Color(248, 250, 252));
            ToolTipManager.sharedInstance().registerComponent(this);
            addMouseListener(new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) {
                    Point2D.Double vp = toVirtual(e.getX(), e.getY());
                    for (Map.Entry<String, Point2D.Double> en : pos.entrySet()) {
                        if (Math.abs(vp.x - en.getValue().x) < 40 && Math.abs(vp.y - en.getValue().y) < 26) {
                            selected = en.getKey();
                            if (nodeSelector != null) nodeSelector.setSelectedItem(selected);
                            repaint();
                            if (e.getClickCount() == 2) openDevice(selected);
                            return;
                        }
                    }
                    int li = findLinkAt(vp.x, vp.y);
                    if (li >= 0 && linkSelector != null) linkSelector.setSelectedIndex(li);
                }
            });
            addMouseMotionListener(new MouseMotionAdapter() {
                @Override public void mouseMoved(MouseEvent e) {
                    Point2D.Double vp = toVirtual(e.getX(), e.getY());
                    for (Map.Entry<String, Point2D.Double> en : pos.entrySet()) {
                        if (Math.abs(vp.x - en.getValue().x) < 40 && Math.abs(vp.y - en.getValue().y) < 26) {
                            setToolTipText(nodeTooltip(en.getKey()));
                            return;
                        }
                    }
                    int li = findLinkAt(vp.x, vp.y);
                    if (li >= 0) {
                        Topology.IfaceSpec[] l = topo.links.get(li);
                        boolean down = mon.linkDown(l[0]) || mon.linkDown(l[1]);
                        setToolTipText("<html><b>Cable: " + l[0].full() + " &lt;-&gt; " + l[1].full() + "</b><br>UDP: "
                            + l[0].port + " &lt;-&gt; " + l[1].port + "<br>Status: " + (down ? "CUT (down)" : "UP") + "</html>");
                    } else {
                        setToolTipText(null);
                    }
                }
            });
        }

        private double scale() { return Math.max(0.2, Math.min(getWidth() / VW, Math.max(100, getHeight() - LEGEND_H) / VH)); }
        private double ox(double s) { return (getWidth() - VW * s) / 2.0; }
        private double oy(double s) { return (getHeight() - LEGEND_H - VH * s) / 2.0; }
        private Point2D.Double toVirtual(int mx, int my) {
            double s = scale();
            return new Point2D.Double((mx - ox(s)) / s, (my - oy(s)) / s);
        }

        private int findLinkAt(double vx, double vy) {
            for (int i = 0; i < topo.links.size(); i++) {
                Topology.IfaceSpec[] l = topo.links.get(i);
                Point2D.Double a = pos.get(l[0].node), b = pos.get(l[1].node);
                if (a != null && b != null && Line2D.ptSegDist(a.x, a.y, b.x, b.y, vx, vy) < 10) return i;
            }
            return -1;
        }

        private String nodeTooltip(String name) {
            Topology.NodeSpec s = topo.find(name);
            if (s == null) return null;
            StringBuilder sb = new StringBuilder("<html><b>").append(s.name).append("</b> (").append(s.type).append(s.name.equals(topo.dnsNode) ? ", DNS" : "")
                .append(") — ").append(mon.isAlive(s.name) ? "UP" : "POWERED OFF").append("<br>");
            for (Topology.IfaceSpec i : s.ifs) {
                sb.append(i.name).append(": ");
                if (i.ip != 0) sb.append(Util.cidr(i.ip, i.prefix)).append(" | ");
                sb.append("UDP:").append(i.port).append(mon.linkDown(i) ? " [DOWN]" : "").append("<br>");
            }
            sb.append("<i>Double-click to open console</i></html>");
            return sb.toString();
        }

        void envelope(Graphics2D g, double x, double y, Color c) {
            Rectangle2D.Double r = new Rectangle2D.Double(x - 9, y - 6, 18, 12);
            g.setColor(c); g.fill(r);
            g.setColor(Color.BLACK); g.draw(r);
            g.setColor(Color.WHITE);
            g.draw(new Line2D.Double(x - 9, y - 6, x, y + 1)); g.draw(new Line2D.Double(x + 9, y - 6, x, y + 1));
        }

        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            Graphics2D gv = (Graphics2D) g.create();
            double sc = scale();
            gv.translate(ox(sc), oy(sc));
            gv.scale(sc, sc);
            gv.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));

            for (Topology.IfaceSpec[] l : topo.links) {
                Point2D.Double a = pos.get(l[0].node), b = pos.get(l[1].node);
                boolean d0 = mon.linkDown(l[0]), d1 = mon.linkDown(l[1]), down = d0 || d1;
                gv.setColor(down ? new Color(210, 40, 40) : new Color(95, 105, 118));
                gv.setStroke(down ? new BasicStroke(2.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, new float[]{6f, 6f}, 0f) : new BasicStroke(2.2f));
                gv.draw(new Line2D.Double(a, b));
                gv.setStroke(new BasicStroke(1f));
                double len = a.distance(b);
                if (len > 1) {
                    double ux = (b.x - a.x) / len, uy = (b.y - a.y) / len;
                    dot(gv, a.x + ux * 42, a.y + uy * 42, !d0 && !down && mon.isAlive(l[0].node));
                    dot(gv, b.x - ux * 42, b.y - uy * 42, !d1 && !down && mon.isAlive(l[1].node));
                }
                Topology.IfaceSpec ip = l[0].ip != 0 ? l[0] : l[1];
                if (ip.ip != 0 && !topo.find(l[0].node).type.equals("host") && !topo.find(l[1].node).type.equals("host")) {
                    String lab = Util.cidr(ip.ip & Util.mask(ip.prefix), ip.prefix);
                    gv.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 9));
                    FontMetrics fm = gv.getFontMetrics();
                    int tw = fm.stringWidth(lab), th = fm.getHeight();
                    double mx = (a.x + b.x) / 2.0, my = (a.y + b.y) / 2.0;
                    RoundRectangle2D pill = new RoundRectangle2D.Double(mx - tw / 2.0 - 4, my - th / 2.0 - 1, tw + 8, th + 1, 7, 7);
                    gv.setColor(new Color(255, 255, 255, 240)); gv.fill(pill);
                    gv.setColor(new Color(205, 212, 222)); gv.draw(pill);
                    gv.setColor(new Color(55, 65, 81));
                    gv.drawString(lab, (float) (mx - tw / 2.0), (float) (my + fm.getAscent() / 2.0 - 1));
                }
            }

            for (Topology.NodeSpec s : topo.nodes.values()) drawNode(gv, s);

            // waiting packets sit above the sending device
            for (Map.Entry<String, List<Color>> en : new ArrayList<>(waiting.entrySet())) {
                Point2D.Double p = pos.get(en.getKey()); if (p == null) continue;
                List<Color> l = en.getValue();
                for (int i = 0; i < Math.min(l.size(), 5); i++) envelope(gv, p.x - 24 + i * 12, p.y - 34, l.get(i));
                if (l.size() > 5) { gv.setColor(Color.BLACK); gv.drawString("+" + (l.size() - 5), (float) (p.x + 40), (float) (p.y - 30)); }
            }

            long now = System.currentTimeMillis();
            synchronized (flying) {
                flying.removeIf(p -> now - p.t0 > p.dur);
                for (Pkt p : flying) {
                    double f = Math.min(1.0, (now - p.t0) / (double) p.dur);
                    envelope(gv, p.a.x + (p.b.x - p.a.x) * f, p.a.y + (p.b.y - p.a.y) * f, p.c);
                }
            }
            gv.dispose();

            // clean screen-space legend bar at bottom
            int ly = getHeight() - LEGEND_H;
            g.setColor(new Color(241, 244, 248));
            g.fillRect(0, ly, getWidth(), LEGEND_H);
            g.setColor(new Color(215, 220, 228));
            g.drawLine(0, ly, getWidth(), ly);
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
            int x = 10, ty = ly + 17;
            x = swatch(g, x, ly + 8, tagColor("ARP"), "ARP");
            x = swatch(g, x, ly + 8, tagColor("ICMP"), "ICMP");
            x = swatch(g, x, ly + 8, tagColor("UDP"), "UDP (DNS/Msg)");
            x = swatch(g, x, ly + 8, tagColor("RIP"), "RIP");
            g.setColor(new Color(90, 95, 105));
            g.drawString("|  Double-click device for console  |  Red dashed = cut cable", x + 4, ty);
        }

        private int swatch(Graphics2D g, int x, int y, Color c, String label) {
            g.setColor(c); g.fillRoundRect(x, y, 11, 11, 3, 3);
            g.setColor(Color.DARK_GRAY); g.drawRoundRect(x, y, 11, 11, 3, 3);
            g.setColor(new Color(55, 60, 70)); g.drawString(label, x + 15, y + 10);
            return x + 15 + g.getFontMetrics().stringWidth(label) + 12;
        }

        void dot(Graphics2D g, double x, double y, boolean ok) {
            g.setColor(ok ? new Color(36, 185, 68) : new Color(220, 40, 40));
            g.fill(new Ellipse2D.Double(x - 4, y - 4, 8, 8));
            g.setColor(Color.WHITE);
            g.draw(new Ellipse2D.Double(x - 4, y - 4, 8, 8));
        }

        void drawNode(Graphics2D g, Topology.NodeSpec s) {
            Point2D.Double p = pos.get(s.name);
            boolean alive = mon.isAlive(s.name);
            Color fill = !alive ? new Color(185, 190, 196)
                : s.type.equals("router") ? new Color(247, 168, 72)
                : s.type.equals("switch") ? new Color(115, 202, 138)
                : new Color(108, 174, 242);
            double w = s.type.equals("router") ? 68 : s.type.equals("switch") ? 62 : 66;
            double h = s.type.equals("router") ? 46 : 32;
            Shape sh = s.type.equals("router")
                ? new Ellipse2D.Double(p.x - w / 2, p.y - h / 2, w, h)
                : new RoundRectangle2D.Double(p.x - w / 2, p.y - h / 2, w, h, 10, 10);

            // subtle shadow
            g.setColor(new Color(0, 0, 0, 22));
            Shape shadow = s.type.equals("router")
                ? new Ellipse2D.Double(p.x - w / 2 + 2, p.y - h / 2 + 3, w, h)
                : new RoundRectangle2D.Double(p.x - w / 2 + 2, p.y - h / 2 + 3, w, h, 10, 10);
            g.fill(shadow);

            g.setColor(fill); g.fill(sh);
            boolean hl = s.name.equals(highlight);
            g.setColor(hl ? new Color(225, 35, 115) : s.name.equals(selected) ? new Color(25, 90, 210) : new Color(65, 72, 82));
            g.setStroke(new BasicStroke(hl ? 3.5f : s.name.equals(selected) ? 2.8f : 1.5f));
            g.draw(sh);
            g.setStroke(new BasicStroke(1f));

            g.setColor(new Color(20, 24, 30));
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
            FontMetrics fm = g.getFontMetrics();
            g.drawString(s.name, (float) (p.x - fm.stringWidth(s.name) / 2.0), (float) (p.y + 5));

            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
            if (s.name.equals(topo.dnsNode)) {
                String dns = "DNS";
                int dw = g.getFontMetrics().stringWidth(dns) + 8;
                RoundRectangle2D badge = new RoundRectangle2D.Double(p.x - dw / 2.0, p.y - h / 2 - 14, dw, 13, 6, 6);
                g.setColor(new Color(88, 80, 210)); g.fill(badge);
                g.setColor(Color.WHITE);
                g.drawString(dns, (float) (p.x - g.getFontMetrics().stringWidth(dns) / 2.0), (float) (p.y - h / 2 - 4));
            }
            if (!s.type.equals("switch") && !s.type.equals("router") && !s.ifs.isEmpty()) {
                String ip = Util.ipStr(s.ifs.get(0).ip);
                g.setColor(new Color(45, 55, 70));
                g.drawString(ip, (float) (p.x - g.getFontMetrics().stringWidth(ip) / 2.0), (float) (p.y + h / 2 + 13));
            }
            if (!alive) {
                g.setColor(new Color(210, 35, 35));
                g.setStroke(new BasicStroke(2.8f));
                g.draw(new Line2D.Double(p.x - 18, p.y - 12, p.x + 18, p.y + 12));
                g.draw(new Line2D.Double(p.x + 18, p.y - 12, p.x - 18, p.y + 12));
                g.setStroke(new BasicStroke(1f));
            }
        }
    }
}
