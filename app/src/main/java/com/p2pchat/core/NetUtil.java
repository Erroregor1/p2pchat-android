package com.p2pchat.core;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Сетевые утилиты: свой IP, широковещательные адреса. */
public final class NetUtil {
    private NetUtil() {
    }

    /** Локальный IP в Wi-Fi сети: UDP "connect" без отправки пакетов. */
    public static String localIp() {
        String[] probes = {"10.255.255.255", "192.168.255.255", "8.8.8.8"};
        for (String probe : probes) {
            DatagramSocket s = null;
            try {
                s = new DatagramSocket();
                s.connect(new InetSocketAddress(probe, 1));
                InetAddress a = s.getLocalAddress();
                if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isAnyLocalAddress()) {
                    return a.getHostAddress();
                }
            } catch (Exception ignored) {
                // пробуем следующий адрес
            } finally {
                if (s != null) s.close();
            }
        }
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address) return ia.getAddress().getHostAddress();
                }
            }
        } catch (Exception ignored) {
            // нет сети
        }
        return "127.0.0.1";
    }

    /** Broadcast-адреса: общий, всех интерфейсов (Wi-Fi, точка доступа, Wi-Fi Direct) и /24. */
    public static List<String> broadcastTargets() {
        Set<String> t = new LinkedHashSet<String>();
        t.add("255.255.255.255");
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getBroadcast() != null) t.add(ia.getBroadcast().getHostAddress());
                }
            }
        } catch (Exception ignored) {
            // используем то, что есть
        }
        String ip = localIp();
        String[] p = ip.split("\\.");
        if (p.length == 4 && !ip.startsWith("127.")) t.add(p[0] + "." + p[1] + "." + p[2] + ".255");
        return new ArrayList<String>(t);
    }
}
