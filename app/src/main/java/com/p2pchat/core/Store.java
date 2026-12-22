package com.p2pchat.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * Локальное хранилище: JSON-файлы в каталоге приложения, запись атомарная
 * (во временный файл, затем переименование), так что обрыв питания не
 * портит данные. Содержимое: profile.json, people.json (справочник),
 * chats.json (история + очередь отправки), files.json (передачи файлов).
 */
public final class Store {
    private final File dir;

    public Store(File dir) {
        this.dir = dir;
        dir.mkdirs();
    }

    public File dir() {
        return dir;
    }

    public File filesDir() {
        File f = new File(dir, "files");
        f.mkdirs();
        return f;
    }

    public Map<String, Object> load(String name) {
        File f = new File(dir, name);
        if (!f.exists()) return null;
        try {
            return Json.parseObject(new String(readAll(f), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return null;
        }
    }

    public void save(String name, Map<String, Object> data) {
        File tmp = new File(dir, name + ".tmp");
        FileOutputStream o = null;
        try {
            o = new FileOutputStream(tmp);
            o.write(Json.stringify(data).getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
            o.close();
            o = null;
            File dst = new File(dir, name);
            if (!tmp.renameTo(dst)) {
                dst.delete();
                tmp.renameTo(dst);
            }
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            if (o != null) {
                try {
                    o.close();
                } catch (IOException ignored) {
                    // уже закрыт
                }
            }
        }
    }

    public static byte[] readAll(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toByteArray();
        } finally {
            in.close();
        }
    }

    public static String sha256(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            InputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            } finally {
                in.close();
            }
            StringBuilder s = new StringBuilder();
            for (byte x : md.digest()) s.append(String.format("%02x", x & 0xff));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    /** Имя файла без опасных символов. */
    public static String safeName(String name) {
        String n = Protocol.clean(name, 100).replaceAll("[\\\\/:*?\"<>|]", "_");
        if (n.isEmpty() || n.startsWith(".")) n = "file" + n;
        return n;
    }
}
