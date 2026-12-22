package com.p2pchat.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Фото профиля. В профиле (и в пакетах присутствия) хранится только хэш
 * фото (16 hex-символов), сами картинки (JPEG до 64 КБ) передаются отдельно
 * и только тем, у кого такой картинки ещё нет:
 *   - если владелец достижим - запрос aget ему через сеть (с ретрансляцией);
 *   - иначе - соседям: вдруг у кого-то есть копия в кэше.
 * Принимается только картинка, хэш которой совпадает с хэшем из профиля, -
 * подменить чужое фото нельзя.
 */
final class Avatars {
    static final int MAX = 64 * 1024;

    private final Node n;
    private final Map<String, String> want = new HashMap<String, String>();   // id -> нужный хэш
    private final Map<String, Long> asked = new HashMap<String, Long>();
    private long lastTick;

    Avatars(Node n) {
        this.n = n;
    }

    static boolean validHash(Object h) {
        return h instanceof String && ((String) h).matches("[0-9a-f]{16}");
    }

    static String hash(byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < 8; i++) s.append(String.format("%02x", d[i] & 0xff));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isJpeg(byte[] b) {
        return b.length > 4 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8;
    }

    File dir() {
        File d = new File(n.store.dir(), "avatars");
        d.mkdirs();
        return d;
    }

    File cached(String id, String h) {
        if (id == null || !validHash(h)) return null;
        File f = new File(dir(), id + "_" + h + ".jpg");
        return f.isFile() ? f : null;
    }

    /** Удалить фото пользователя, кроме keep (null - все). */
    void remove(String id, String keep) {
        File[] list = dir().listFiles();
        if (list == null) return;
        for (File f : list) {
            String nm = f.getName();
            if (nm.startsWith(id + "_") && (keep == null || !nm.equals(id + "_" + keep + ".jpg"))) f.delete();
        }
    }

    /** Удалить кэш всех чужих фото (своё остаётся). */
    void clearOthers() {
        File[] list = dir().listFiles();
        if (list != null) for (File f : list) if (!f.getName().startsWith(n.myId + "_")) f.delete();
        want.clear();
    }

    /** Профиль сотрудника пришёл или изменился: запомнить, какое фото нужно. */
    void onProfile(String id, String h) {
        if (!validHash(h)) {
            want.remove(id);
            remove(id, null);
            return;
        }
        if (cached(id, h) != null) want.remove(id);
        else want.put(id, h);
        remove(id, h);                 // старое фото больше не нужно
    }

    /** Своё фото. Возвращает хэш или null, если картинка не подходит. */
    String setOwn(byte[] jpeg) {
        if (jpeg == null || jpeg.length > MAX || !isJpeg(jpeg)) return null;
        String h = hash(jpeg);
        if (!write(n.myId, h, jpeg)) return null;
        remove(n.myId, h);
        return h;
    }

    private boolean write(String id, String h, byte[] b) {
        File tmp = new File(dir(), id + "_" + h + ".tmp");
        try {
            FileOutputStream o = new FileOutputStream(tmp);
            o.write(b);
            o.close();
            return tmp.renameTo(new File(dir(), id + "_" + h + ".jpg"));
        } catch (IOException e) {
            tmp.delete();
            return false;
        }
    }

    /** Запросить недостающие фото (не чаще раза в 20 с на человека). */
    void tick(long now) {
        if (now - lastTick < 3000) return;
        lastTick = now;
        Iterator<Map.Entry<String, String>> it = want.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> e = it.next();
            String id = e.getKey(), h = e.getValue();
            if (cached(id, h) != null) {
                it.remove();
                continue;
            }
            Long last = asked.get(id);
            if (last != null && now - last < 20000) continue;
            asked.put(id, now);
            if (n.reachable(id)) {
                Map<String, Object> p = n.packet(id, "aget");
                p.put("id", id);
                p.put("h", h);
                n.forward(p);
            } else {
                for (Link l : new ArrayList<Link>(n.links)) {
                    if (l.peerId != null) l.send(Json.obj("type", "aget", "id", id, "h", h));
                }
            }
        }
    }

    private Map<String, Object> data(String id, String h) {
        File f = cached(id, h);
        if (f == null) return null;
        try {
            return Json.obj("id", id, "h", h, "d", Base64.getEncoder().encodeToString(Store.readAll(f)));
        } catch (IOException e) {
            return null;
        }
    }

    /** Запрос через сеть (обычно - владельцу фото). */
    void onGetRouted(String src, Map<String, Object> m) {
        Map<String, Object> d = data(Json.str(m, "id"), Json.str(m, "h"));
        if (d == null) return;
        Map<String, Object> p = n.packet(src, "ava");
        p.putAll(d);
        n.forward(p);
    }

    /** Запрос от соседа: отдаём из кэша, если есть. */
    void onGetLink(Link l, Map<String, Object> m) {
        Map<String, Object> d = data(Json.str(m, "id"), Json.str(m, "h"));
        if (d == null) return;
        d.put("type", "ava");
        l.send(d);
    }

    void onData(Map<String, Object> m) {
        String id = Json.str(m, "id"), h = Json.str(m, "h");
        if (!Protocol.validId(id) || !validHash(h) || !h.equals(want.get(id))) return;   // только то, что просили
        byte[] b;
        try {
            b = Base64.getDecoder().decode(Json.str(m, "d"));
        } catch (RuntimeException e) {
            return;
        }
        if (b.length > MAX || !isJpeg(b) || !hash(b).equals(h)) return;                 // подмена - отбрасываем
        if (!write(id, h, b)) return;
        remove(id, h);
        want.remove(id);
        n.changed();
    }
}
