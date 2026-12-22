package com.p2pchat.core;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;

/**
 * Формат пакетов: одна строка JSON (UTF-8) с '\n' на конце, поле "app" = APP_ID.
 *
 * Пакеты канального уровня (только между соседями, не пересылаются):
 *   hello  {id, prof, port}         - знакомство при открытии канала
 *   lping / lpong {n}               - качество канала до соседа
 *   dir    {list:[профили]}         - синхронизация справочника сотрудников
 *
 * Пакеты прикладного шлюзирования (type = "p", пересылаются ретрансляторами):
 *   {pid, src (от кого), dst (кому, "*" - всем), ttl, k (вид), ...}
 *   k = pres   - присутствие: профиль, соседи, заряд, роль ретранслятора (dst "*")
 *       msg    - сообщение (личное или групповое, может нести файл)
 *       ack    - подтверждение доставки
 *       ping / pong - сквозной пинг до устройства
 *       fget / fchunk / fnack - части файла
 * Ретранслятор уменьшает ttl на 1; при ttl = 0 пакет уничтожается.
 */
public final class Protocol {
    private Protocol() {
    }

    private static final SecureRandom RNG = new SecureRandom();

    public static byte[] encode(Map<String, Object> m) {
        Map<String, Object> out = Json.obj("app", Config.APP_ID);
        out.putAll(m);
        return (Json.stringify(out) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** Разбирает пакет. null - если он некорректен или от чужой программы. */
    public static Map<String, Object> decode(byte[] raw, int len) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw, 0, len)).toString();
            Map<String, Object> m = Json.parseObject(text);
            if (m == null || !Config.APP_ID.equals(m.get("app")) || !(m.get("type") instanceof String)) return null;
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    public static String newId() {
        byte[] b = new byte[12];
        RNG.nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    /** Убирает непечатаемые символы (защита интерфейса) и обрезает по длине. */
    public static String clean(Object value, int limit) {
        if (!(value instanceof String)) return "";
        String s = (String) value;
        StringBuilder b = new StringBuilder();
        int count = 0;
        for (int k = 0; k < s.length() && count < limit; ) {
            int cp = s.codePointAt(k);
            k += Character.charCount(cp);
            if (cp == ' ' || cp == '\n' && limit >= Config.MAX_TEXT || isPrintable(cp)) {
                b.appendCodePoint(cp);
                count++;
            }
        }
        return b.toString().trim();
    }

    private static boolean isPrintable(int cp) {
        switch (Character.getType(cp)) {
            case Character.CONTROL:
            case Character.FORMAT:
            case Character.SURROGATE:
            case Character.PRIVATE_USE:
            case Character.UNASSIGNED:
            case Character.LINE_SEPARATOR:
            case Character.PARAGRAPH_SEPARATOR:
            case Character.SPACE_SEPARATOR:
                return cp == 0x200D;    // ZWJ нужен для составных эмодзи
            default:
                return true;
        }
    }

    public static boolean validId(Object v) {
        if (!(v instanceof String)) return false;
        String s = (String) v;
        if (s.isEmpty() || s.length() > 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c == '-' || c == ':')) return false;
        }
        return true;
    }

    /** Профиль сотрудника из сети: только известные поля, очищенные. */
    public static Map<String, Object> cleanProfile(Object raw) {
        if (!(raw instanceof Map)) return null;
        @SuppressWarnings("unchecked")
        Map<String, Object> p = (Map<String, Object>) raw;
        if (!validId(p.get("id"))) return null;
        String fio = clean(p.get("fio"), Config.MAX_FIELD);
        if (fio.isEmpty()) return null;
        Map<String, Object> out = Json.obj("id", p.get("id"), "fio", fio,
                "pos", clean(p.get("pos"), Config.MAX_FIELD),
                "dept", clean(p.get("dept"), Config.MAX_FIELD),
                "phone", clean(p.get("phone"), 32),
                "dev", clean(p.get("dev"), Config.MAX_FIELD),
                "upd", Json.num(p, "upd", 0));
        if (Avatars.validHash(p.get("ava"))) out.put("ava", p.get("ava"));     // хэш фото профиля
        return out;
    }
}
