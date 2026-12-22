import com.p2pchat.core.Json;
import com.p2pchat.core.Node;
import com.p2pchat.core.Platform;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Интеграционный тест ядра на обычной JVM: несколько узлов в одном процессе,
 * топология задаётся вручную (поиск по UDP выключен), чтобы проверить
 * ретрансляцию через промежуточный узел.
 *
 *   javac -d build <ядро> tools/MeshTest.java && java -cp build MeshTest
 */
public class MeshTest {
    static final List<String> fails = new ArrayList<String>();
    static final File root = new File(System.getProperty("java.io.tmpdir"), "meshtest-" + System.nanoTime());

    static final class Pf implements Platform {
        final File dir;
        volatile int bat = 90;
        volatile boolean charging;
        final List<String> notes = new ArrayList<String>();

        Pf(String name) {
            dir = new File(root, name);
        }

        public File dataDir() { return dir; }
        public String deviceName() { return "JVM " + dir.getName(); }
        public int batteryPercent() { return bat; }
        public boolean charging() { return charging; }
        public boolean powerSave() { return false; }
        public synchronized void onIncoming(String chat, String title, String text) { notes.add(title + ": " + text); }
        public void onChanged() { }
    }

    static final class N {
        final String name;
        final int port;
        final Pf pf;
        Node node;

        N(String name, int port) {
            this.name = name;
            this.port = port;
            this.pf = new Pf(name);
        }

        N start() throws IOException {
            node = new Node(pf, port, 0, false);
            node.start();
            return this;
        }

        void stop() {
            node.stop();
        }

        Map<String, Object> st() {
            return Json.parseObject(node.state(0));
        }

        String act(Object... kv) {
            return node.act(Json.stringify(Json.obj(kv)));
        }

        Map<String, Object> person(String id) {
            for (Object o : Json.list(st(), "people")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> p = (Map<String, Object>) o;
                if (id.equals(p.get("id"))) return p;
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> msgs(String chat) {
            List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
            for (Object o : Json.list(Json.parseObject(node.messages(chat)), "msgs")) out.add((Map<String, Object>) o);
            return out;
        }

        Map<String, Object> msg(String chat, String text) {
            for (Map<String, Object> m : msgs(chat)) if (text.equals(m.get("text"))) return m;
            return null;
        }

        Map<String, Object> lastMsg(String chat) {
            List<Map<String, Object>> m = msgs(chat);
            return m.isEmpty() ? null : m.get(m.size() - 1);
        }
    }

    interface Cond {
        boolean ok();
    }

    static boolean waitFor(String what, long ms, Cond c) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            try {
                if (c.ok()) {
                    System.out.println("  ✓ " + what);
                    return true;
                }
            } catch (RuntimeException ignored) {
                // ещё не готово
            }
            sleep(100);
        }
        System.out.println("  ✗ " + what);
        fails.add(what);
        return false;
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  ✓ " : "  ✗ ") + what);
        if (!ok) fails.add(what);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    static long num(Map<String, Object> m, String k) {
        return Json.num(m, k, -999);
    }

    public static void main(String[] args) throws Exception {
        final N a = new N("A", 47101).start(), b = new N("B", 47102).start(), c = new N("C", 47103).start();
        a.act("a", "profile", "fio", "Иванов Иван Иванович", "pos", "Мастер участка", "dept", "Цех 1");
        b.act("a", "profile", "fio", "Петрова Анна Сергеевна", "pos", "Инженер-электрик", "dept", "Цех 1");
        c.act("a", "profile", "fio", "Сидоров Олег Петрович", "pos", "Слесарь-ремонтник", "dept", "Цех 2");
        final String A = a.node.myId, B = b.node.myId, C = c.node.myId;

        System.out.println("1. Цепочка A — B — C, ретрансляция через B");
        a.act("a", "connect", "addr", "127.0.0.1:" + b.port);
        c.act("a", "connect", "addr", "127.0.0.1:" + b.port);
        waitFor("A видит C через 2 хопа (via B)", 15000, new Cond() {
            public boolean ok() {
                Map<String, Object> p = a.person(C);
                return Json.bool(p, "online", false) && num(p, "hops") == 2 && "Петрова Анна Сергеевна".equals(p.get("via"));
            }
        });
        a.act("a", "send", "chat", C, "text", "Привет через ретранслятор 👋");
        waitFor("C получил личное сообщение от A", 5000, new Cond() {
            public boolean ok() { return c.msg(A, "Привет через ретранслятор 👋") != null; }
        });
        waitFor("у A статус «Доставлено»", 5000, new Cond() {
            public boolean ok() { return "dlv".equals(a.msg(C, "Привет через ретранслятор 👋").get("st")); }
        });
        waitFor("сквозной пинг A→C измерен", 20000, new Cond() {
            public boolean ok() { return num(a.person(C), "rtt") >= 0 && num(a.person(C), "q") >= 2; }
        });
        waitFor("пинг до ближайшего соседа у A измерен", 10000, new Cond() {
            public boolean ok() { return Json.map(a.st(), "nearest") != null; }
        });
        check("B переслал чужие пакеты (relayed > 0)", num(Json.map(b.st(), "relay"), "relayed") > 0);
        check("у C уведомление о сообщении", c.pf.notes.size() > 0 && c.pf.notes.get(0).startsWith("Иванов"));
        @SuppressWarnings("unchecked")
        Map<String, Object> map = Json.map(a.st(), "map");
        boolean edgeBC = false;
        for (Object o : Json.list(map, "edges")) {
            Map<String, Object> e = (Map<String, Object>) o;
            List<Object> pair = Arrays.<Object>asList(e.get("a"), e.get("b"));
            if (pair.contains(B) && pair.contains(C)) edgeBC = true;
        }
        check("карта сети у A содержит связь B—C (узнал из пакета присутствия)", edgeBC);

        System.out.println("2. Справочник и очередь отправки (store-and-forward)");
        c.stop();
        waitFor("A заметил, что C не в сети", 45000, new Cond() {
            public boolean ok() { return !Json.bool(a.person(C), "online", true); }
        });
        final N d = new N("D", 47104).start();
        d.act("a", "profile", "fio", "Кузнецова Мария Олеговна", "pos", "Начальник смены");
        final String D = d.node.myId;
        d.act("a", "connect", "addr", "127.0.0.1:" + a.port);
        waitFor("D видит в справочнике C (не в сети), хотя никогда с ним не связывался", 10000, new Cond() {
            public boolean ok() {
                Map<String, Object> p = d.person(C);
                return p != null && "Слесарь-ремонтник".equals(p.get("pos")) && !Json.bool(p, "online", true);
            }
        });
        a.act("a", "send", "chat", C, "text", "Ты где? Перезвони");
        d.act("a", "send", "chat", C, "text", "Сообщение из очереди от D");
        check("пока C не в сети — статус «В очереди»",
                "queue".equals(a.msg(C, "Ты где? Перезвони").get("st")) && "queue".equals(d.msg(C, "Сообщение из очереди от D").get("st")));
        c.start();     // перезапуск C: история и ручной адрес B - с диска
        waitFor("после возвращения C очередь A доставлена", 45000, new Cond() {
            public boolean ok() { return "dlv".equals(a.msg(C, "Ты где? Перезвони").get("st")); }
        });
        waitFor("сообщение D дошло через 3 хопа (D—A—B—C)", 20000, new Cond() {
            public boolean ok() { return "dlv".equals(d.msg(C, "Сообщение из очереди от D").get("st")) && c.msg(D, "Сообщение из очереди от D") != null; }
        });
        check("C видит D в 3 хопах", num(c.person(D), "hops") == 3);
        check("история C сохранилась после перезапуска", c.msg(A, "Привет через ретранслятор 👋") != null);

        System.out.println("3. Файл 24 МБ A → C с обрывом ретранслятора посередине");
        File src = new File(root, "photo_defect.jpg");
        byte[] data = new byte[24 * 1024 * 1024];
        new SecureRandom().nextBytes(data);
        FileOutputStream fo = new FileOutputStream(src);
        fo.write(data);
        fo.close();
        final String mid = a.node.sendFile(C, src, "photo_defect.jpg", "image/jpeg");
        check("файл объявлен", mid != null);
        final long[] progress = new long[1];
        waitFor("докачка у C началась", 10000, new Cond() {
            public boolean ok() {
                Map<String, Object> f = Json.map(c.lastMsg(A), "file");
                progress[0] = num(f, "got");
                return progress[0] > 1024 * 1024;
            }
        });
        b.stop();      // ретранслятор пропал посреди передачи
        sleep(1500);
        final long atBreak = num(Json.map(c.lastMsg(A), "file"), "got");
        System.out.println("    оборвали на " + atBreak / 1024 + " КБ из " + data.length / 1024 + " КБ");
        check("передача остановилась не на конце", atBreak < data.length);
        waitFor("у C статус «ожидание отправителя»", 45000, new Cond() {
            public boolean ok() { return "wait".equals(Json.map(c.lastMsg(A), "file").get("state")); }
        });
        b.start();
        waitFor("после возвращения B файл докачан и проверен (SHA-256)", 60000, new Cond() {
            public boolean ok() { return "done".equals(Json.map(c.lastMsg(A), "file").get("state")); }
        });
        String fid = (String) Json.map(c.lastMsg(A), "file").get("fid");
        File got = c.node.fileFor(fid);
        check("содержимое совпадает байт в байт", got != null && Arrays.equals(Files.readAllBytes(got.toPath()), data));
        waitFor("у A файл «Доставлено»", 30000, new Cond() {
            public boolean ok() { return "dlv".equals(a.node == null ? null : Json.str(a.lastMsg(C), "st")); }
        });

        System.out.println("4. Группа A, B, C, D");
        String gid = Json.str(Json.parseObject(a.act("a", "group", "name", "Ремонт линии 3", "members", Arrays.<Object>asList(B, C, D))), "result");
        final String G = gid;
        waitFor("D узнал о группе", 15000, new Cond() {
            public boolean ok() { return d.msgs(G).size() > 0; }
        });
        d.act("a", "send", "chat", G, "text", "Неисправность устранена");
        waitFor("сообщение D получили A, B и C", 15000, new Cond() {
            public boolean ok() {
                return a.msg(G, "Неисправность устранена") != null && b.msg(G, "Неисправность устранена") != null
                        && c.msg(G, "Неисправность устранена") != null;
            }
        });
        boolean dlv = waitFor("у D групповое «Доставлено» 3 из 3", 30000, new Cond() {
            public boolean ok() {
                Map<String, Object> m = d.msg(G, "Неисправность устранена");
                return "dlv".equals(m.get("st")) && num(m, "acks") == 3;
            }
        });
        if (!dlv) System.out.println("    D: " + d.msg(G, "Неисправность устранена") + "\n    D members: " + Json.parseObject(d.node.messages(G)).get("members"));

        System.out.println("5. Энергосбережение: B при низком заряде перестаёт ретранслировать");
        b.pf.bat = 12;
        waitFor("B перешёл в режим энергосбережения", 10000, new Cond() {
            public boolean ok() { return Json.bool(Json.map(b.st(), "eco"), "on", false); }
        });
        waitFor("A видит, что B больше не ретранслятор", 35000, new Cond() {
            public boolean ok() { return Boolean.FALSE.equals(a.person(B).get("relay")); }
        });
        waitFor("маршрут A→C через B исчез", 45000, new Cond() {
            public boolean ok() { return !Json.bool(a.person(C), "online", true); }
        });
        a.act("a", "send", "chat", C, "text", "Пока B экономит батарею");
        check("сообщение в очереди", "queue".equals(a.msg(C, "Пока B экономит батарею").get("st")));
        b.pf.charging = true;  // поставили на зарядку - снова ретранслятор
        waitFor("B на зарядке снова ретранслирует, очередь доставлена", 45000, new Cond() {
            public boolean ok() { return "dlv".equals(a.msg(C, "Пока B экономит батарею").get("st")); }
        });

        a.stop();
        b.stop();
        c.stop();
        d.stop();
        System.out.println();
        System.out.println(fails.isEmpty() ? "RESULT: OK" : "RESULT: FAIL " + fails);
        System.exit(fails.isEmpty() ? 0 : 1);
    }
}
