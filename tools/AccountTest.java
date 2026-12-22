import com.p2pchat.core.Accounts;
import com.p2pchat.core.Json;
import com.p2pchat.core.Node;
import com.p2pchat.core.Platform;
import com.p2pchat.core.Store;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import javax.imageio.ImageIO;

/**
 * Тест учётных записей и фото профиля:
 *   java -Djava.awt.headless=true -cp build AccountTest
 */
public class AccountTest {
    static final File root = new File(System.getProperty("java.io.tmpdir"), "acctest-" + System.nanoTime());
    static final List<String> fails = new ArrayList<String>();

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  ✓ " : "  ✗ ") + what);
        if (!ok) fails.add(what);
    }

    interface Cond {
        boolean ok() throws Exception;
    }

    static void waitFor(String what, Cond c) throws Exception {
        long end = System.currentTimeMillis() + 40000;
        while (System.currentTimeMillis() < end) {
            try {
                if (c.ok()) {
                    check(what, true);
                    return;
                }
            } catch (RuntimeException ignored) {
                // ещё не готово
            }
            Thread.sleep(150);
        }
        check(what, false);
    }

    static Node node(final File dir, int port) throws Exception {
        Node n = new Node(new Platform() {
            public File dataDir() { return dir; }
            public String deviceName() { return dir.getName(); }
            public int batteryPercent() { return 90; }
            public boolean charging() { return false; }
            public boolean powerSave() { return false; }
            public void onIncoming(String c, String t, String x) { }
            public void onChanged() { }
        }, port, 0, false);
        n.start();
        return n;
    }

    static byte[] jpeg(Color c) throws Exception {
        BufferedImage im = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, 256, 256);
        g.setColor(Color.WHITE);
        g.fillOval(64, 64, 128, 128);
        g.dispose();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        ImageIO.write(im, "jpg", b);
        return b.toByteArray();
    }

    static Map<String, Object> person(Node n, String id) {
        for (Object o : Json.list(Json.parseObject(n.state(0)), "people")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> p = (Map<String, Object>) o;
            if (id.equals(p.get("id"))) return p;
        }
        return null;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("Учётные записи");
        File phone = new File(root, "phone");
        // данные версии 3.1 в каталоге data - должны стать первой учётной записью
        new Store(new File(phone, "data")).save("settings.json", Json.obj("id", "aaaa1111bbbb2222cccc3333",
                "profile", Json.obj("fio", "Старый Пользователь", "pos", "Мастер", "upd", 1L)));
        Accounts acc = new Accounts(phone);
        check("данные 3.1 перенесены в учётную запись и она активна", "aaaa1111bbbb2222cccc3333".equals(acc.current())
                && new File(phone, "accounts/aaaa1111bbbb2222cccc3333/settings.json").isFile() && !new File(phone, "data").exists());
        check("у перенесённой записи нет пароля - вход без него", acc.login("aaaa1111bbbb2222cccc3333", null));
        String[] err = new String[1];
        check("короткий пароль не принимается", acc.create(Json.obj("fio", "Иванов Иван", "pos", "Инженер"), "12", err) == null && err[0] != null);
        String id = acc.create(Json.obj("fio", "Иванов Иван", "pos", "Инженер", "phone", "+7 (900) 123-45-67"), "secret1", err);
        check("регистрация: новая запись стала текущей", id != null && id.equals(acc.current()));
        String raw = new String(Files.readAllBytes(new File(phone, "accounts.json").toPath()), "UTF-8");
        check("пароль не хранится в открытом виде", !raw.contains("secret1") && raw.contains("\"hash\""));
        acc.logout();
        check("выход: нет текущей записи", acc.current() == null);
        check("неверный пароль - отказ", !acc.login(id, "wrong"));
        check("верный пароль - вход", acc.login(id, "secret1") && id.equals(acc.current()));
        check("смена пароля", acc.setPassword(id, "secret1", "secret2") && !acc.verify(id, "secret1") && acc.verify(id, "secret2"));
        Accounts again = new Accounts(phone);
        check("после перезапуска: 2 записи, вошёл тот же", again.listJson().size() == 2 && id.equals(again.current()));
        Node own = node(again.dir(id), 47500);
        check("узел видит профиль из регистрации", !own.needProfile() && own.state(0).contains("+7 (900) 123-45-67"));
        own.stop();
        again.delete(id);
        check("удаление: каталог стёрт, записи нет", !again.dir(id).exists() && again.listJson().size() == 1 && again.current() == null);

        System.out.println("Фото профиля через ретранслятор (A — B — C)");
        final Node a = node(new File(root, "A"), 47501), b = node(new File(root, "B"), 47502), c = node(new File(root, "C"), 47503);
        a.act("{\"a\":\"profile\",\"fio\":\"Андреев А.\",\"pos\":\"Мастер\"}");
        b.act("{\"a\":\"profile\",\"fio\":\"Борисова Б.\",\"pos\":\"Инженер\"}");
        c.act("{\"a\":\"profile\",\"fio\":\"Сергеев С.\",\"pos\":\"Слесарь\"}");
        a.act("{\"a\":\"connect\",\"addr\":\"127.0.0.1:47502\"}");
        c.act("{\"a\":\"connect\",\"addr\":\"127.0.0.1:47502\"}");
        final String A = a.myId;
        waitFor("C видит A в справочнике", new Cond() {
            public boolean ok() { return person(c, A) != null && Json.bool(person(c, A), "online", false); }
        });
        final byte[] p1 = jpeg(new Color(250, 189, 47));
        check("A поставил фото", a.setAvatar(p1));
        check("не-JPEG отвергается", !a.setAvatar("not a jpeg".getBytes("UTF-8")));
        waitFor("C скачал фото A (через B), байт в байт", new Cond() {
            public boolean ok() throws Exception {
                File f = c.avatarFile(A);
                return f != null && Arrays.equals(Files.readAllBytes(f.toPath()), p1) && person(c, A).get("ava") != null;
            }
        });
        final File old = c.avatarFile(A);
        final byte[] p2 = jpeg(new Color(38, 139, 210));
        a.setAvatar(p2);
        waitFor("смена фото: у C новое, старое удалено", new Cond() {
            public boolean ok() throws Exception {
                File f = c.avatarFile(A);
                return f != null && Arrays.equals(Files.readAllBytes(f.toPath()), p2) && !old.exists();
            }
        });
        final File cur = c.avatarFile(A);
        a.act("{\"a\":\"avatar_del\"}");
        waitFor("удаление фото: у C оно тоже исчезло", new Cond() {
            public boolean ok() { return c.avatarFile(A) == null && !cur.exists() && person(c, A).get("ava") == null; }
        });

        System.out.println("Удаление аккаунта");
        a.goodbye();
        Thread.sleep(800);
        a.stop();
        waitFor("B и C убрали A из справочника", new Cond() {
            public boolean ok() { return person(b, A) == null && person(c, A) == null; }
        });
        final Node d = node(new File(root, "D"), 47504);
        d.act("{\"a\":\"profile\",\"fio\":\"Дмитриев Д.\",\"pos\":\"Энергетик\"}");
        // у D может остаться старая запись об A (не получал уведомления) - B её не примет обратно
        d.act("{\"a\":\"connect\",\"addr\":\"127.0.0.1:47502\"}");
        Thread.sleep(3000);
        check("удалённый аккаунт не возвращается в справочник B", person(b, A) == null);

        b.stop();
        c.stop();
        d.stop();
        System.out.println(fails.isEmpty() ? "RESULT: OK" : "RESULT: FAIL " + fails);
        System.exit(fails.isEmpty() ? 0 : 1);
    }
}
