package virtnet;

import virtnet.RouteTable.Route;

/** End host: one interface, a default gateway, ping/traceroute/message/DNS client. */
public class Host extends IpNode {
    public Host(Topology.NodeSpec s, Topology t) { super(s, t); }

    @Override protected void initRoutes() {
        forwarding = false;
        initConnected();
        if (spec.gw != 0) rt.add(new Route(0, 0, spec.gw, ifs.get(0), 1, 'S'));
    }
    @Override protected void onStart() { bindMessageService(); super.onStart(); }
}
