package com.p2pchat.core;

/** Константы протокола и интервалы работы. */
public final class Config {
    private Config() {
    }

    /** Метка протокола v2 (ретрансляция, файлы). С v1 несовместим. */
    public static final String APP_ID = "p2pchat-v2";
    public static final int DISCOVERY_PORT = 45454;     // UDP: поиск соседей в Wi-Fi сети
    public static final int TCP_PORT = 45455;           // TCP: каналы между соседями

    public static final int MAX_LINE = 96 * 1024;       // максимум одного пакета (байт)
    public static final int MAX_TEXT = 4000;
    public static final int MAX_FIELD = 80;             // ФИО, должность, отдел...
    public static final int TTL = 8;                    // максимум ретрансляций пакета

    // --- файлы ---
    public static final int CHUNK = 32 * 1024;          // размер части файла
    public static final int WINDOW = 8;                 // частей "в полёте" (eco: 3)
    public static final long MAX_FILE = 100L * 1024 * 1024;
    public static final long CHUNK_TIMEOUT_MS = 8000;   // часть не пришла - запросить снова

    // --- интервалы: обычный режим / энергосбережение (мс) ---
    public static final long SCAN_MS = 10000, SCAN_ECO_MS = 60000;
    public static final long PRESENCE_MS = 10000, PRESENCE_ECO_MS = 30000;
    public static final long LINK_PING_MS = 5000, LINK_PING_ECO_MS = 20000;
    public static final long PING_MS = 15000, PING_ECO_MS = 60000;
    public static final long RESEND_MS = 20000;          // повтор неподтверждённого сообщения
    public static final long LINK_TIMEOUT_MS = 45000;    // молчащий канал считаем оборванным
    public static final long RELAY_QUEUE_TTL_MS = 24L * 3600 * 1000;
    public static final int RELAY_QUEUE_MAX = 500;

    public static final int ECO_BATTERY = 20;           // % - ниже включается энергосбережение
    public static final int HISTORY = 500;              // сообщений на чат в истории
}
