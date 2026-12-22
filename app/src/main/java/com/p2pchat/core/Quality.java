package com.p2pchat.core;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Качество связи по серии пингов: задержка (RTT) и доля потерь
 * за последние 10 попыток. Используется и для канала до соседа, и для
 * сквозного пинга до устройства через ретрансляторы.
 */
public final class Quality {
    private static final int WINDOW = 10;
    private static final long LOST_AFTER_MS = 6000;

    private final Map<Long, Long> pending = new LinkedHashMap<Long, Long>();
    private final boolean[] hist = new boolean[WINDOW];
    private int histLen, histPos;
    private long seq;
    private long rtt = -1;              // мс, сглаженное; -1 - ещё не измеряли
    private long lastRtt = -1;

    /** Новый пинг: возвращает его номер. */
    public long next(long now) {
        expire(now);
        long n = ++seq;
        pending.put(n, now);
        return n;
    }

    public void pong(long n, long now) {
        Long sent = pending.remove(n);
        if (sent == null) return;
        long r = Math.max(0, now - sent);
        lastRtt = r;
        rtt = rtt < 0 ? r : (rtt + r) / 2;
        push(true);
    }

    public void expire(long now) {
        Iterator<Map.Entry<Long, Long>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > LOST_AFTER_MS) {
                it.remove();
                push(false);
            }
        }
    }

    private void push(boolean ok) {
        hist[histPos] = ok;
        histPos = (histPos + 1) % WINDOW;
        if (histLen < WINDOW) histLen++;
    }

    public long rtt() {
        return rtt;
    }

    public long lastRtt() {
        return lastRtt;
    }

    /** Доля потерь 0..1 (0, пока нет данных). */
    public double loss() {
        if (histLen == 0) return 0;
        int lost = 0;
        for (int i = 0; i < histLen; i++) if (!hist[i]) lost++;
        return (double) lost / histLen;
    }

    public int lossPercent() {
        return (int) Math.round(loss() * 100);
    }

    /** Уровень для светового индикатора: 3 - отлично, 2 - средне, 1 - плохо. */
    public int level() {
        return level(rtt, loss());
    }

    public static int level(long rtt, double loss) {
        if (loss >= 0.5) return 1;
        if (rtt < 0) return 2;                       // ещё не измеряли
        if (rtt < 150 && loss < 0.1) return 3;
        if (rtt < 600 && loss < 0.35) return 2;
        return 1;
    }
}
