package virtnet;

import java.awt.GraphicsEnvironment;
import java.io.File;
import java.util.*;
import javax.swing.SwingUtilities;

/**
 * Entry point.  java -cp out virtnet.Launcher [conf/topology.conf] [--headless] [--demo] [--fast] [--processes]
 *   --headless   no GUI, console only
 *   --demo       run the scripted demo automatically
 *   --fast       1 s routing updates instead of 3 s
 *   --sim        open the GUI directly in Simulation (step-by-step) mode
 *   --processes  run every node as a separate OS process (default: one thread per node)
 */
public class Launcher {
    public static void main(String[] args) throws Exception {
        String conf = "conf/topology.conf";
        boolean headless = false, demo = false, procs = false, sim = false;
        for (String a : args) {
            switch (a) {
                case "--headless": headless = true; break;
                case "--demo": demo = true; break;
                case "--processes": procs = true; break;
                case "--sim": sim = true; break;
                case "--fast": System.setProperty("virtnet.period", "1000"); break;
                default: conf = a;
            }
        }
        Topology topo = Topology.load(conf);
        Monitor mon = new Monitor(topo).start(9000);
        List<Node> nodes = new ArrayList<>();
        List<Process> processes = new ArrayList<>();
        for (Topology.NodeSpec s : topo.nodes.values()) {
            if (procs) {
                List<String> cmd = new ArrayList<>(Arrays.asList(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java"));
                for (String k : System.getProperties().stringPropertyNames()) if (k.startsWith("virtnet.")) cmd.add("-D" + k + "=" + System.getProperty(k));
                cmd.addAll(Arrays.asList("-cp", System.getProperty("java.class.path"), "virtnet.NodeMain", conf, s.name, String.valueOf(mon.port)));
                processes.add(new ProcessBuilder(cmd).inheritIO().start());
            } else {
                Node n = Node.create(s, topo); nodes.add(n); n.start(mon.port);
            }
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { for (Process p : processes) p.destroy(); }));
        if (!mon.awaitNodes(topo.nodes.size(), 15000)) System.out.println("warning: not all nodes connected");
        System.out.println("VirtNet: " + topo.nodes.size() + " nodes up (" + (procs ? "separate processes" : "threads") + "), monitor on TCP " + mon.port);

        Cli cli = new Cli(mon, topo);
        boolean gui = !headless && !GraphicsEnvironment.isHeadless();
        if (gui) {
            if (sim) Thread.sleep(Router.PERIOD * 2L + 500);      // let RIP converge, then open in Simulation mode
            final boolean simMode = sim;
            SwingUtilities.invokeLater(() -> { VirtNetGui g = new VirtNetGui(mon, topo); g.setVisible(true); if (simMode) g.setSimulationMode(true); });
        }
        boolean quit;
        if (demo) {
            if (gui) Thread.sleep(2000);
            cli.demo();
            if (!gui) System.exit(0);
            quit = cli.loop();
        } else quit = cli.loop();
        if (quit || !gui) System.exit(0);
    }
}
