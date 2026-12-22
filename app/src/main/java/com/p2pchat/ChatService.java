package com.p2pchat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.p2pchat.core.Accounts;
import com.p2pchat.core.Config;
import com.p2pchat.core.Node;
import com.p2pchat.core.Platform;

import java.io.File;
import java.io.IOException;

/**
 * Фоновая служба (Foreground Service, тип connectedDevice): держит сетевой
 * узел, поэтому сообщения принимаются и пересылаются при заблокированном
 * экране и закрытом приложении. Показывает постоянное уведомление
 * («В сети: N») и уведомления о новых сообщениях.
 *
 * Энергосбережение: при низком заряде узел сам переходит в экономный режим
 * (реже сканирует сеть, не ретранслирует), а служба отпускает WakeLock.
 */
public class ChatService extends Service implements Platform {
    static final String CH_SERVICE = "service", CH_MSG = "messages";
    static final int ID_ONGOING = 1;
    static final String LAN = "android.permission.ACCESS_LOCAL_NETWORK";

    static volatile Node node;
    private static Accounts accounts;
    private Node myNode;              // узел, запущенный этим экземпляром службы
    private File myDir;
    static volatile boolean uiVisible;
    static volatile String uiChat;

    private NotificationManager nm;
    private PowerManager pm;
    private PowerManager.WakeLock wake;
    private WifiManager.MulticastLock multicast;
    private Handler main;
    private volatile int bat = -1;
    private volatile boolean charging;
    private boolean updatePosted;
    private BroadcastReceiver batteryRx;

    static void start(Context c) {
        Intent i = new Intent(c, ChatService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, ChatService.class));
    }

    /** Учётные записи сотрудников на телефоне (одна общая копия на процесс). */
    static synchronized Accounts accounts(Context c) {
        if (accounts == null) accounts = new Accounts(c.getApplicationContext().getFilesDir());
        return accounts;
    }

    /** Остановить узел (выход из аккаунта / удаление) и службу. */
    static void stopNode(Context c) {
        Node n = node;
        node = null;
        if (n != null) n.stop();
        stop(c);
    }

    static boolean lanGranted(Context c) {
        return Build.VERSION.SDK_INT < 37 || c.checkSelfPermission(LAN) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        main = new Handler(Looper.getMainLooper());
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        pm = (PowerManager) getSystemService(POWER_SERVICE);
        createChannels();
        goForeground("Запуск…");
        if (!lanGranted(this) || accounts(this).current() == null) {   // нет доступа к сети или никто не вошёл
            stopSelf();
            return;
        }

        batteryRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (Intent.ACTION_BATTERY_CHANGED.equals(i.getAction())) readBattery(i);
                onChanged();
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        f.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        Intent sticky = Build.VERSION.SDK_INT >= 33
                ? registerReceiver(batteryRx, f, Context.RECEIVER_NOT_EXPORTED)
                : registerReceiver(batteryRx, f);
        if (sticky != null) readBattery(sticky);

        // без MulticastLock многие телефоны отбрасывают UDP broadcast (поиск соседей)
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            multicast = wifi.createMulticastLock("p2pchat");
            multicast.setReferenceCounted(false);
            multicast.acquire();
        }
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "p2pchat:node");
        wake.setReferenceCounted(false);

        startNode();
    }

    /** Запустить узел текущего аккаунта (если ещё не запущен). */
    private void startNode() {
        if (node != null || wake == null) return;
        myDir = accounts(this).currentDir();
        if (myDir == null || !lanGranted(this)) return;
        final Node n = new Node(this, Config.TCP_PORT, Config.DISCOVERY_PORT, true);
        node = n;
        myNode = n;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    n.start();
                    n.setUiVisible(uiVisible);
                } catch (IOException e) {
                    node = null;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            stopSelf();
                        }
                    });
                }
                onChanged();
            }
        }, "node-start").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startNode();              // повторный вход после выхода, пока служба ещё жива
        return START_STICKY;      // система перезапустит службу, если выгрузит её
    }

    @Override
    public void onDestroy() {
        Node n = myNode;
        if (node == n) node = null;
        if (n != null) n.stop();
        if (batteryRx != null) unregisterReceiver(batteryRx);
        if (multicast != null && multicast.isHeld()) multicast.release();
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ============================================================ уведомления
    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel s = new NotificationChannel(CH_SERVICE, "Работа в фоне", NotificationManager.IMPORTANCE_LOW);
        s.setDescription("Постоянное уведомление: приложение принимает и пересылает сообщения");
        s.setShowBadge(false);
        NotificationChannel m = new NotificationChannel(CH_MSG, "Сообщения", NotificationManager.IMPORTANCE_HIGH);
        m.setDescription("Новые личные и групповые сообщения");
        nm.createNotificationChannel(s);
        nm.createNotificationChannel(m);
    }

    private PendingIntent openApp(String chat, int code) {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (chat != null) i.putExtra("chat", chat);
        return PendingIntent.getActivity(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @SuppressWarnings("deprecation")
    private Notification.Builder builder(String channel) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, channel) : new Notification.Builder(this);
    }

    private Notification ongoing(String text) {
        return builder(CH_SERVICE)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("P2P-чат работает")
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(openApp(null, 0))
                .build();
    }

    private void goForeground(String text) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID_ONGOING, ongoing(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(ID_ONGOING, ongoing(text));
        }
    }

    /** Обновить постоянное уведомление и WakeLock (не чаще раза в 2 с). */
    private void refresh() {
        Node n = node;
        if (n == null) return;
        nm.notify(ID_ONGOING, ongoing(n.summary()));
        // в режиме энергосбережения не держим процессор - узел работает реже
        boolean ecoOn = n.ecoActive();
        if (ecoOn && wake.isHeld()) wake.release();
        if (!ecoOn && !wake.isHeld()) wake.acquire();
    }

    // ================================================================= Platform
    @Override
    public File dataDir() {
        return myDir != null ? myDir : accounts(this).currentDir();   // каталог текущего аккаунта
    }

    @Override
    public String deviceName() {
        return Build.MANUFACTURER + " " + Build.MODEL;
    }

    private void readBattery(Intent i) {
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) bat = level * 100 / scale;
        int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        charging = plugged != 0;
    }

    @Override
    public int batteryPercent() {
        return bat;
    }

    @Override
    public boolean charging() {
        return charging;
    }

    @Override
    public boolean powerSave() {
        return pm != null && pm.isPowerSaveMode();
    }

    @Override
    public void onIncoming(final String chatId, final String title, final String text) {
        if (uiVisible && chatId.equals(uiChat)) return;          // чат и так открыт
        main.post(new Runnable() {
            @Override
            public void run() {
                Notification n = builder(CH_MSG)
                        .setSmallIcon(android.R.drawable.stat_notify_chat)
                        .setContentTitle(title)
                        .setContentText(text)
                        .setStyle(new Notification.BigTextStyle().bigText(text))
                        .setAutoCancel(true)
                        .setCategory(Notification.CATEGORY_MESSAGE)
                        .setContentIntent(openApp(chatId, chatId.hashCode()))
                        .build();
                try {
                    nm.notify(chatId.hashCode(), n);
                } catch (SecurityException ignored) {
                    // нет разрешения на уведомления
                }
            }
        });
    }

    @Override
    public void onChanged() {
        if (main == null) return;
        synchronized (this) {
            if (updatePosted) return;
            updatePosted = true;
        }
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                synchronized (ChatService.this) {
                    updatePosted = false;
                }
                refresh();
            }
        }, 2000);
    }

    /** Снять уведомление о сообщениях открытого чата. */
    static void clearNotification(Context c, String chatId) {
        if (chatId == null) return;
        NotificationManager m = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        m.cancel(chatId.hashCode());
    }
}
