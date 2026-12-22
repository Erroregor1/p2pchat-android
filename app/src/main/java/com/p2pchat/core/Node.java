package com.p2pchat.core;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Узел сети - ядро приложения (чистая Java, без Android: работает и на JVM для тестов).
 *
 * Сетевой модуль: держит TCP-каналы до соседей (каждый узел - и сервер, и клиент),
 * находит соседей через UDP broadcast, следит за разрывами и переподключается.
 *
 * Модуль прикладного шлюзирования: каждый узел раз в 10 с (в режиме
 * энергосбережения - 30 с) рассылает по сети пакет присутствия (pres). Соседи
 * пересылают его дальше, уменьшая TTL. По тому, через какого соседа и с каким
 * TTL пакет пришёл, узел строит таблицу маршрутов: до кого сколько хопов и
 * через кого слать. Пакет "кому-то другому" узел пересылает следующему узлу
 * цепочки (ttl - 1); если маршрута сейчас нет - кладёт в очередь
 * (store-and-forward) и отправит, когда маршрут появится.
 *
 * Потоки: чтение каналов, поиск, приём подключений и таймер вызывают
 * synchronized-методы, поэтому состояние меняется строго по очереди.
 */
public final class Node implements Link.Handler, Discovery.Listener {

    /** Маршрут до узла сети. */
    public static final class Route {
        public final String id;
        public String via;                  // сосед, через которого слать
        public int hops;                    // 1 - прямой сосед
        public long seq, lastSeen, ivMs = Config.PRESENCE_MS;
        public boolean relay = true, eco;
        public int bat = -1;
        public List<Object> nb = new ArrayList<Object>();
        public final Quality q = new Quality();     // сквозной пинг
        public long lastPing;

        Route(String id) {
            this.id = id;
        }
    }

    final Platform pf;
    final Store store;
    final int tcpPort, udpPort;
    private final boolean useDiscovery;
    public final String myId;
    Map<String, Object> profile;

    final List<Link> links = new ArrayList<Link>();
    final Map<String, Link> linkById = new HashMap<String, Link>();
    final Map<String, Route> routes = new HashMap<String, Route>();
    final Map<String, Map<String, Object>> people = new LinkedHashMap<String, Map<String, Object>>();
    private final Map<String, Long> firstSeen = new HashMap<String, Long>();
    private final Set<String> connecting = new HashSet<String>();
    private final List<Map<String, Object>> relayQ = new ArrayList<Map<String, Object>>();
    private final Set<String> manual = new LinkedHashSet<String>();

    final Messenger msgr;
    final Transfers files;
    final Avatars avatars;
    /** Удалённые аккаунты: их профиль не возвращаем в справочник. */
    private final Set<String> gone = new LinkedHashSet<String>();

    // энергосбережение
    String ecoMode = "auto";            // auto | on | off
    volatile boolean eco;
    int bat = -1;
    boolean charging, powerSave;
    long relayed;                       // пересланных чужих пакетов

    // интерфейс
    String openChat;
    boolean uiVisible;

    private long rev = 1;
    private boolean dirty;
    private long lastPresence, lastEcoCheck, lastSave, lastManual, presenceSeq, ipTime;
    private String cachedIp = "";
    private ServerSocket server;
    private Discovery discovery;
    private volatile boolean running;

    public Node(Platform pf, int tcpPort, int udpPort, boolean useDiscovery) {
        this.pf = pf;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
        this.useDiscovery = useDiscovery;
        this.store = new Store(pf.dataDir());

        Map<String, Object> st = store.load("settings.json");
        String id = Json.str(st, "id");
        myId = Protocol.validId(id) ? id : Protocol.newId();
        Map<String, Object> p = Json.map(st, "profile");
        profile = Json.obj("id", myId, "fio", "", "pos", "", "dept", "", "phone", "", "dev", pf.deviceName(), "upd", 0L);
        if (p != null) {
            for (String k : new String[]{"fio", "pos", "dept", "phone"}) {
                if (p.get(k) instanceof String) profile.put(k, p.get(k));
            }
            profile.put("upd", Json.num(p, "upd", 0));
            if (Avatars.validHash(p.get("ava"))) profile.put("ava", p.get("ava"));
        }
        String mode = Json.str(st, "eco");
        if ("on".equals(mode) || "off".equals(mode)) ecoMode = mode;
        for (Object o : Json.list(st, "manual")) if (o instanceof String) manual.add((String) o);

        avatars = new Avatars(this);
        Map<String, Object> ppl = store.load("people.json");
        for (Object o : Json.list(ppl, "gone")) if (o instanceof String) gone.add((String) o);
        for (Object o : Json.list(ppl, "list")) {
            Map<String, Object> prof = Protocol.cleanProfile(o);
            if (prof != null && !myId.equals(prof.get("id"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> raw = (Map<String, Object>) o;
                prof.put("seen", Json.num(raw, "seen", 0));
                people.put((String) prof.get("id"), prof);
            }
        }
        for (Map<String, Object> p2 : people.values()) avatars.onProfile((String) p2.get("id"), Json.str(p2, "ava"));
        msgr = new Messenger(this);
        files = new Transfers(this);
        msgr.load();
        files.load();
        if (st == null) saveAll();
    }

    // =================================================================== запуск
    public void start() throws IOException {
        running = true;
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(tcpPort), 32);
        s.setSoTimeout(500);
        server = s;
        thread("accept", new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        });
        if (useDiscovery) {
            discovery = new Discovery(myId, tcpPort, udpPort, this);
            discovery.start();
        }
        thread("tick", new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        tick();
                    } catch (RuntimeException e) {
                        e.printStackTrace();
                    }
                    sleep(500);
                }
            }
        });
    }

    public void stop() {
        running = false;
        if (discovery != null) discovery.stop();
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
            // уже закрыт
        }
        synchronized (this) {
            for (Link l : new ArrayList<Link>(links)) {
                l.send(Json.obj("type", "bye"));
                l.close();
            }
            saveAll();
        }
    }

    public boolean isRunning() {
        return running;
    }

    private void acceptLoop() {
        while (running) {
            Socket c;
            try {
                c = server.accept();
            } catch (SocketTimeoutException e) {
                continue;
            } catch (IOException e) {
                return;
            }
            attach(c, false);
        }
    }

    synchronized void attach(Socket s, boolean outgoing) {
        if (!running) {
            closeQuietly(s);
            return;
        }
        try {
            Link l = new Link(s, outgoing);
            links.add(l);
            l.start(this);
            l.send(Json.obj("type", "hello", "id", myId, "prof", profile, "port", tcpPort));
        } catch (IOException e) {
            closeQuietly(s);
        }
    }

    /** Открыть канал к узлу (в фоне). */
    void connect(final String ip, final int port) {
        final String key = ip + ":" + port;
        if (!connecting.add(key)) return;
        thread("connect", new Runnable() {
            @Override
            public void run() {
                Socket s = new Socket();
                try {
                    s.connect(new InetSocketAddress(ip, port), 4000);
                    attach(s, true);
                } catch (IOException e) {
                    closeQuietly(s);
                } finally {
                    synchronized (Node.this) {
                        connecting.remove(key);
                    }
                }
            }
        });
    }

    // ========================================================= Discovery.Listener
    @Override
    public synchronized void onFound(String id, String ip, int port) {
        if (!running || linkById.containsKey(id)) return;
        long now = now();
        Long fs = firstSeen.get(id);
        if (fs == null) firstSeen.put(id, now);
        // канал открывает узел с меньшим id; второй подключается сам, если первый молчит 20 с
        if (myId.compareTo(id) < 0 || fs != null && now - fs > 20000) connect(ip, port);
    }

    @Override
    public long scanIntervalMs() {
        return eco ? Config.SCAN_ECO_MS : Config.SCAN_MS;
    }

    // ============================================================ Link.Handler
    @Override
    public synchronized void onLinkMessage(Link l, Map<String, Object> m) {
        if (!running) return;
        l.lastRx = now();
        String type = Json.str(m, "type");
        if ("hello".equals(type)) {
            onHello(l, m);
            return;
        }
        if (l.peerId == null) return;
        if ("p".equals(type)) {
            onPacket(l, m);
        } else if ("lping".equals(type)) {
            l.send(Json.obj("type", "lpong", "n", m.get("n")));
        } else if ("lpong".equals(type)) {
            l.q.pong(Json.num(m, "n", -1), now());
        } else if ("dir".equals(type)) {
            for (Object o : Json.list(m, "list")) {
                Map<String, Object> prof = Protocol.cleanProfile(o);
                if (prof != null) mergePerson(prof);
            }
        } else if ("aget".equals(type)) {
            avatars.onGetLink(l, m);
        } else if ("ava".equals(type)) {
            avatars.onData(m);
        } else if ("bye".equals(type)) {
            l.close();
        }
    }

    private void onHello(Link l, Map<String, Object> m) {
        String id = Json.str(m, "id");
        if (!Protocol.validId(id) || id.equals(myId)) {
            l.close();
            return;
        }
        if (l.peerId != null) return;
        Link ex = linkById.get(id);
        if (ex != null && !ex.isClosed()) {
            // двойной канал (оба открыли одновременно): остаётся открытый узлом с меньшим id
            String initL = l.outgoing ? myId : id;
            String initEx = ex.outgoing ? myId : id;
            if (initL.compareTo(initEx) < 0) {
                ex.close();
            } else {
                l.close();
                return;
            }
        }
        l.peerId = id;
        long port = Json.num(m, "port", Config.TCP_PORT);
        l.peerPort = port > 0 && port < 65536 ? (int) port : Config.TCP_PORT;
        linkById.put(id, l);
        firstSeen.remove(id);
        Map<String, Object> prof = Protocol.cleanProfile(m.get("prof"));
        if (prof != null) mergePerson(prof);
        Route r = routes.get(id);
        if (r == null) {
            r = new Route(id);
            routes.put(id, r);
        }
        r.via = id;
        r.hops = 1;
        r.lastSeen = now();
        touchSeen(id);
        // синхронизация справочника сотрудников
        List<Object> dir = new ArrayList<Object>();
        if (!Json.str(profile, "fio").isEmpty()) dir.add(profile);
        for (Map<String, Object> p : people.values()) {
            if (dir.size() >= 1000) break;
            dir.add(p);
        }
        l.send(Json.obj("type", "dir", "list", dir));
        sendPresence(now());
        changed();
    }

    @Override
    public synchronized void onLinkClosed(Link l) {
        links.remove(l);
        if (l.peerId != null && linkById.get(l.peerId) == l) {
            linkById.remove(l.peerId);
            Iterator<Route> it = routes.values().iterator();
            while (it.hasNext()) {
                if (l.peerId.equals(it.next().via)) it.remove();     // маршруты через него пропали
            }
            changed();
        }
    }

    // ================================================ прикладное шлюзирование
    /** Заготовка пакета прикладного уровня. */
    Map<String, Object> packet(String dst, String kind) {
        return Json.obj("type", "p", "src", myId, "dst", dst, "ttl", (long) Config.TTL, "k", kind, "ts", now());
    }

    /** Отправить пакет следующему узлу цепочки. false - маршрута сейчас нет. */
    boolean forward(Map<String, Object> p) {
        Link nh = nextHop(Json.str(p, "dst"));
        return nh != null && nh.send(p);
    }

    /** Отправить, а если маршрута нет - положить в очередь до его появления. */
    void sendOrQueue(Map<String, Object> p) {
        if (forward(p)) return;
        Map<String, Object> copy = new LinkedHashMap<String, Object>(p);
        copy.put("_qt", now());
        relayQ.add(copy);
        while (relayQ.size() > Config.RELAY_QUEUE_MAX) relayQ.remove(0);
    }

    Link nextHop(String dst) {
        if (dst == null) return null;
        Link d = linkById.get(dst);
        if (d != null && !d.isClosed()) return d;
        Route r = routes.get(dst);
        if (r == null || !online(r, now())) return null;
        Link v = linkById.get(r.via);
        return v != null && !v.isClosed() ? v : null;
    }

    boolean reachable(String id) {
        return nextHop(id) != null;
    }

    boolean online(Route r, long now) {
        Link d = linkById.get(r.id);
        if (d != null && !d.isClosed()) return true;
        return r.lastSeen > 0 && now - r.lastSeen < 3 * r.ivMs + 5000;
    }

    /** Ретранслятором узел работает, только если не в режиме энергосбережения. */
    boolean relayOn() {
        return !eco;
    }

    private void onPacket(Link l, Map<String, Object> m) {
        String src = Json.str(m, "src"), dst = Json.str(m, "dst"), k = Json.str(m, "k");
        long ttl = Json.num(m, "ttl", 0);
        if (!Protocol.validId(src) || dst == null || k == null || ttl <= 0 || ttl > Config.TTL) return;
        if (src.equals(myId)) return;                          // собственный пакет вернулся по кольцу
        if ("*".equals(dst)) {
            if ("pres".equals(k)) onPresence(l, m, src, ttl);
            return;
        }
        if (dst.equals(myId)) {                                  // пакет нам - вскрываем
            deliver(src, k, m);
            return;
        }
        // пакет другому узлу - работаем ретранслятором
        if (!relayOn() || ttl <= 1) return;                      // TTL исчерпан - пакет уничтожается
        Map<String, Object> copy = new LinkedHashMap<String, Object>(m);
        copy.put("ttl", ttl - 1);
        relayed++;
        if (!forward(copy) && ("msg".equals(k) || "ack".equals(k))) {
            copy.put("_qt", now());                              // store-and-forward на ретрансляторе
            relayQ.add(copy);
            while (relayQ.size() > Config.RELAY_QUEUE_MAX) relayQ.remove(0);
        }
    }

    private void deliver(String src, String k, Map<String, Object> m) {
        if ("msg".equals(k)) {
            msgr.onMsg(src, m);
        } else if ("ack".equals(k)) {
            msgr.onAck(src, m);
        } else if ("ping".equals(k)) {
            Map<String, Object> p = packet(src, "pong");
            p.put("n", m.get("n"));
            forward(p);
        } else if ("pong".equals(k)) {
            Route r = routes.get(src);
            if (r != null) {
                r.q.pong(Json.num(m, "n", -1), now());
                changed();
            }
        } else if ("fget".equals(k)) {
            files.onGet(src, m);
        } else if ("fchunk".equals(k)) {
            files.onChunk(src, m);
        } else if ("aget".equals(k)) {
            avatars.onGetRouted(src, m);
        } else if ("ava".equals(k)) {
            avatars.onData(m);
        } else if ("fnack".equals(k)) {
            files.onNack(src, m);
        }
    }

    private void onPresence(Link l, Map<String, Object> m, String src, long ttl) {
        long seq = Json.num(m, "seq", 0);
        int hops = Config.TTL - (int) ttl + 1;
        long now = now();
        Route r = routes.get(src);
        if (r != null && seq <= r.seq) {
            if (seq == r.seq && hops < r.hops) {                 // та же рассылка, но короче путь
                r.hops = hops;
                r.via = l.peerId;
            }
            return;
        }
        if (Json.bool(m, "gone", false)) {                       // аккаунт удалён - забываем его
            routes.remove(src);
            people.remove(src);
            gone.add(src);
            avatars.onProfile(src, null);
            markDirty();
            if (relayOn() && ttl > 1) {
                Map<String, Object> copy = new LinkedHashMap<String, Object>(m);
                copy.put("ttl", ttl - 1);
                for (Link x : links) if (x != l && x.peerId != null && !src.equals(x.peerId)) x.send(copy);
            }
            changed();
            return;
        }
        if (r == null) {
            r = new Route(src);
            routes.put(src, r);
        }
        r.seq = seq;
        r.via = l.peerId;
        r.hops = hops;
        r.lastSeen = now;
        r.relay = Json.bool(m, "relay", true);
        r.eco = Json.bool(m, "eco", false);
        r.bat = (int) Json.num(m, "bat", -1);
        r.ivMs = Math.max(2000, Math.min(120000, Json.num(m, "iv", Config.PRESENCE_MS)));
        r.nb = Json.list(m, "nb");
        Map<String, Object> prof = Protocol.cleanProfile(m.get("prof"));
        if (prof != null) mergePerson(prof);
        touchSeen(src);
        if (relayOn() && ttl > 1) {                              // рассылаем дальше
            Map<String, Object> copy = new LinkedHashMap<String, Object>(m);
            copy.put("ttl", ttl - 1);
            for (Link x : links) {
                if (x != l && x.peerId != null && !src.equals(x.peerId)) x.send(copy);
            }
        }
        changed();
    }

    long presenceInterval() {
        return eco ? Config.PRESENCE_ECO_MS : Config.PRESENCE_MS;
    }

    private void sendPresence(long now) {
        presenceSeq = Math.max(now, presenceSeq + 1);
        lastPresence = now;
        List<Object> nb = new ArrayList<Object>();
        for (Link l : links) {
            if (l.peerId == null || l.isClosed()) continue;
            nb.add(Json.obj("id", l.peerId, "rtt", l.q.rtt(), "q", (long) l.q.level(), "loss", (long) l.q.lossPercent()));
        }
        Map<String, Object> p = packet("*", "pres");
        p.put("seq", presenceSeq);
        p.put("prof", profile);
        p.put("relay", relayOn());
        p.put("eco", eco);
        p.put("bat", (long) bat);
        p.put("iv", presenceInterval());
        p.put("nb", nb);
        for (Link l : links) if (l.peerId != null) l.send(p);
    }

    // ==================================================================== таймер
    synchronized void tick() {
        if (!running) return;
        long now = now();
        if (now - lastEcoCheck > 5000) updateEco(now);
        if (now - lastPresence >= presenceInterval()) sendPresence(now);

        long linkPing = eco ? Config.LINK_PING_ECO_MS : Config.LINK_PING_MS;
        for (Link l : new ArrayList<Link>(links)) {
            if (l.peerId == null) {
                if (now - l.opened > 8000) l.close();            // не представился
                continue;
            }
            if (now - l.lastRx > Config.LINK_TIMEOUT_MS) {       // сосед молчит - канал мёртв
                l.close();
                continue;
            }
            if (now - l.lastPing >= linkPing) {
                l.lastPing = now;
                l.send(Json.obj("type", "lping", "n", l.q.next(now)));
            }
            l.q.expire(now);
        }

        long ping = eco ? Config.PING_ECO_MS : Config.PING_MS;
        Iterator<Route> it = routes.values().iterator();
        while (it.hasNext()) {
            Route r = it.next();
            if (!online(r, now)) {
                it.remove();
                changed();
                continue;
            }
            if (now - r.lastPing >= ping) {
                r.lastPing = now;
                Map<String, Object> p = packet(r.id, "ping");
                p.put("n", r.q.next(now));
                forward(p);
            }
            r.q.expire(now);
        }

        // очередь ретранслятора: отправляем, как только появился маршрут
        Iterator<Map<String, Object>> qi = relayQ.iterator();
        while (qi.hasNext()) {
            Map<String, Object> p = qi.next();
            if (now - Json.num(p, "_qt", 0) > Config.RELAY_QUEUE_TTL_MS) {
                qi.remove();
                continue;
            }
            if (reachable(Json.str(p, "dst"))) {
                Map<String, Object> copy = new LinkedHashMap<String, Object>(p);
                copy.remove("_qt");
                if (forward(copy)) qi.remove();
            }
        }

        // ручные адреса (другая подсеть, точка доступа): переподключение раз в 30 с
        if (now - lastManual > 30000) {
            lastManual = now;
            for (String addr : manual) {
                String[] hp = splitAddr(addr);
                boolean linked = false;
                int port = Integer.parseInt(hp[1]);
                for (Link l : links) {
                    if (l.ip.equals(hp[0]) && (l.peerPort == port || l.peerId == null && l.outgoing)) linked = true;
                }
                if (!linked) connect(hp[0], port);
            }
        }

        msgr.tick(now);
        avatars.tick(now);
        files.tick(now);
        if (dirty && now - lastSave > 2000) saveAll();
    }

    private void updateEco(long now) {
        lastEcoCheck = now;
        int b = pf.batteryPercent();
        boolean ch = pf.charging(), ps = pf.powerSave();
        boolean e = "on".equals(ecoMode)
                || "auto".equals(ecoMode) && (b >= 0 && b <= Config.ECO_BATTERY && !ch || ps);
        if (b != bat || ch != charging || ps != powerSave) changed();
        bat = b;
        charging = ch;
        powerSave = ps;
        if (e != eco) {
            eco = e;
            sendPresence(now);                 // сообщаем сети, что больше не ретранслятор (или снова он)
            changed();
        }
    }

    // ================================================================ справочник
    void mergePerson(Map<String, Object> prof) {
        String id = (String) prof.get("id");
        if (myId.equals(id) || gone.contains(id)) return;
        Map<String, Object> ex = people.get(id);
        if (ex != null && Json.num(ex, "upd", 0) >= Json.num(prof, "upd", 0)) return;
        Map<String, Object> p = new LinkedHashMap<String, Object>(prof);
        p.put("seen", ex != null ? Json.num(ex, "seen", 0) : 0L);
        people.put(id, p);
        avatars.onProfile(id, Json.str(p, "ava"));
        markDirty();
        changed();
    }

    private void touchSeen(String id) {
        Map<String, Object> p = people.get(id);
        if (p == null) return;
        long now = now();
        if (now - Json.num(p, "seen", 0) > 60000) markDirty();
        p.put("seen", now);
    }

    String name(String id) {
        if (myId.equals(id)) return Json.str(profile, "fio");
        Map<String, Object> p = people.get(id);
        String fio = p != null ? Json.str(p, "fio") : null;
        return fio != null && !fio.isEmpty() ? fio : "Устройство " + id.substring(0, Math.min(4, id.length()));
    }

    /** Имя из группового сообщения - если в справочнике такого ещё нет. */
    void learnName(String id, String fio) {
        if (myId.equals(id) || people.containsKey(id)) return;
        String f = Protocol.clean(fio, Config.MAX_FIELD);
        if (f.isEmpty()) return;
        people.put(id, Json.obj("id", id, "fio", f, "pos", "", "dept", "", "phone", "", "dev", "", "upd", 0L, "seen", 0L));
        markDirty();
    }

    // ============================================================= для интерфейса
    void changed() {
        rev++;
        pf.onChanged();
    }

    void markDirty() {
        dirty = true;
    }

    synchronized void saveAll() {
        dirty = false;
        lastSave = now();
        store.save("settings.json", Json.obj("id", myId, "profile", profile, "eco", ecoMode,
                "manual", new ArrayList<Object>(manual)));
        store.save("people.json", Json.obj("list", new ArrayList<Object>(people.values()),
                "gone", new ArrayList<Object>(gone)));
        msgr.save();
        files.save();
    }

    public synchronized boolean needProfile() {
        return Json.str(profile, "fio").isEmpty();
    }

    public boolean ecoActive() {
        return eco;
    }

    public synchronized void setUiVisible(boolean v) {
        uiVisible = v;
    }

    /** Действие из интерфейса: {"a": "...", ...}. Возвращает JSON-ответ. */
    public synchronized String act(String json) {
        Map<String, Object> a = Json.parseObject(json);
        String act = Json.str(a, "a");
        if (act == null) return "{\"ok\":false}";
        if (act.equals("db")) return Json.stringify(Json.obj("ok", true, "result", dbJson()));   // только чтение
        long now = now();
        Object result = null;
        if (act.equals("profile")) {
            String fio = Protocol.clean(a.get("fio"), Config.MAX_FIELD);
            if (fio.isEmpty()) return err("Укажите ФИО");
            profile.put("fio", fio);
            profile.put("pos", Protocol.clean(a.get("pos"), Config.MAX_FIELD));
            profile.put("dept", Protocol.clean(a.get("dept"), Config.MAX_FIELD));
            profile.put("phone", Protocol.clean(a.get("phone"), 32));
            profile.put("upd", now);
            saveAll();
            sendPresence(now);
        } else if (act.equals("send")) {
            String mid = msgr.sendText(Json.str(a, "chat"), Protocol.clean(a.get("text"), Config.MAX_TEXT));
            if (mid == null) return err("Не удалось отправить");
        } else if (act.equals("dm")) {
            String id = Json.str(a, "id");
            if (!Protocol.validId(id) || id.equals(myId) || id.startsWith("g:")) return err("Неверный адресат");
            result = msgr.ensureDm(id).id;
        } else if (act.equals("group")) {
            List<String> ids = new ArrayList<String>();
            for (Object o : Json.list(a, "members")) if (Protocol.validId(o) && !myId.equals(o)) ids.add((String) o);
            String nm = Protocol.clean(a.get("name"), Config.MAX_FIELD);
            if (nm.isEmpty() || ids.isEmpty()) return err("Укажите название и участников");
            result = msgr.createGroup(nm, ids);
        } else if (act.equals("open")) {
            openChat = Json.str(a, "chat");
            if (openChat != null) msgr.markRead(openChat);
        } else if (act.equals("eco")) {
            String mode = Json.str(a, "mode");
            if (!"auto".equals(mode) && !"on".equals(mode) && !"off".equals(mode)) return err("Неверный режим");
            ecoMode = mode;
            updateEco(now);
            markDirty();
        } else if (act.equals("connect")) {
            String addr = Json.str(a, "addr");
            String[] hp = splitAddr(addr == null ? "" : addr.trim());
            if (hp == null) return err("Формат: IP или IP:порт");
            manual.add(hp[0] + ":" + hp[1]);
            markDirty();
            connect(hp[0], Integer.parseInt(hp[1]));
        } else if (act.equals("forget")) {
            manual.remove(Json.str(a, "addr"));
            markDirty();
        } else if (act.equals("scan")) {
            if (discovery != null) discovery.scanNow();
        } else if (act.equals("person_save")) {                 // правка записи справочника
            Map<String, Object> p = people.get(Json.str(a, "id"));
            String fio = Protocol.clean(a.get("fio"), Config.MAX_FIELD);
            if (p == null) return err("Запись не найдена");
            if (fio.isEmpty()) return err("Укажите ФИО");
            p.put("fio", fio);
            p.put("pos", Protocol.clean(a.get("pos"), Config.MAX_FIELD));
            p.put("dept", Protocol.clean(a.get("dept"), Config.MAX_FIELD));
            p.put("phone", Protocol.clean(a.get("phone"), 32));
            markDirty();
        } else if (act.equals("person_del")) {
            if (people.remove(Json.str(a, "id")) == null) return err("Запись не найдена");
            markDirty();
        } else if (act.equals("people_clear")) {
            people.clear();
            markDirty();
        } else if (act.equals("chat_clear") || act.equals("chat_del")) {
            for (String fid : msgr.clearChat(Json.str(a, "chat"), act.equals("chat_del"))) files.delete(fid);
        } else if (act.equals("chat_rename")) {
            if (!msgr.renameGroup(Json.str(a, "chat"), Protocol.clean(a.get("name"), Config.MAX_FIELD))) return err("Не удалось переименовать");
        } else if (act.equals("chats_clear")) {
            for (Object o : msgr.dbChats()) {
                @SuppressWarnings("unchecked")
                String id = Json.str((Map<String, Object>) o, "id");
                for (String fid : msgr.clearChat(id, false)) files.delete(fid);
            }
        } else if (act.equals("msg_del")) {
            String fid = msgr.deleteMessage(Json.str(a, "mid"));
            if (fid != null) files.delete(fid);
        } else if (act.equals("send_cancel")) {
            if (!msgr.cancelSend(Json.str(a, "mid"))) return err("Сообщение уже не в очереди");
        } else if (act.equals("outbox_clear")) {
            msgr.cancelAll();
        } else if (act.equals("relayq_clear")) {
            relayQ.clear();
        } else if (act.equals("file_del")) {
            files.delete(Json.str(a, "fid"));
        } else if (act.equals("files_clear")) {
            files.clear(Json.bool(a, "incomingOnly", true));
        } else if (act.equals("wipe")) {
            wipe(Json.bool(a, "profile", false));
        } else if (act.equals("avatar_del")) {
            profile.remove("ava");
            avatars.remove(myId, null);
            profile.put("upd", now);
            saveAll();
            sendPresence(now);
        } else if (act.equals("retry")) {
            files.retry(Json.str(a, "fid"));
        } else {
            return err("Неизвестное действие");
        }
        changed();
        return Json.stringify(Json.obj("ok", true, "result", result));
    }

    private static String err(String text) {
        return Json.stringify(Json.obj("ok", false, "error", text));
    }

    static String[] splitAddr(String addr) {
        if (addr == null || addr.isEmpty()) return null;
        String host = addr;
        int port = Config.TCP_PORT;
        int c = addr.lastIndexOf(':');
        if (c > 0) {
            host = addr.substring(0, c);
            try {
                port = Integer.parseInt(addr.substring(c + 1));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (port <= 0 || port >= 65536 || !host.matches("[0-9A-Za-z.\\-]+")) return null;
        return new String[]{host, String.valueOf(port)};
    }

    /** Отправить файл в чат: хэш считается до блокировки ядра (файл может быть большим). */
    public String sendFile(String chatId, File f, String name, String mime) {
        if (!f.isFile() || f.length() > Config.MAX_FILE) return null;
        String sha;
        try {
            sha = Store.sha256(f);
        } catch (IOException e) {
            return null;
        }
        synchronized (this) {
            String fid = Protocol.newId();
            files.registerOut(fid, f, Store.safeName(name), mime == null ? "" : mime, f.length(), sha);
            return msgr.sendFile(chatId, fid);
        }
    }

    public synchronized File fileFor(String fid) {
        return files.pathFor(fid);
    }

    public synchronized String fileName(String fid) {
        return files.nameFor(fid);
    }

    /** Поставить своё фото профиля (JPEG до 64 КБ, обычно 256x256). */
    public synchronized boolean setAvatar(byte[] jpeg) {
        String h = avatars.setOwn(jpeg);
        if (h == null) return false;
        profile.put("ava", h);
        profile.put("upd", now());
        saveAll();
        sendPresence(now());
        changed();
        return true;
    }

    /** Файл фото профиля (своего или коллеги), null - нет. */
    public synchronized File avatarFile(String id) {
        if (myId.equals(id)) return avatars.cached(myId, Json.str(profile, "ava"));
        Map<String, Object> p = people.get(id);
        return p == null ? null : avatars.cached(id, Json.str(p, "ava"));
    }

    /** Удаление аккаунта: сообщить сети, чтобы коллеги убрали его из справочника. */
    public synchronized void goodbye() {
        presenceSeq = Math.max(now(), presenceSeq + 1);
        Map<String, Object> p = packet("*", "pres");
        p.put("seq", presenceSeq);
        p.put("gone", true);
        for (Link l : links) if (l.peerId != null) l.send(p);
    }

    public synchronized String fileMime(String fid) {
        return files.mimeFor(fid);
    }

    /** Состояние для интерфейса. Если ничего не изменилось с ревизии since - пустая строка. */
    public synchronized String state(long since) {
        if (since == rev) return "";
        long now = now();
        if (now - ipTime > 5000) {
            cachedIp = NetUtil.localIp();
            ipTime = now;
        }
        Map<String, Object> s = new LinkedHashMap<String, Object>();
        s.put("rev", rev);
        Map<String, Object> me = new LinkedHashMap<String, Object>(profile);
        s.put("me", me);
        s.put("needProfile", needProfile());
        s.put("ip", cachedIp);
        s.put("port", (long) tcpPort);
        s.put("eco", Json.obj("mode", ecoMode, "on", eco, "bat", (long) bat, "charging", charging, "powerSave", powerSave));
        s.put("relay", Json.obj("on", relayOn(), "relayed", relayed, "queued", (long) relayQ.size()));

        // ближайший сосед и пинг до него
        Link best = null;
        for (Link l : links) {
            if (l.peerId == null || l.isClosed() || l.q.rtt() < 0) continue;
            if (best == null || l.q.rtt() < best.q.rtt()) best = l;
        }
        s.put("nearest", best == null ? null : Json.obj("id", best.peerId, "name", name(best.peerId), "rtt", best.q.rtt()));

        List<Object> ppl = new ArrayList<Object>();
        Set<String> listed = new HashSet<String>();
        for (Map<String, Object> p : people.values()) {
            ppl.add(personJson((String) p.get("id"), now));
            listed.add((String) p.get("id"));
        }
        for (Route r : routes.values()) if (!listed.contains(r.id)) ppl.add(personJson(r.id, now));
        s.put("people", ppl);
        s.put("chats", msgr.summaries());

        // карта сети: узлы и связи между ними (из списков соседей в пакетах присутствия)
        List<Object> nodes = new ArrayList<Object>();
        nodes.add(Json.obj("id", myId, "name", name(myId), "hops", 0L, "q", 3L, "relay", relayOn(), "eco", eco, "bat", (long) bat, "me", true));
        Map<String, Map<String, Object>> edges = new LinkedHashMap<String, Map<String, Object>>();
        for (Link l : links) {
            if (l.peerId == null || l.isClosed()) continue;
            addEdge(edges, myId, l.peerId, l.q.rtt(), l.q.level());
        }
        List<Route> rs = new ArrayList<Route>(routes.values());
        Collections.sort(rs, new Comparator<Route>() {
            @Override
            public int compare(Route a, Route b) {
                return a.hops != b.hops ? a.hops - b.hops : name(a.id).compareTo(name(b.id));
            }
        });
        for (Route r : rs) {
            nodes.add(Json.obj("id", r.id, "name", name(r.id), "hops", (long) r.hops, "via", name(r.via), "viaId", r.via,
                    "rtt", r.q.rtt(), "loss", (long) r.q.lossPercent(), "q", (long) r.q.level(),
                    "relay", r.relay, "eco", r.eco, "bat", (long) r.bat));
            for (Object o : r.nb) {
                if (!(o instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> e = (Map<String, Object>) o;
                String to = Json.str(e, "id");
                if (Protocol.validId(to)) addEdge(edges, r.id, to, Json.num(e, "rtt", -1), (int) Json.num(e, "q", 2));
            }
        }
        // связи только между известными узлами
        Set<String> known = new HashSet<String>(routes.keySet());
        known.add(myId);
        List<Object> ed = new ArrayList<Object>();
        for (Map<String, Object> e : edges.values()) {
            if (known.contains(e.get("a")) && known.contains(e.get("b"))) ed.add(e);
        }
        s.put("map", Json.obj("nodes", nodes, "edges", ed));
        s.put("manual", new ArrayList<Object>(manual));
        s.put("transfers", (long) files.activeCount());
        return Json.stringify(s);
    }

    private static void addEdge(Map<String, Map<String, Object>> edges, String a, String b, long rtt, int q) {
        String key = a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a;
        Map<String, Object> ex = edges.get(key);
        if (ex == null || rtt >= 0 && Json.num(ex, "rtt", -1) < 0) {
            edges.put(key, Json.obj("a", a, "b", b, "rtt", rtt, "q", (long) q));
        }
    }

    Map<String, Object> personJson(String id, long now) {
        Map<String, Object> p = people.get(id);
        Map<String, Object> o = p != null ? new LinkedHashMap<String, Object>(p)
                : Json.obj("id", id, "fio", name(id), "pos", "", "dept", "", "phone", "", "dev", "", "seen", now);
        Route r = routes.get(id);
        boolean on = r != null && online(r, now);
        o.put("online", on);
        if (on) {
            o.put("hops", (long) r.hops);
            o.put("via", r.hops > 1 ? name(r.via) : null);
            o.put("rtt", r.q.rtt());
            o.put("loss", (long) r.q.lossPercent());
            o.put("q", (long) r.q.level());
            o.put("relay", r.relay);
            o.put("eco", r.eco);
            o.put("bat", (long) r.bat);
        } else {
            o.put("q", 0L);
        }
        String ava = p == null ? null : Json.str(p, "ava");
        o.put("ava", avatars.cached(id, ava) != null ? ava : null);      // только если фото уже скачано
        return o;
    }

    // ======================================================= управление данными
    /** Содержимое локальной базы для экрана «Данные». */
    private Map<String, Object> dbJson() {
        File dir = store.dir();
        long peopleB = new File(dir, "people.json").length(), chatsB = new File(dir, "chats.json").length();
        long filesBytes = dirSize(store.filesDir()) + dirSize(new File(dir, "out"));
        long other = new File(dir, "settings.json").length() + new File(dir, "files.json").length();
        List<Object> ppl = new ArrayList<Object>();
        long now = now();
        for (Map<String, Object> p : people.values()) ppl.add(personJson((String) p.get("id"), now));
        return Json.obj(
                "sizes", Json.obj("people", peopleB, "chats", chatsB, "files", filesBytes, "other", other,
                        "total", peopleB + chatsB + filesBytes + other),
                "counts", Json.obj("people", (long) people.size(), "chats", (long) msgr.dbChats().size(),
                        "messages", (long) msgr.messageCount(), "outbox", (long) msgr.outboxSize(),
                        "relayQ", (long) relayQ.size(), "manual", (long) manual.size()),
                "people", ppl, "chats", msgr.dbChats(), "outbox", msgr.dbOutbox(), "files", files.dbFiles());
    }

    private static long dirSize(File f) {
        if (f.isFile()) return f.length();
        File[] list = f.listFiles();
        long s = 0;
        if (list != null) for (File x : list) s += dirSize(x);
        return s;
    }

    private static void deleteTree(File f) {
        File[] list = f.listFiles();
        if (list != null) for (File x : list) deleteTree(x);
        f.delete();
    }

    /** Очистить всё: историю, очереди, справочник, файлы, ручные адреса; withProfile - и свой профиль. */
    private void wipe(boolean withProfile) {
        files.clear(false);
        msgr.clearAll();
        people.clear();
        relayQ.clear();
        manual.clear();
        deleteTree(store.filesDir());
        deleteTree(new File(store.dir(), "out"));
        avatars.clearOthers();
        if (withProfile) {
            for (String k : new String[]{"fio", "pos", "dept", "phone"}) profile.put(k, "");
            profile.remove("ava");
            avatars.remove(myId, null);
            profile.put("upd", now());
        }
        saveAll();
    }

    /** Лента сообщений чата для интерфейса. */
    public synchronized String messages(String chatId) {
        return Json.stringify(msgr.chatJson(chatId));
    }

    /** Краткая сводка для постоянного уведомления. */
    public synchronized String summary() {
        int online = 0;
        long now = now();
        for (Route r : routes.values()) if (online(r, now)) online++;
        String s = "В сети: " + online;
        if (eco) s += " · энергосбережение";
        else if (relayed > 0) s += " · переслано " + relayed;
        int act = files.activeCount();
        if (act > 0) s += " · файлов: " + act;
        return s;
    }

    public synchronized int unreadTotal() {
        return msgr.unreadTotal();
    }

    // =================================================================== утилиты
    static long now() {
        return System.currentTimeMillis();
    }

    static void thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // уже закрыт
        }
    }
}
