package com.p2pchat.core;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Передача фото и файлов частями по 32 КБ с докачкой.
 *
 * Отправитель только объявляет файл (в сообщении: fid, имя, размер, SHA-256)
 * и отдаёт части по запросу. Получатель сам тянет недостающие части
 * (fget, до 8 одновременно), пишет их в .part и запоминает, какие уже есть.
 * Список полученных частей сохраняется на диск - после обрыва связи или
 * перезапуска приложения докачка продолжается с того же места, как только
 * отправитель снова достижим (в том числе через другой маршрут).
 * В конце сверяется SHA-256; при несовпадении файл качается заново.
 */
final class Transfers {
    static final class Out {
        String fid, path, name, mime, sha;
        long size;
    }

    static final class In {
        String fid, src, mid, chat, name, mime, sha, path;
        long size;
        int cs, total;
        BitSet have = new BitSet();
        final Map<Integer, Long> pend = new HashMap<Integer, Long>();
        boolean done, failed, verifying;
        long started, finished;
    }

    private final Node n;
    private final Map<String, Out> outs = new LinkedHashMap<String, Out>();
    private final Map<String, In> ins = new LinkedHashMap<String, In>();

    Transfers(Node n) {
        this.n = n;
    }

    // ============================================================ отправитель
    void registerOut(String fid, File f, String name, String mime, long size, String sha) {
        Out o = new Out();
        o.fid = fid;
        o.path = f.getAbsolutePath();
        o.name = name;
        o.mime = mime;
        o.size = size;
        o.sha = sha;
        outs.put(fid, o);
        n.markDirty();
    }

    Map<String, Object> metaFor(String fid) {
        Out o = outs.get(fid);
        return Json.obj("fid", fid, "name", o.name, "size", o.size, "mime", o.mime, "sha", o.sha, "cs", (long) Config.CHUNK);
    }

    void onGet(String src, Map<String, Object> p) {
        String fid = Json.str(p, "fid");
        if (fid == null) return;
        File f;
        int cs;
        long size;
        Out o = outs.get(fid);
        In done = ins.get(fid);
        if (o != null) {
            f = new File(o.path);
            cs = Config.CHUNK;
            size = o.size;
        } else if (done != null && done.done) {                 // раздаём и полученный файл
            f = new File(done.path);
            cs = done.cs;
            size = done.size;
        } else {
            nack(src, fid);
            return;
        }
        if (!f.isFile() || f.length() != size) {
            nack(src, fid);
            return;
        }
        List<Object> idx = Json.list(p, "idx");
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            int count = 0;
            for (Object x : idx) {
                if (!(x instanceof Long) || ++count > 16) continue;
                long i = (Long) x;
                long off = i * cs;
                if (i < 0 || off >= size) continue;
                byte[] b = new byte[(int) Math.min(cs, size - off)];
                raf.seek(off);
                raf.readFully(b);
                Map<String, Object> c = n.packet(src, "fchunk");
                c.put("fid", fid);
                c.put("i", i);
                c.put("d", Base64.getEncoder().encodeToString(b));
                if (!n.forward(c)) break;
            }
        } catch (IOException e) {
            nack(src, fid);
        } finally {
            close(raf);
        }
    }

    private void nack(String dst, String fid) {
        Map<String, Object> p = n.packet(dst, "fnack");
        p.put("fid", fid);
        n.forward(p);
    }

    // ============================================================= получатель
    /** Сообщение с файлом: заводим докачку. Возвращает описание файла для истории. */
    Map<String, Object> incoming(String src, String mid, String chat, Map<String, Object> meta) {
        if (meta == null) return null;
        String fid = Json.str(meta, "fid");
        if (!Protocol.validId(fid)) return null;
        long size = Json.num(meta, "size", -1);
        long cs = Json.num(meta, "cs", Config.CHUNK);
        String sha = Json.str(meta, "sha");
        String name = Store.safeName(Json.str(meta, "name"));
        String mime = Protocol.clean(meta.get("mime"), 100);
        Map<String, Object> desc = Json.obj("fid", fid, "name", name, "size", size, "mime", mime);
        if (ins.containsKey(fid) || outs.containsKey(fid)) return desc;
        In t = new In();
        t.fid = fid;
        t.src = src;
        t.mid = mid;
        t.chat = chat;
        t.name = name;
        t.mime = mime;
        t.size = size;
        t.sha = sha;
        t.cs = (int) Math.max(1024, Math.min(48 * 1024, cs));
        t.started = Node.now();
        if (size < 0 || size > Config.MAX_FILE || sha == null || sha.length() != 64) {
            t.failed = true;
        } else {
            t.total = (int) ((size + t.cs - 1) / t.cs);
            t.path = partFile(t).getAbsolutePath();
        }
        ins.put(fid, t);
        if (!t.failed && t.total == 0) verify(t);          // пустой файл
        n.markDirty();
        return desc;
    }

    private File partFile(In t) {
        return new File(n.store.filesDir(), t.fid + ".part");
    }

    boolean isComplete(String fid) {
        In t = ins.get(fid);
        return outs.containsKey(fid) || t != null && t.done;
    }

    void tick(long now) {
        for (In t : ins.values()) {
            if (t.done || t.failed || t.verifying) continue;
            if (t.have.cardinality() >= t.total) {
                verify(t);
                continue;
            }
            pull(t, now);
        }
    }

    /** Запросить недостающие части (окно: 8, в энергосбережении 3). */
    private void pull(In t, long now) {
        if (!n.reachable(t.src)) return;
        Iterator<Map.Entry<Integer, Long>> it = t.pend.entrySet().iterator();
        while (it.hasNext()) if (now - it.next().getValue() > Config.CHUNK_TIMEOUT_MS) it.remove();
        int window = n.eco ? 3 : Config.WINDOW;
        List<Object> req = new ArrayList<Object>();
        for (int i = t.have.nextClearBit(0); i < t.total && t.pend.size() + req.size() < window; i = t.have.nextClearBit(i + 1)) {
            if (!t.pend.containsKey(i)) req.add((long) i);
        }
        if (req.isEmpty()) return;
        Map<String, Object> p = n.packet(t.src, "fget");
        p.put("fid", t.fid);
        p.put("idx", req);
        if (n.forward(p)) for (Object i : req) t.pend.put((int) (long) (Long) i, now);
    }

    void onChunk(String src, Map<String, Object> p) {
        In t = ins.get(Json.str(p, "fid"));
        if (t == null || t.done || t.failed || t.verifying || !src.equals(t.src)) return;
        long il = Json.num(p, "i", -1);
        if (il < 0 || il >= t.total) return;
        int i = (int) il;
        t.pend.remove(i);
        if (t.have.get(i)) return;
        byte[] b;
        try {
            b = Base64.getDecoder().decode(Json.str(p, "d"));
        } catch (RuntimeException e) {
            return;
        }
        long off = (long) i * t.cs;
        if (b.length != Math.min(t.cs, t.size - off)) return;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(t.path, "rw");
            raf.seek(off);
            raf.write(b);
        } catch (IOException e) {
            return;
        } finally {
            close(raf);
        }
        t.have.set(i);
        n.markDirty();
        n.changed();
        if (t.have.cardinality() >= t.total) verify(t);
        else pull(t, Node.now());
    }

    void onNack(String src, Map<String, Object> p) {
        In t = ins.get(Json.str(p, "fid"));
        if (t != null && src.equals(t.src) && !t.done) {
            t.failed = true;
            n.markDirty();
            n.changed();
        }
    }

    void retry(String fid) {
        In t = fid == null ? null : ins.get(fid);
        if (t != null && t.failed && t.total > 0 || t != null && t.failed && t.size == 0) {
            t.failed = false;
            t.pend.clear();
            n.markDirty();
        }
    }

    /** Проверка SHA-256 - в отдельном потоке, чтобы не держать ядро. */
    private void verify(final In t) {
        t.verifying = true;
        Node.thread("verify", new Runnable() {
            @Override
            public void run() {
                File part = partFile(t);
                boolean ok;
                try {
                    if (!part.exists()) new RandomAccessFile(part, "rw").close();
                    ok = part.length() == t.size && Store.sha256(part).equals(t.sha);
                } catch (IOException e) {
                    ok = false;
                }
                synchronized (n) {
                    finish(t, ok);
                }
            }
        });
    }

    private void finish(In t, boolean ok) {
        t.verifying = false;
        File part = partFile(t);
        if (ok) {
            File dst = new File(n.store.filesDir(), t.fid + ext(t.name));   // на диске - только ASCII
            if (!part.renameTo(dst)) {
                t.have.clear();
                return;
            }
            t.path = dst.getAbsolutePath();
            t.done = true;
            t.finished = Node.now();
            n.msgr.fileComplete(t.mid, t.src);
        } else {                                              // повреждён - качаем заново
            t.have.clear();
            t.pend.clear();
            part.delete();
        }
        n.markDirty();
        n.changed();
    }

    // ========================================================== для интерфейса
    File pathFor(String fid) {
        Out o = outs.get(fid);
        if (o != null) return new File(o.path);
        In t = ins.get(fid);
        return t != null && t.done ? new File(t.path) : null;
    }

    /** Расширение имени файла (".jpg"), только латиница и цифры. */
    static String ext(String name) {
        int d = name == null ? -1 : name.lastIndexOf('.');
        if (d < 0) return "";
        String e = name.substring(d + 1).toLowerCase(java.util.Locale.ROOT);
        return e.matches("[a-z0-9]{1,8}") ? "." + e : "";
    }

    String nameFor(String fid) {
        Out o = outs.get(fid);
        if (o != null) return o.name;
        In t = ins.get(fid);
        return t != null ? t.name : null;
    }

    String mimeFor(String fid) {
        Out o = outs.get(fid);
        if (o != null) return o.mime;
        In t = ins.get(fid);
        return t != null ? t.mime : null;
    }

    int activeCount() {
        int c = 0;
        for (In t : ins.values()) if (!t.done && !t.failed) c++;
        return c;
    }

    Map<String, Object> uiJson(String fid, Map<String, Object> desc) {
        Map<String, Object> o = new LinkedHashMap<String, Object>(desc);
        if (Json.bool(desc, "deleted", false)) {
            o.put("state", "deleted");
            o.put("got", 0L);
            o.put("img", false);
            return o;
        }
        o.remove("sha");
        o.remove("cs");
        String mime = Json.str(desc, "mime");
        o.put("img", mime != null && mime.startsWith("image/"));
        if (outs.containsKey(fid)) {
            o.put("state", "done");
            o.put("got", desc.get("size"));
            return o;
        }
        In t = ins.get(fid);
        if (t == null) {
            o.put("state", "failed");
            return o;
        }
        long got = Math.min(t.size, (long) t.have.cardinality() * t.cs);
        o.put("got", t.done ? t.size : got);
        String st = t.done ? "done" : t.failed ? "failed" : t.verifying ? "verify" : n.reachable(t.src) ? "loading" : "wait";
        o.put("state", st);
        return o;
    }

    // ======================================================= управление данными
    List<Object> dbFiles() {
        List<Object> out = new ArrayList<Object>();
        for (Out o : outs.values()) {
            File f = new File(o.path);
            out.add(Json.obj("fid", o.fid, "name", o.name, "size", o.size, "mime", o.mime, "dir", "out",
                    "state", f.isFile() ? "done" : "missing", "disk", owned(f) && f.isFile() ? f.length() : 0L));
        }
        for (In t : ins.values()) {
            File f = t.done ? new File(t.path) : partFile(t);
            out.add(Json.obj("fid", t.fid, "name", t.name, "size", t.size, "mime", t.mime, "dir", "in",
                    "from", n.name(t.src), "state", t.done ? "done" : t.failed ? "failed" : "loading",
                    "disk", f.isFile() ? f.length() : 0L));
        }
        return out;
    }

    /** Файл внутри каталога приложения? Чужие файлы (вне его) никогда не удаляем. */
    private boolean owned(File f) {
        try {
            String root = n.store.dir().getCanonicalPath() + File.separator;
            return f.getCanonicalPath().startsWith(root);
        } catch (IOException e) {
            return false;
        }
    }

    /** Удалить файл с телефона: и сам файл, и запись о передаче. */
    boolean delete(String fid) {
        if (fid == null) return false;
        boolean any = false;
        Out o = outs.remove(fid);
        if (o != null) {
            File f = new File(o.path);
            if (owned(f)) f.delete();
            any = true;
        }
        In t = ins.remove(fid);
        if (t != null) {
            if (t.path != null) new File(t.path).delete();
            partFile(t).delete();
            any = true;
        }
        n.msgr.markFileDeleted(fid);
        n.markDirty();
        n.changed();
        return any;
    }

    /** Удалить файлы: только полученные (incomingOnly) или все. */
    void clear(boolean incomingOnly) {
        for (String fid : new ArrayList<String>(ins.keySet())) delete(fid);
        if (!incomingOnly) for (String fid : new ArrayList<String>(outs.keySet())) delete(fid);
    }

    // ============================================================== сохранение
    void save() {
        List<Object> o = new ArrayList<Object>();
        for (Out x : outs.values()) {
            o.add(Json.obj("fid", x.fid, "path", x.path, "name", x.name, "mime", x.mime, "size", x.size, "sha", x.sha));
        }
        List<Object> in = new ArrayList<Object>();
        for (In t : ins.values()) {
            in.add(Json.obj("fid", t.fid, "src", t.src, "mid", t.mid, "chat", t.chat, "name", t.name, "mime", t.mime,
                    "sha", t.sha, "path", t.path, "size", t.size, "cs", (long) t.cs, "total", (long) t.total,
                    "have", Base64.getEncoder().encodeToString(t.have.toByteArray()),
                    "done", t.done, "failed", t.failed, "started", t.started, "finished", t.finished));
        }
        n.store.save("files.json", Json.obj("outs", o, "ins", in));
    }

    @SuppressWarnings("unchecked")
    void load() {
        Map<String, Object> d = n.store.load("files.json");
        if (d == null) return;
        for (Object x : Json.list(d, "outs")) {
            if (!(x instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) x;
            Out o = new Out();
            o.fid = Json.str(m, "fid");
            o.path = Json.str(m, "path");
            o.name = Json.str(m, "name");
            o.mime = Json.str(m, "mime");
            o.sha = Json.str(m, "sha");
            o.size = Json.num(m, "size", 0);
            if (o.fid != null && o.path != null) outs.put(o.fid, o);
        }
        for (Object x : Json.list(d, "ins")) {
            if (!(x instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) x;
            In t = new In();
            t.fid = Json.str(m, "fid");
            t.src = Json.str(m, "src");
            t.mid = Json.str(m, "mid");
            t.chat = Json.str(m, "chat");
            t.name = Json.str(m, "name");
            t.mime = Json.str(m, "mime");
            t.sha = Json.str(m, "sha");
            t.path = Json.str(m, "path");
            t.size = Json.num(m, "size", 0);
            t.cs = (int) Json.num(m, "cs", Config.CHUNK);
            t.total = (int) Json.num(m, "total", 0);
            t.done = Json.bool(m, "done", false);
            t.failed = Json.bool(m, "failed", false);
            t.started = Json.num(m, "started", 0);
            t.finished = Json.num(m, "finished", 0);
            try {
                t.have = BitSet.valueOf(Base64.getDecoder().decode(Json.str(m, "have")));
            } catch (RuntimeException e) {
                t.have = new BitSet();
            }
            if (t.fid != null && t.src != null && t.cs > 0) ins.put(t.fid, t);
        }
    }

    private static void close(RandomAccessFile raf) {
        if (raf == null) return;
        try {
            raf.close();
        } catch (IOException ignored) {
            // уже закрыт
        }
    }
}
