package dev.mobilewebdav;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

final class NetworkAddresses {
    static final class Address {
        final String ip, network;
        Address(String ip, String network) { this.ip = ip; this.network = network; }
        String url(int port) { return "http://" + ip + ":" + port + "/"; }
    }

    static List<Address> local() {
        List<Address> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) return result;
            for (NetworkInterface net : Collections.list(interfaces)) {
                if (!net.isUp() || net.isLoopback()) continue;
                String name = net.getName().toLowerCase(Locale.ROOT);
                // Cellular interfaces often also have private addresses; do not present
                // those as LAN endpoints. Unknown OEM hotspot interface names are kept.
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp")
                        || name.startsWith("wwan") || name.startsWith("v4-rmnet")
                        || name.startsWith("tun") || name.startsWith("ipsec") || name.startsWith("clat")) continue;
                for (InetAddress address : Collections.list(net.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()
                            && !address.isLinkLocalAddress() && !address.isAnyLocalAddress()) {
                        result.add(new Address(address.getHostAddress(), net.getName()));
                    }
                }
            }
        } catch (SocketException ignored) {}
        result.sort((a, b) -> Integer.compare(priority(a.network), priority(b.network)));
        return result;
    }

    private static int priority(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.contains("ap") || n.contains("swlan")) return 0;
        if (n.contains("wlan") || n.contains("wifi")) return 1;
        return 2;
    }
}
