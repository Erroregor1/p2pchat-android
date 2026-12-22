package com.p2pchat.core;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * TCP-канал до соседа. Чтение и запись - в своих потоках: запись идёт через
 * очередь, поэтому медленный сосед не блокирует ядро. При переполнении
 * очереди лишние пакеты отбрасываются (части файлов будут запрошены снова).
 */
public final class Link {
    public interface Handler {
        void onLinkMessage(Link l, Map<String, Object> msg);

        void onLinkClosed(Link l);
    }

    private static final byte[] STOP = new byte[0];

    public final String ip;
    public final boolean outgoing;          // true - мы открыли канал
    public final long opened = System.currentTimeMillis();
    // заполняет ядро после hello
    public String peerId;
    public int peerPort;
    public long lastRx = System.currentTimeMillis();
    public long lastPing;
    public final Quality q = new Quality();

    private final Socket sock;
    private final InputStream in;
    private final OutputStream out;
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<byte[]>(2048);
    private volatile boolean closed;

    public Link(Socket sock, boolean outgoing) throws IOException {
        this.sock = sock;
        this.outgoing = outgoing;
        this.ip = sock.getInetAddress().getHostAddress();
        try {
            sock.setKeepAlive(true);
            sock.setTcpNoDelay(true);
        } catch (IOException ignored) {
            // не критично
        }
        this.in = new BufferedInputStream(sock.getInputStream(), 64 * 1024);
        this.out = sock.getOutputStream();
    }

    public boolean isClosed() {
        return closed;
    }

    public int queued() {
        return queue.size();
    }

    public boolean send(Map<String, Object> m) {
        return !closed && queue.offer(Protocol.encode(m));
    }

    public void start(final Handler h) {
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[Config.MAX_LINE + 1];
                try {
                    while (!closed) {
                        int n = 0;
                        boolean tooLong = false;
                        while (true) {
                            int b = in.read();
                            if (b < 0) throw new IOException("eof");
                            if (b == '\n') break;
                            if (n >= Config.MAX_LINE) tooLong = true;
                            else buf[n++] = (byte) b;
                        }
                        if (tooLong) continue;                  // слишком длинный пакет - пропускаем
                        Map<String, Object> m = Protocol.decode(buf, n);
                        if (m != null) h.onLinkMessage(Link.this, m);
                    }
                } catch (IOException ignored) {
                    // канал оборван
                } catch (RuntimeException e) {
                    e.printStackTrace();
                }
                close();
                h.onLinkClosed(Link.this);
            }
        }, "link-rx-" + ip);
        Thread writer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (true) {
                        byte[] b = queue.take();
                        if (b == STOP) break;
                        out.write(b);
                        if (queue.isEmpty()) out.flush();
                    }
                } catch (Exception ignored) {
                    // канал оборван
                }
                close();
            }
        }, "link-tx-" + ip);
        reader.setDaemon(true);
        writer.setDaemon(true);
        reader.start();
        writer.start();
    }

    public void close() {
        if (closed) return;
        closed = true;
        queue.clear();
        queue.offer(STOP);
        try {
            sock.close();
        } catch (IOException ignored) {
            // уже закрыт
        }
    }
}
