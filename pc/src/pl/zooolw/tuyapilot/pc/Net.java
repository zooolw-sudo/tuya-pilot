package pl.zooolw.tuyapilot.pc;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Map;

import pl.zooolw.tuyapilot.core.Json;

/** Sieć domowa i VPN widziane z komputera, w tej samej postaci co na telefonie. */
final class Net {

    private Net() { }

    private static Map<String, Object> cached;
    private static long cachedAt;

    static synchronized Map<String, Object> info() {
        long now = System.nanoTime();
        if (cached == null || now - cachedAt > 10_000_000_000L) {
            cached = read();
            cachedAt = now;
        }
        return cached;
    }

    private static Map<String, Object> read() {
        String main = defaultAddress();
        boolean vpn = false;
        String ip = null, broadcast = null, label = null;
        int best = 0;
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                String name = (n.getName() + " " + n.getDisplayName()).toLowerCase();
                for (InterfaceAddress a : n.getInterfaceAddresses()) {
                    if (!(a.getAddress() instanceof Inet4Address)) continue;
                    byte[] b = a.getAddress().getAddress();
                    boolean cgnat = (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64; // adresy Tailscale
                    if (cgnat || name.matches(".*(tailscale|wireguard|openvpn|\\bvpn|\\btap|\\btun).*")) {
                        vpn = true;
                        continue;
                    }
                    if (a.getAddress().isLinkLocalAddress()) continue;
                    // karty maszyn wirtualnych i WSL też mają adresy prywatne
                    boolean virtual = name.matches(".*(virtual|hyper-v|vethernet|vmware|docker|wsl).*");
                    int score = a.getAddress().getHostAddress().equals(main) ? 3 : virtual ? 1 : 2;
                    if (score <= best) continue;
                    best = score;
                    ip = a.getAddress().getHostAddress();
                    broadcast = a.getBroadcast() == null ? null : a.getBroadcast().getHostAddress();
                    label = name.matches(".*(wi-?fi|wireless|wlan|802\\.11).*") ? "Wi-Fi" : "Sieć lokalna";
                }
            }
        } catch (Exception ignored) { }
        return Json.map("wifi", ip != null, "vpn", vpn, "online", ip != null || vpn, "ip", ip, "broadcast", broadcast, "label", label);
    }

    /** Adres, z którego wychodzi ruch do internetu. „connect” na UDP niczego nie wysyła. */
    private static String defaultAddress() {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(InetAddress.getByAddress(new byte[]{8, 8, 8, 8}), 53);
            return s.getLocalAddress().getHostAddress();
        } catch (Exception e) {
            return null;
        }
    }
}
