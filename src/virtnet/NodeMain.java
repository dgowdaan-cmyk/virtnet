package virtnet;

/** Runs ONE node as its own OS process:  java virtnet.NodeMain topology.conf H1 9000 */
public class NodeMain {
    public static void main(String[] a) throws Exception {
        Topology t = Topology.load(a[0]);
        Topology.NodeSpec s = t.find(a[1]);
        Node n = Node.create(s, t);
        n.onMonitorLost = () -> System.exit(0);
        n.start(Integer.parseInt(a[2]));
        Thread.currentThread().join();
    }
}
