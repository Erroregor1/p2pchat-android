import com.p2pchat.core.Json;
import com.p2pchat.core.Node;
import com.p2pchat.core.Platform;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Тест управления локальной базой: правка/удаление записей справочника,
 * удаление сообщений и файлов, отмена отправки, очистка чатов, полный сброс.
 *   java -cp build DbTest
 */
public class DbTest {
    static final File root = new File(System.getProperty("java.io.tmpdir"), "dbtest-" + System.nanoTime());
    static final List<String> fails = new ArrayList<String>();

    static Node node(final String name, int port) throws Exception {
        Node n = new Node(new Platform() {
            public File dataDir() { return new File(root, name); }
            public String deviceName() { return name; }
            public int batteryPercent() { return 90; }
            public boolean charging() { return false; }
            public boolean powerSave() { return false; }
            public void onIncoming(String c, String t, String x) { }
            public void onChanged() { }
        }, port, 0, false);
        n.start();
        return n;
    }

    static Map<String, Object> act(Node n, Object... kv) {
        return Json.parseObject(n.act(Json.stringify(Json.obj(kv))));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> db(Node n) {
        return (Map<String, Object>) act(n, "a", "db").get("result");
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> msgs(Node n, String chat) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Object o : Json.list(Json.parseObject(n.messages(chat)), "msgs")) out.add((Map<String, Object>) o);
        return out;
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  ✓ " : "  ✗ ") + what);
        if (!ok) fails.add(what);
    }

    interface Cond {
        boolean ok();
    }

    static void waitFor(String what, Cond c) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            try {
                if (c.ok()) {
                    check(what, true);
                    return;
                }
            } catch (RuntimeException ignored) {
                // ещё не готово
            }
            Thread.sleep(100);
        }
        check(what, false);
    }

    static long count(Node n, String key) {
        return Json.num(Json.map(db(n), "counts"), key, -1);
    }

    public static void main(String[] args) throws Exception {
        final Node a = node("A", 47401), b = node("B", 47402);
        act(a, "a", "profile", "fio", "Иванов Иван", "pos", "Мастер");
        act(b, "a", "profile", "fio", "Петрова Анна", "pos", "Инженер");
        act(a, "a", "connect", "addr", "127.0.0.1:47402");
        final String A = a.myId, B = b.myId;
        waitFor("B видит A в справочнике", new Cond() {
            public boolean ok() { return count(b, "people") == 1; }
        });

        System.out.println("Справочник");
        check("правка записи", Json.bool(act(b, "a", "person_save", "id", A, "fio", "Иванов Иван Иванович", "pos", "Старший мастер", "dept", "Цех 1", "phone", "+7 900"), "ok", false));
        check("правка сохранилась", b.state(0).contains("Старший мастер"));
        check("пустое ФИО не принимается", !Json.bool(act(b, "a", "person_save", "id", A, "fio", "  "), "ok", true));

        System.out.println("Сообщения и файлы");
        act(a, "a", "send", "chat", B, "text", "раз");
        act(a, "a", "send", "chat", B, "text", "два");
        File src = new File(root, "outside.bin");          // файл ВНЕ каталога приложения
        byte[] data = new byte[200 * 1024];
        new java.util.Random(1).nextBytes(data);
        FileOutputStream fo = new FileOutputStream(src);
        fo.write(data);
        fo.close();
        a.sendFile(B, src, "outside.bin", "application/octet-stream");
        waitFor("B получил 2 сообщения и файл", new Cond() {
            public boolean ok() {
                List<Map<String, Object>> m = msgs(b, A);
                return m.size() == 3 && "done".equals(Json.map(m.get(2), "file").get("state"));
            }
        });
        String fid = Json.str(Json.map(msgs(b, A).get(2), "file"), "fid");
        final File got = b.fileFor(fid);
        check("файл у B лежит на диске", got != null && got.isFile());

        String mid1 = Json.str(msgs(b, A).get(0), "mid");
        act(b, "a", "msg_del", "mid", mid1);
        check("сообщение удалено у B", msgs(b, A).size() == 2);
        check("у A сообщение осталось", msgs(a, B).size() == 3);

        act(b, "a", "file_del", "fid", fid);
        check("полученный файл удалён с диска B", !got.exists());
        check("в сообщении пометка «удалён»", "deleted".equals(Json.map(msgs(b, A).get(1), "file").get("state")));

        String aFid = null;
        for (Map<String, Object> m : msgs(a, B)) if (m.get("file") != null) aFid = Json.str(Json.map(m, "file"), "fid");
        act(a, "a", "file_del", "fid", aFid);
        check("файл пользователя вне каталога приложения НЕ тронут", src.isFile() && src.length() == data.length);

        System.out.println("Очередь отправки");
        waitFor("все сообщения A подтверждены", new Cond() {
            public boolean ok() { return count(a, "outbox") == 0; }
        });
        String ghost = "0123456789abcdef01234567";               // адресат не в сети
        act(a, "a", "send", "chat", ghost, "text", "в очередь");
        check("в очереди 1", count(a, "outbox") == 1);
        if (count(a, "outbox") != 1) System.out.println("    outbox: " + db(a).get("outbox"));
        String qmid = Json.str(msgs(a, ghost).get(0), "mid");
        act(a, "a", "send_cancel", "mid", qmid);
        check("отмена: очередь пуста, статус «отменено»", count(a, "outbox") == 0 && "cancel".equals(msgs(a, ghost).get(0).get("st")));
        act(a, "a", "send", "chat", ghost, "text", "ещё");
        act(a, "a", "outbox_clear");
        check("«отменить все»", count(a, "outbox") == 0);

        System.out.println("Чаты");
        act(a, "a", "chat_rename", "chat", ghost, "name", "x");
        String gid = Json.str(act(a, "a", "group", "name", "Смена", "members", java.util.Arrays.<Object>asList(B)), "result");
        check("переименование группы", Json.bool(act(a, "a", "chat_rename", "chat", gid, "name", "Ночная смена"), "ok", false)
                && a.state(0).contains("Ночная смена"));
        act(b, "a", "chat_clear", "chat", A);
        check("история чата очищена", msgs(b, A).isEmpty());
        act(a, "a", "chat_del", "chat", ghost);
        check("чат удалён", !a.state(0).contains(ghost + "\",\"group\""));

        System.out.println("Полная очистка");
        act(b, "a", "wipe", "profile", false);
        check("всё удалено, кроме профиля", count(b, "messages") == 0 && count(b, "chats") == 0 && db(b).get("files").toString().equals("[]")
                && !b.needProfile());
        File filesDir = new File(root, "B/files");
        String[] left = filesDir.list();
        check("каталог файлов пуст", left == null || left.length == 0);
        act(b, "a", "wipe", "profile", true);
        check("полный сброс: нужен новый профиль", b.needProfile());
        b.stop();
        Node b2 = node("B", 47402);
        check("после перезапуска данные не вернулись", b2.needProfile() && count(b2, "messages") == 0);

        a.stop();
        b2.stop();
        System.out.println(fails.isEmpty() ? "RESULT: OK" : "RESULT: FAIL " + fails);
        System.exit(fails.isEmpty() ? 0 : 1);
    }
}
