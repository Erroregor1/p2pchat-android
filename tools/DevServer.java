import com.p2pchat.core.Json;
import com.p2pchat.core.Node;
import com.p2pchat.core.Platform;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import javax.imageio.ImageIO;

/**
 * Предпросмотр интерфейса на ПК (только для разработки, в APK не входит):
 * поднимает демо-сеть из 5 узлов (цепочка с ретрансляторами), наполняет её
 * сообщениями и отдаёт index.html + HTTP API вместо JS-моста Android.
 *
 *   java -cp build DevServer app/src/main/assets/index.html 8800
 */
public class DevServer {
    static final File root = new File(System.getProperty("java.io.tmpdir"), "devserver-" + System.nanoTime());

    static Node node(final String name, int port, final int bat) throws IOException {
        Platform pf = new Platform() {
            public File dataDir() { return new File(root, name); }
            public String deviceName() { return name; }
            public int batteryPercent() { return bat; }
            public boolean charging() { return false; }
            public boolean powerSave() { return false; }
            public void onIncoming(String c, String t, String x) { }
            public void onChanged() { }
        };
        Node n = new Node(pf, port, 0, false);
        n.start();
        return n;
    }

    static void act(Node n, Object... kv) {
        n.act(Json.stringify(Json.obj(kv)));
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    public static void main(String[] args) throws Exception {
        final File page = new File(args[0]);
        int httpPort = Integer.parseInt(args[1]);
        final Node me = node("Pixel 9", 47201, 76);
        Node b = node("Galaxy S24", 47202, 64), c = node("Redmi Note 13", 47203, 88), d = node("Galaxy A55", 47204, 41), e = node("Moto g84", 47205, 14);
        act(me, "a", "profile", "fio", "Колесников Андрей Юрьевич", "pos", "Мастер участка", "dept", "Цех №1", "phone", "+7 900 111-22-33");
        act(b, "a", "profile", "fio", "Петрова Анна Сергеевна", "pos", "Инженер-электрик", "dept", "Цех №1", "phone", "+7 900 222-33-44");
        act(c, "a", "profile", "fio", "Сидоров Олег Петрович", "pos", "Слесарь-ремонтник", "dept", "Цех №2");
        act(d, "a", "profile", "fio", "Кузнецова Мария Олеговна", "pos", "Начальник смены", "dept", "Цех №2");
        act(e, "a", "profile", "fio", "Лебедев Павел Игоревич", "pos", "Наладчик оборудования", "dept", "Цех №1");
        // топология: Я — B — C — D, Я — E (E с низким зарядом - не ретранслятор)
        act(me, "a", "connect", "addr", "127.0.0.1:47202");
        act(c, "a", "connect", "addr", "127.0.0.1:47202");
        act(d, "a", "connect", "addr", "127.0.0.1:47203");
        act(e, "a", "connect", "addr", "127.0.0.1:47201");
        // демо-фото профиля (абстрактные картинки)
        me.setAvatar(demoAvatar(new Color(214, 93, 14), new Color(250, 189, 47)));
        b.setAvatar(demoAvatar(new Color(69, 133, 136), new Color(142, 192, 124)));
        d.setAvatar(demoAvatar(new Color(177, 98, 134), new Color(211, 134, 155)));
        sleep(4000);
        // офлайн-сотрудник: появится в справочнике через синхронизацию
        Node f = node("Galaxy A35", 47206, 90);
        act(f, "a", "profile", "fio", "Морозов Игорь Николаевич", "pos", "Энергетик цеха", "dept", "Служба главного энергетика");
        act(f, "a", "connect", "addr", "127.0.0.1:47203");
        sleep(2500);
        f.stop();

        act(c, "a", "send", "chat", me.myId, "text", "Андрей Юрьевич, на линии 3 встал конвейер, мотор греется");
        sleep(400);
        act(me, "a", "send", "chat", c.myId, "text", "Понял. Сфотографируй табличку двигателя и клеммную коробку");
        sleep(400);
        File img = new File(root, "photo.jpg");
        BufferedImage bi = new BufferedImage(900, 640, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = bi.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setPaint(new GradientPaint(0, 0, new Color(58, 64, 74), 900, 640, new Color(28, 30, 36)));
        g.fillRect(0, 0, 900, 640);
        g.setColor(new Color(120, 128, 140));
        g.fillRoundRect(170, 150, 560, 340, 40, 40);
        g.setColor(new Color(90, 96, 108));
        for (int i = 0; i < 9; i++) g.fillRect(200 + i * 58, 120, 30, 400);
        g.setColor(new Color(200, 205, 212));
        g.fillRoundRect(330, 250, 240, 120, 12, 12);
        g.setColor(new Color(40, 44, 52));
        g.setFont(new Font("SansSerif", Font.BOLD, 26));
        g.drawString("АИР 132 M4", 368, 300);
        g.setFont(new Font("SansSerif", Font.PLAIN, 20));
        g.drawString("11 кВт  1450 об/мин", 352, 338);
        g.setColor(new Color(255, 120, 90));
        g.setStroke(new BasicStroke(6));
        g.drawOval(600, 380, 120, 90);
        g.dispose();
        ImageIO.write(bi, "jpg", img);
        c.sendFile(me.myId, img, "Фото 18.11 09-42.jpg", "image/jpeg");
        sleep(1500);
        act(c, "a", "send", "chat", me.myId, "text", "Подшипник со стороны вентилятора, слышен гул");

        String gid = Json.str(Json.parseObject(me.act(Json.stringify(Json.obj("a", "group", "name", "Ремонт линии 3",
                "members", Arrays.<Object>asList(b.myId, c.myId, d.myId))))), "result");
        sleep(800);
        act(d, "a", "send", "chat", gid, "text", "Линию 3 останавливаем до 11:00, Олег — на замену подшипника");
        sleep(400);
        act(b, "a", "send", "chat", gid, "text", "Отключу питание на щите ЩР-3 и повешу плакат");
        sleep(400);
        act(me, "a", "send", "chat", gid, "text", "Принято, жду отчёт с фото после замены");
        act(e, "a", "send", "chat", me.myId, "text", "Батарея садится, перешёл в экономию");
        sleep(300);
        sleep(6000);
        // сообщение офлайн-сотруднику - должно стоять в очереди
        for (Object o : Json.list(Json.parseObject(me.state(0)), "people")) {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> p = (java.util.Map<String, Object>) o;
            if ("Морозов Игорь Николаевич".equals(p.get("fio"))) {
                act(me, "a", "send", "chat", p.get("id"), "text", "Игорь Николаевич, нужен замер изоляции двигателя линии 3");
            }
        }

        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", httpPort), 16);
        http.createContext("/", new HttpHandler() {
            public void handle(HttpExchange x) throws IOException {
                String path = x.getRequestURI().getPath();
                String q = x.getRequestURI().getRawQuery();
                byte[] body;
                String type = "application/json; charset=utf-8";
                int code = 200;
                if (path.equals("/") || path.equals("/index.html")) {
                    body = Files.readAllBytes(page.toPath());
                    type = "text/html; charset=utf-8";
                } else if (path.equals("/api/state")) {
                    long rev = Long.parseLong(q.replace("rev=", ""));
                    body = me.state(rev).getBytes(StandardCharsets.UTF_8);
                } else if (path.equals("/api/messages")) {
                    body = me.messages(URLDecoder.decode(q.replace("chat=", ""), "UTF-8")).getBytes(StandardCharsets.UTF_8);
                } else if (path.equals("/api/act")) {
                    InputStream in = x.getRequestBody();
                    String js = new String(readAll(in), StandardCharsets.UTF_8);
                    body = me.act(js).getBytes(StandardCharsets.UTF_8);
                } else if (path.startsWith("/a/")) {
                    File f = me.avatarFile(path.substring(3));
                    if (f == null) {
                        code = 404;
                        body = new byte[0];
                    } else {
                        body = Files.readAllBytes(f.toPath());
                        type = "image/jpeg";
                    }
                } else if (path.startsWith("/f/")) {
                    File f = me.fileFor(path.substring(3));
                    if (f == null) {
                        code = 404;
                        body = new byte[0];
                    } else {
                        body = Files.readAllBytes(f.toPath());
                        type = me.fileMime(path.substring(3));
                    }
                } else {
                    code = 404;
                    body = new byte[0];
                }
                x.getResponseHeaders().add("Content-Type", type);
                x.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
                OutputStream o = x.getResponseBody();
                o.write(body);
                o.close();
            }
        });
        http.start();
        System.out.println("READY http://127.0.0.1:" + httpPort + "/");
    }

    static byte[] demoAvatar(Color a, Color b) throws IOException {
        BufferedImage im = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setPaint(new GradientPaint(0, 0, a, 256, 256, b));
        g.fillRect(0, 0, 256, 256);
        g.setColor(new Color(255, 255, 255, 70));
        g.fillOval(40, 120, 220, 220);
        g.setColor(new Color(0, 0, 0, 45));
        g.fillOval(-60, -40, 200, 200);
        g.dispose();
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        ImageIO.write(im, "jpg", o);
        return o.toByteArray();
    }

    static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int k;
        while ((k = in.read(buf)) > 0) b.write(buf, 0, k);
        return b.toByteArray();
    }
}
