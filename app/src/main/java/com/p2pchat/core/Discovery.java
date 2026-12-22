package com.p2pchat.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Map;

/**
 * Поиск соседей в Wi-Fi сети: UDP broadcast "probe" раз в интервал
 * (в режиме энергосбережения - реже), соседи отвечают "announce".
 * О каждом найденном узле сообщает ядру - оно открывает TCP-канал.
 */
public final class Discovery {
    public interface Listener {
        void onFound(String id, String ip, int port);

        long scanIntervalMs();
    }

    private final String myId;
    private final int tcpPort, udpPort;
    private final Listener listener;
    private DatagramSocket sock;
    private volatile boolean stop;
    private volatile boolean scanNow;

    public Discovery(String myId, int tcpPort, int udpPort, Listener listener) {
        this.myId = myId;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
        this.listener = listener;
    }

    public boolean start() {
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(udpPort));
            s.setSoTimeout(500);
            sock = s;
        } catch (IOException e) {
            return false;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "discovery");
        t.setDaemon(true);
        t.start();
        return true;
    }

    public void stop() {
        stop = true;
        if (sock != null) sock.close();
    }

    /** Просканировать немедленно (кнопка «Обновить»). */
    public void scanNow() {
        scanNow = true;
    }

    private byte[] payload(String kind) {
        return Protocol.encode(Json.obj("type", kind, "id", myId, "port", tcpPort));
    }

    private void loop() {
        byte[] buf = new byte[2048];
        long lastProbe = 0;
        while (!stop) {
            long now = System.currentTimeMillis();
            if (scanNow || now - lastProbe >= listener.scanIntervalMs()) {
                scanNow = false;
                lastProbe = now;
                byte[] probe = payload("probe");
                for (String target : NetUtil.broadcastTargets()) {
                    try {
                        sock.send(new DatagramPacket(probe, probe.length, InetAddress.getByName(target), udpPort));
                    } catch (IOException ignored) {
                        // адрес недоступен - пробуем остальные
                    }
                }
            }
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                sock.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            } catch (IOException e) {
                if (stop) return;
                sleep(200);
                continue;
            }
            Map<String, Object> m = Protocol.decode(p.getData(), p.getLength());
            if (m == null) continue;
            String id = Json.str(m, "id");
            String kind = Json.str(m, "type");
            long port = Json.num(m, "port", 0);
            if (!Protocol.validId(id) || myId.equals(id) || port <= 0 || port > 65535) continue;
            if ("probe".equals(kind)) {
                try {
                    byte[] a = payload("announce");
                    sock.send(new DatagramPacket(a, a.length, p.getAddress(), p.getPort()));
                } catch (IOException ignored) {
                    // не страшно
                }
            } else if (!"announce".equals(kind)) {
                continue;
            }
            listener.onFound(id, p.getAddress().getHostAddress(), (int) port);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
