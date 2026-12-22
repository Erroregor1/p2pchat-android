package com.p2pchat.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Чаты: личные (id чата = id собеседника) и групповые (id = "g:..."),
 * история сообщений и очередь отправки (store-and-forward).
 *
 * Статусы исходящего сообщения:
 *   queue - «В очереди»: до адресата сейчас нет маршрута, отправим, когда появится;
 *   sent  - «Отправлено»: передано в сеть, подтверждения ещё нет;
 *   dlv   - «Доставлено»: адресат (в группе - все участники) прислал ack.
 * Неподтверждённое сообщение отправляется повторно раз в 20 с; получатель
 * отбрасывает дубликаты по mid.
 */
final class Messenger {
    static final class Chat {
        String id, name = "", owner;
        boolean group;
        List<String> members = new ArrayList<String>();     // группа: все участники, включая нас
        int unread;
        long last;
        final List<Map<String, Object>> msgs = new ArrayList<Map<String, Object>>();
    }

    private final Node n;
    private final Map<String, Chat> chats = new LinkedHashMap<String, Chat>();
    private final Map<String, String> midChat = new HashMap<String, String>();
    /** Очередь отправки: {mid, dst, chat, sent, last}. */
    private final List<Map<String, Object>> outbox = new ArrayList<Map<String, Object>>();
    /** Удалённые пользователем сообщения: повторная отправка от собеседника их не вернёт. */
    private final Set<String> deleted = new java.util.LinkedHashSet<String>();

    Messenger(Node n) {
        this.n = n;
    }

    // ================================================================ отправка
    Chat ensureDm(String id) {
        Chat c = chats.get(id);
        if (c == null) {
            c = new Chat();
            c.id = id;
            c.last = Node.now();
            chats.put(id, c);
            n.markDirty();
        }
        return c;
    }

    String createGroup(String name, List<String> ids) {
        Chat c = new Chat();
        c.id = "g:" + Protocol.newId();
        c.group = true;
        c.name = name;
        c.owner = n.myId;
        c.members.add(n.myId);
        for (String id : ids) if (!c.members.contains(id)) c.members.add(id);
        c.last = Node.now();
        chats.put(c.id, c);
        // системное сообщение - так участники узнают о группе
        newOut(c, n.name(n.myId) + " создал(а) группу «" + name + "»", null, true);
        return c.id;
    }

    String sendText(String chatId, String text) {
        if (chatId == null || text.isEmpty()) return null;
        Chat c = chatId.startsWith("g:") ? chats.get(chatId) : Protocol.validId(chatId) && !chatId.equals(n.myId) ? ensureDm(chatId) : null;
        if (c == null) return null;
        return (String) newOut(c, text, null, false).get("mid");
    }

    String sendFile(String chatId, String fid) {
        Chat c = chatId == null ? null : chatId.startsWith("g:") ? chats.get(chatId) : ensureDm(chatId);
        if (c == null) return null;
        return (String) newOut(c, "", n.files.metaFor(fid), false).get("mid");
    }

    /** Новое исходящее: в историю и в очередь отправки каждому получателю. */
    private Map<String, Object> newOut(Chat c, String text, Map<String, Object> file, boolean sys) {
        String mid = Protocol.newId();
        long now = Node.now();
        Map<String, Object> m = Json.obj("mid", mid, "from", n.myId, "text", text, "ts", now, "out", true, "st", "queue");
        if (c.group) m.put("acked", new ArrayList<Object>());
        if (file != null) m.put("file", file);
        if (sys) m.put("sys", true);
        add(c, m);
        for (String dst : recipients(c)) outbox.add(Json.obj("mid", mid, "dst", dst, "chat", c.id, "sent", false, "last", 0L));
        n.markDirty();
        n.changed();
        flush(now);
        return m;
    }

    private List<String> recipients(Chat c) {
        List<String> r = new ArrayList<String>();
        if (!c.group) {
            r.add(c.id);
        } else {
            for (String id : c.members) if (!id.equals(n.myId)) r.add(id);
        }
        return r;
    }

    private void add(Chat c, Map<String, Object> m) {
        c.msgs.add(m);
        c.last = Node.now();
        midChat.put((String) m.get("mid"), c.id);
        while (c.msgs.size() > Config.HISTORY) midChat.remove(c.msgs.remove(0).get("mid"));
    }

    private Map<String, Object> find(String mid) {
        Chat c = chats.get(midChat.get(mid));
        if (c == null) return null;
        for (int i = c.msgs.size() - 1; i >= 0; i--) {
            if (mid.equals(c.msgs.get(i).get("mid"))) return c.msgs.get(i);
        }
        return null;
    }

    private Map<String, Object> packetFor(Chat c, Map<String, Object> m, String dst) {
        Map<String, Object> p = n.packet(dst, "msg");
        p.put("mid", m.get("mid"));
        p.put("ts", m.get("ts"));
        p.put("text", m.get("text"));
        p.put("chat", c.group ? c.id : "dm");
        if (Json.bool(m, "sys", false)) p.put("sys", true);
        if (m.get("file") != null) p.put("file", m.get("file"));
        if (c.group) {
            List<Object> mem = new ArrayList<Object>();
            for (String id : c.members) mem.add(Json.obj("id", id, "fio", n.name(id)));
            p.put("g", Json.obj("name", c.name, "owner", c.owner, "mem", mem));
        }
        return p;
    }

    /** Отправить всё, до чего сейчас есть маршрут; неподтверждённое - повторить. */
    void flush(long now) {
        Iterator<Map<String, Object>> it = outbox.iterator();
        while (it.hasNext()) {
            Map<String, Object> e = it.next();
            String mid = Json.str(e, "mid"), dst = Json.str(e, "dst");
            Chat c = chats.get(Json.str(e, "chat"));
            Map<String, Object> m = mid == null ? null : find(mid);
            if (c == null || m == null) {
                it.remove();
                continue;
            }
            if (!n.reachable(dst)) continue;
            boolean sent = Json.bool(e, "sent", false);
            if (sent && now - Json.num(e, "last", 0) < Config.RESEND_MS) continue;
            if (n.forward(packetFor(c, m, dst))) {
                e.put("sent", true);
                e.put("last", now);
                if ("queue".equals(m.get("st"))) {
                    m.put("st", "sent");
                    n.changed();
                    n.markDirty();
                }
            }
        }
    }

    void tick(long now) {
        flush(now);
    }

    // ================================================================== приём
    void onMsg(String src, Map<String, Object> p) {
        String mid = Json.str(p, "mid");
        if (!Protocol.validId(mid)) return;
        if (deleted.contains(mid)) {            // удалено у нас - только подтверждаем
            sendAck(src, mid);
            return;
        }
        String chatField = Json.str(p, "chat");
        Chat c;
        if (chatField == null || "dm".equals(chatField)) {
            c = ensureDm(src);
        } else if (chatField.startsWith("g:") && Protocol.validId(chatField)) {
            c = chats.get(chatField);
            if (c == null) {
                c = new Chat();
                c.id = chatField;
                c.group = true;
                chats.put(c.id, c);
            }
            Map<String, Object> g = Json.map(p, "g");
            if (g != null) {
                String nm = Protocol.clean(g.get("name"), Config.MAX_FIELD);
                if (!nm.isEmpty()) c.name = nm;
                String owner = Json.str(g, "owner");
                if (Protocol.validId(owner)) c.owner = owner;
                List<String> mem = new ArrayList<String>();
                for (Object o : Json.list(g, "mem")) {
                    if (!(o instanceof Map) || mem.size() >= 64) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> e = (Map<String, Object>) o;
                    String id = Json.str(e, "id");
                    if (!Protocol.validId(id) || mem.contains(id)) continue;
                    mem.add(id);
                    n.learnName(id, Json.str(e, "fio"));
                }
                if (!mem.contains(src)) mem.add(src);
                if (!mem.contains(n.myId)) mem.add(n.myId);
                c.members = mem;
            }
        } else {
            return;
        }
        Map<String, Object> m = find(mid);
        if (m == null) {
            m = Json.obj("mid", mid, "from", src, "text", Protocol.clean(p.get("text"), Config.MAX_TEXT),
                    "ts", Json.num(p, "ts", Node.now()), "out", false);
            boolean sys = Json.bool(p, "sys", false);
            if (sys) m.put("sys", true);
            Map<String, Object> file = n.files.incoming(src, mid, c.id, Json.map(p, "file"));
            if (file != null) m.put("file", file);
            add(c, m);
            if (!(n.uiVisible && c.id.equals(n.openChat)) && !sys) c.unread++;
            if (!sys) {
                String title = c.group ? c.name : n.name(src);
                String body = file != null ? "📎 " + Json.str(file, "name") : Json.str(m, "text");
                if (c.group) body = n.name(src) + ": " + body;
                n.pf.onIncoming(c.id, title, body);
            }
            n.markDirty();
            n.changed();
        }
        // файл подтверждаем только после полной докачки
        Map<String, Object> file = Json.map(m, "file");
        if (file != null && !Json.bool(file, "deleted", false) && !n.files.isComplete(Json.str(file, "fid"))) return;
        sendAck(src, mid);
    }

    private void sendAck(String dst, String mid) {
        Map<String, Object> a = n.packet(dst, "ack");
        a.put("mid", mid);
        n.sendOrQueue(a);
    }

    /** Файл докачан и проверен - подтверждаем сообщение отправителю. */
    void fileComplete(String mid, String src) {
        sendAck(src, mid);
        n.changed();
    }

    void onAck(String src, Map<String, Object> p) {
        String mid = Json.str(p, "mid");
        if (mid == null) return;
        Map<String, Object> m = find(mid);
        Chat c = chats.get(midChat.get(mid));
        if (m == null || c == null || !Json.bool(m, "out", false)) return;
        Iterator<Map<String, Object>> it = outbox.iterator();
        while (it.hasNext()) {
            Map<String, Object> e = it.next();
            if (mid.equals(e.get("mid")) && src.equals(e.get("dst"))) it.remove();
        }
        if (c.group) {
            List<Object> acked = Json.list(m, "acked");
            if (!acked.contains(src)) acked.add(src);
            m.put("acked", acked);
            if (acked.size() >= recipients(c).size()) m.put("st", "dlv");
            else if ("queue".equals(m.get("st"))) m.put("st", "sent");
        } else {
            m.put("st", "dlv");
        }
        n.markDirty();
        n.changed();
    }

    void markRead(String chatId) {
        Chat c = chats.get(chatId);
        if (c != null && c.unread > 0) {
            c.unread = 0;
            n.markDirty();
        }
    }

    int unreadTotal() {
        int s = 0;
        for (Chat c : chats.values()) s += c.unread;
        return s;
    }

    // =========================================================== для интерфейса
    private String title(Chat c) {
        return c.group ? (c.name.isEmpty() ? "Группа" : c.name) : n.name(c.id);
    }

    List<Object> summaries() {
        List<Chat> list = new ArrayList<Chat>(chats.values());
        Collections.sort(list, new Comparator<Chat>() {
            @Override
            public int compare(Chat a, Chat b) {
                return Long.compare(b.last, a.last);
            }
        });
        List<Object> out = new ArrayList<Object>();
        long now = Node.now();
        for (Chat c : list) {
            Map<String, Object> s = Json.obj("id", c.id, "group", c.group, "name", title(c), "unread", (long) c.unread,
                    "members", (long) c.members.size(), "last", null);
            if (!c.msgs.isEmpty()) {
                Map<String, Object> m = c.msgs.get(c.msgs.size() - 1);
                Map<String, Object> file = Json.map(m, "file");
                String text = file != null ? "📎 " + Json.str(file, "name") : Json.str(m, "text");
                boolean out1 = Json.bool(m, "out", false);
                s.put("last", Json.obj("text", text, "ts", m.get("ts"), "out", out1, "st", m.get("st"),
                        "from", c.group && !out1 && !Json.bool(m, "sys", false) ? n.name(Json.str(m, "from")) : null));
            }
            if (!c.group) {
                Map<String, Object> pj = n.personJson(c.id, now);
                s.put("online", pj.get("online"));
                s.put("q", pj.get("q"));
                s.put("rtt", pj.get("rtt"));
                s.put("hops", pj.get("hops"));
                s.put("pos", pj.get("pos"));
                s.put("ava", pj.get("ava"));
            } else {
                int on = 0;
                for (String id : c.members) if (!id.equals(n.myId) && n.reachable(id)) on++;
                s.put("online", on > 0);
                s.put("onlineCount", (long) on);
                s.put("q", on > 0 ? 3L : 0L);
            }
            out.add(s);
        }
        return out;
    }

    Map<String, Object> chatJson(String chatId) {
        Chat c = chatId == null ? null : chats.get(chatId);
        if (c == null) {
            if (chatId == null || chatId.startsWith("g:") || !Protocol.validId(chatId)) return Json.obj("id", chatId, "missing", true);
            c = new Chat();                      // ещё не писали - пустой личный чат
            c.id = chatId;
        }
        long now = Node.now();
        Map<String, Object> o = Json.obj("id", c.id, "group", c.group, "name", title(c));
        if (c.group) {
            List<Object> mem = new ArrayList<Object>();
            for (String id : c.members) {
                Map<String, Object> pj = id.equals(n.myId) ? Json.obj("id", id, "fio", n.name(id), "online", true, "q", 3L, "me", true, "ava", Json.str(n.profile, "ava")) : n.personJson(id, now);
                mem.add(pj);
            }
            o.put("members", mem);
        } else {
            o.put("person", n.personJson(c.id, now));
        }
        List<Object> msgs = new ArrayList<Object>();
        int from = Math.max(0, c.msgs.size() - 200);
        for (int i = from; i < c.msgs.size(); i++) {
            Map<String, Object> m = new LinkedHashMap<String, Object>(c.msgs.get(i));
            m.put("name", n.name(Json.str(m, "from")));
            Map<String, Object> file = Json.map(m, "file");
            if (file != null) m.put("file", n.files.uiJson(Json.str(file, "fid"), file));
            if (c.group && Json.bool(m, "out", false)) {
                m.put("acks", (long) Json.list(m, "acked").size());
                m.put("of", (long) recipients(c).size());
            }
            m.remove("acked");
            msgs.add(m);
        }
        o.put("msgs", msgs);
        return o;
    }

    // ======================================================= управление данными
    List<Object> dbChats() {
        List<Object> out = new ArrayList<Object>();
        for (Chat c : chats.values()) {
            int files = 0;
            for (Map<String, Object> m : c.msgs) if (m.get("file") != null) files++;
            out.add(Json.obj("id", c.id, "name", title(c), "group", c.group, "count", (long) c.msgs.size(),
                    "files", (long) files, "unread", (long) c.unread, "last", c.last, "members", (long) c.members.size()));
        }
        return out;
    }

    List<Object> dbOutbox() {
        List<Object> out = new ArrayList<Object>();
        for (Map<String, Object> e : outbox) {
            String mid = Json.str(e, "mid");
            Map<String, Object> m = mid == null ? null : find(mid);
            Chat c = chats.get(Json.str(e, "chat"));
            if (m == null || c == null) continue;
            Map<String, Object> file = Json.map(m, "file");
            String text = file != null ? "📎 " + Json.str(file, "name") : Json.str(m, "text");
            out.add(Json.obj("mid", mid, "dst", n.name(Json.str(e, "dst")), "chat", title(c), "chatId", c.id,
                    "text", text, "sent", Json.bool(e, "sent", false), "ts", m.get("ts")));
        }
        return out;
    }

    int messageCount() {
        int s = 0;
        for (Chat c : chats.values()) s += c.msgs.size();
        return s;
    }

    int outboxSize() {
        return outbox.size();
    }

    private void forget(String mid) {
        midChat.remove(mid);
        deleted.add(mid);
        while (deleted.size() > 5000) {
            java.util.Iterator<String> it = deleted.iterator();
            it.next();
            it.remove();
        }
        Iterator<Map<String, Object>> it = outbox.iterator();
        while (it.hasNext()) if (mid.equals(it.next().get("mid"))) it.remove();
    }

    /** Очистить историю чата (remove - удалить и сам чат). Возвращает fid файлов удалённых сообщений. */
    List<String> clearChat(String chatId, boolean remove) {
        List<String> fids = new ArrayList<String>();
        Chat c = chatId == null ? null : chats.get(chatId);
        if (c == null) return fids;
        for (Map<String, Object> m : c.msgs) {
            forget(Json.str(m, "mid"));
            String fid = Json.str(Json.map(m, "file"), "fid");
            if (fid != null) fids.add(fid);
        }
        c.msgs.clear();
        c.unread = 0;
        if (remove) chats.remove(chatId);
        n.markDirty();
        n.changed();
        return fids;
    }

    /** Удалить одно сообщение у себя. Возвращает fid его файла или null. */
    String deleteMessage(String mid) {
        Chat c = mid == null ? null : chats.get(midChat.get(mid));
        if (c == null) return null;
        String fid = null;
        Iterator<Map<String, Object>> it = c.msgs.iterator();
        while (it.hasNext()) {
            Map<String, Object> m = it.next();
            if (mid.equals(m.get("mid"))) {
                fid = Json.str(Json.map(m, "file"), "fid");
                it.remove();
            }
        }
        forget(mid);
        n.markDirty();
        n.changed();
        return fid;
    }

    /** Отменить отправку (сообщение остаётся в истории со статусом «отменено»). */
    boolean cancelSend(String mid) {
        boolean any = false;
        Iterator<Map<String, Object>> it = outbox.iterator();
        while (it.hasNext()) {
            if (mid != null && mid.equals(it.next().get("mid"))) {
                it.remove();
                any = true;
            }
        }
        Map<String, Object> m = mid == null ? null : find(mid);
        if (any && m != null && !"dlv".equals(m.get("st"))) m.put("st", "cancel");
        n.markDirty();
        n.changed();
        return any;
    }

    void cancelAll() {
        for (Map<String, Object> e : new ArrayList<Map<String, Object>>(outbox)) cancelSend(Json.str(e, "mid"));
        outbox.clear();
    }

    boolean renameGroup(String chatId, String name) {
        Chat c = chatId == null ? null : chats.get(chatId);
        if (c == null || !c.group || name.isEmpty()) return false;
        c.name = name;
        n.markDirty();
        n.changed();
        return true;
    }

    /** Файл удалён с телефона - отметить в сообщениях. */
    void markFileDeleted(String fid) {
        for (Chat c : chats.values()) {
            for (Map<String, Object> m : c.msgs) {
                Map<String, Object> f = Json.map(m, "file");
                if (f != null && fid.equals(f.get("fid"))) f.put("deleted", true);
            }
        }
    }

    void clearAll() {
        chats.clear();
        midChat.clear();
        outbox.clear();
        deleted.clear();
        n.markDirty();
        n.changed();
    }

    // ============================================================== сохранение
    void save() {
        List<Object> cs = new ArrayList<Object>();
        for (Chat c : chats.values()) {
            cs.add(Json.obj("id", c.id, "group", c.group, "name", c.name, "owner", c.owner,
                    "members", new ArrayList<Object>(c.members), "unread", (long) c.unread, "last", c.last,
                    "msgs", new ArrayList<Object>(c.msgs)));
        }
        n.store.save("chats.json", Json.obj("chats", cs, "outbox", new ArrayList<Object>(outbox),
                "deleted", new ArrayList<Object>(deleted)));
    }

    @SuppressWarnings("unchecked")
    void load() {
        Map<String, Object> d = n.store.load("chats.json");
        if (d == null) return;
        Set<String> ids = new HashSet<String>();
        for (Object o : Json.list(d, "chats")) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            String id = Json.str(m, "id");
            if (!Protocol.validId(id)) continue;
            Chat c = new Chat();
            c.id = id;
            c.group = Json.bool(m, "group", false);
            c.name = Json.str(m, "name") == null ? "" : Json.str(m, "name");
            c.owner = Json.str(m, "owner");
            for (Object x : Json.list(m, "members")) if (x instanceof String) c.members.add((String) x);
            c.unread = (int) Json.num(m, "unread", 0);
            c.last = Json.num(m, "last", 0);
            for (Object x : Json.list(m, "msgs")) {
                if (x instanceof Map && Json.str((Map<String, Object>) x, "mid") != null) {
                    c.msgs.add((Map<String, Object>) x);
                    midChat.put(Json.str((Map<String, Object>) x, "mid"), id);
                }
            }
            chats.put(id, c);
            ids.add(id);
        }
        for (Object o : Json.list(d, "deleted")) if (o instanceof String) deleted.add((String) o);
        for (Object o : Json.list(d, "outbox")) {
            if (o instanceof Map && ids.contains(Json.str((Map<String, Object>) o, "chat"))) {
                Map<String, Object> e = (Map<String, Object>) o;
                e.put("sent", false);            // после перезапуска - отправить заново
                outbox.add(e);
            }
        }
    }
}
