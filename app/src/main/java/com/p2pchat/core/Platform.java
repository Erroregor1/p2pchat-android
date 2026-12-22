package com.p2pchat.core;

import java.io.File;

/** То, что ядру даёт платформа (Android или тестовая JVM). */
public interface Platform {
    /** Каталог для данных: профиль, история, справочник, файлы. */
    File dataDir();

    /** Имя устройства (модель телефона). */
    String deviceName();

    /** Заряд батареи 0..100, -1 - неизвестно. */
    int batteryPercent();

    boolean charging();

    /** Включён ли системный режим энергосбережения. */
    boolean powerSave();

    /** Новое входящее сообщение (для уведомления). Вызывается под блокировкой ядра - не блокировать. */
    void onIncoming(String chatId, String title, String text);

    /** Состояние изменилось (обновить постоянное уведомление и т.п.). Не блокировать. */
    void onChanged();
}
