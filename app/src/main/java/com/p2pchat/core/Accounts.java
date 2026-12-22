package com.p2pchat.core;

import java.io.File;
import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Учётные записи сотрудников на этом телефоне.
 *
 * У каждой записи - свой каталог данных (accounts/<id>: история, справочник,
 * файлы) и свой сетевой идентификатор. Пароль не хранится: только соль и
 * хэш PBKDF2-HMAC-SHA256 (60 000 итераций). Реестр - accounts.json.
 *
 * Выход из аккаунта: узел останавливается, данные остаются на телефоне.
 * Удаление: каталог аккаунта стирается целиком, сеть получает уведомление
 * (Node.goodbye), и коллеги убирают сотрудника из справочника.
 */
public final class Accounts {
    private static final int ITERATIONS = 60000;

    private final File root;
    private final Store store;
    private final List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
    private String current;

    public Accounts(File root) {
        this.root = root;
        this.store = new Store(root);
        Map<String, Object> d = store.load("accounts.json");
        for (Object o : Json.list(d, "list")) {
            if (o instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) o;
                if (Protocol.validId(m.get("id"))) list.add(m);
            }
        }
        current = Json.str(d, "current");
        if (find(current) == null) current = null;
        migrate();
    }

    /** Данные версии 3.x (каталог data) превращаются в первую учётную запись (без пароля). */
    private void migrate() {
        File legacy = new File(root, "data");
        Map<String, Object> st = new Store(legacy).load("settings.json");
        String id = Json.str(st, "id");
        if (!legacy.isDirectory() || !Protocol.validId(id) || find(id) != null) return;
        File dst = dir(id);
        dst.getParentFile().mkdirs();
        if (!legacy.renameTo(dst)) return;
        Map<String, Object> p = Json.map(st, "profile");
        list.add(Json.obj("id", id, "fio", Json.str(p, "fio") == null ? "" : Json.str(p, "fio"),
                "pos", Json.str(p, "pos") == null ? "" : Json.str(p, "pos"), "created", System.currentTimeMillis()));
        if (current == null) current = id;
        save();
    }

    private Map<String, Object> find(String id) {
        if (id == null) return null;
        for (Map<String, Object> m : list) if (id.equals(m.get("id"))) return m;
        return null;
    }

    private void save() {
        store.save("accounts.json", Json.obj("current", current, "list", new ArrayList<Object>(list)));
    }

    public File dir(String id) {
        return new File(new File(root, "accounts"), id);
    }

    public synchronized String current() {
        return current;
    }

    public synchronized File currentDir() {
        return current == null ? null : dir(current);
    }

    /** Список для экрана входа (без хэшей). Записи без профиля (брошенная регистрация) не показываем. */
    public synchronized List<Object> listJson() {
        List<Object> out = new ArrayList<Object>();
        for (Map<String, Object> m : list) {
            String fio = Json.str(m, "fio");
            if (fio == null || fio.isEmpty()) continue;
            String id = (String) m.get("id");
            out.add(Json.obj("id", id, "fio", fio, "pos", Json.str(m, "pos"),
                    "password", m.get("hash") != null, "ava", avatarHash(id)));
        }
        return out;
    }

    /** Новая учётная запись: профиль и пароль. Возвращает id или null (ошибка в errors[0]). */
    public synchronized String create(Map<String, Object> prof, String password, String[] errors) {
        String fio = Protocol.clean(prof.get("fio"), Config.MAX_FIELD);
        String pos = Protocol.clean(prof.get("pos"), Config.MAX_FIELD);
        if (fio.isEmpty() || pos.isEmpty()) {
            errors[0] = "Укажите ФИО и должность";
            return null;
        }
        if (password == null || password.length() < 4) {
            errors[0] = "Пароль - не короче 4 символов";
            return null;
        }
        String id = Protocol.newId();
        new Store(dir(id)).save("settings.json", Json.obj("id", id, "profile", Json.obj(
                "fio", fio, "pos", pos,
                "dept", Protocol.clean(prof.get("dept"), Config.MAX_FIELD),
                "phone", Protocol.clean(prof.get("phone"), 32),
                "upd", System.currentTimeMillis())));
        Map<String, Object> m = Json.obj("id", id, "fio", fio, "pos", pos, "created", System.currentTimeMillis());
        setHash(m, password);
        list.add(m);
        current = id;
        save();
        return id;
    }

    public synchronized boolean login(String id, String password) {
        Map<String, Object> m = find(id);
        if (m == null || !check(m, password)) return false;
        current = id;
        save();
        return true;
    }

    public synchronized void logout() {
        current = null;
        save();
    }

    /** Проверить пароль (для удаления аккаунта). Без пароля - всегда верно. */
    public synchronized boolean verify(String id, String password) {
        Map<String, Object> m = find(id);
        return m != null && check(m, password);
    }

    public synchronized boolean hasPassword(String id) {
        Map<String, Object> m = find(id);
        return m != null && m.get("hash") != null;
    }

    public synchronized boolean setPassword(String id, String old, String password) {
        Map<String, Object> m = find(id);
        if (m == null || !check(m, old) || password == null || password.length() < 4) return false;
        setHash(m, password);
        save();
        return true;
    }

    public synchronized void delete(String id) {
        Iterator<Map<String, Object>> it = list.iterator();
        while (it.hasNext()) if (id.equals(it.next().get("id"))) it.remove();
        deleteTree(dir(id));
        if (id.equals(current)) current = null;
        save();
    }

    /** Обновить имя и должность в списке входа (после правки профиля). */
    public synchronized void updateInfo(String id, String fio, String pos) {
        Map<String, Object> m = find(id);
        if (m == null) return;
        m.put("fio", fio == null ? "" : fio);
        m.put("pos", pos == null ? "" : pos);
        save();
    }

    /** Фото профиля аккаунта - для экрана входа (узел может быть не запущен). */
    public synchronized File avatarFile(String id) {
        String h = avatarHash(id);
        if (h == null) return null;
        File f = new File(new File(dir(id), "avatars"), id + "_" + h + ".jpg");
        return f.isFile() ? f : null;
    }

    private String avatarHash(String id) {
        Map<String, Object> st = new Store(dir(id)).load("settings.json");
        String h = Json.str(Json.map(st, "profile"), "ava");
        return Avatars.validHash(h) ? h : null;
    }

    // ================================================================ пароли
    private static void setHash(Map<String, Object> m, String password) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        m.put("salt", Base64.getEncoder().encodeToString(salt));
        m.put("hash", Base64.getEncoder().encodeToString(pbkdf2(password, salt)));
    }

    private static boolean check(Map<String, Object> m, String password) {
        String hash = Json.str(m, "hash");
        if (hash == null) return true;                    // перенесённая запись без пароля
        if (password == null) return false;
        byte[] want = Base64.getDecoder().decode(hash);
        byte[] got = pbkdf2(password, Base64.getDecoder().decode(Json.str(m, "salt")));
        return java.security.MessageDigest.isEqual(want, got);   // сравнение без утечки по времени
    }

    private static byte[] pbkdf2(String password, byte[] salt) {
        try {
            KeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteTree(File f) {
        File[] l = f.listFiles();
        if (l != null) for (File x : l) deleteTree(x);
        f.delete();
    }
}
