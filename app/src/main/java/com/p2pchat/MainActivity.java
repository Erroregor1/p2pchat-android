package com.p2pchat;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.graphics.drawable.ColorDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.p2pchat.core.Accounts;
import com.p2pchat.core.Json;
import com.p2pchat.core.Node;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Экран приложения: WebView со страницей интерфейса (assets/index.html),
 * которая общается с узлом через JS-мост window.Android. Сам узел живёт в
 * ChatService и работает, даже когда экран закрыт.
 *
 * Страница и файлы отдаются с виртуального адреса https://p2p.local/
 * (перехват запросов WebView): так фото из чата показываются прямо в ленте,
 * а доступ WebView к файловой системе остаётся выключенным.
 */
public class MainActivity extends Activity {
    private static final int BG_DARK = 0xFF282828, BG_LIGHT = 0xFFFDF6E3;   // gruvbox / Solarized Light
    private int bg = BG_DARK;
    private FrameLayout root;
    private static final String ORIGIN = "https://p2p.local/";
    private static final int REQ_PERMS = 1, REQ_FILE = 2, REQ_PHOTO = 3, REQ_AVA_GALLERY = 4, REQ_AVA_CAMERA = 5;
    private static final String NOTIF = "android.permission.POST_NOTIFICATIONS";

    private WebView web;
    private Handler main;
    private String pendingChat;           // в какой чат отправить выбранный файл / снимок
    private File pendingPhoto;
    private Object backCallback;          // OnBackInvokedCallback (API 33+)
    private boolean backEnabled;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        setTheme(android.R.style.Theme_Material_NoActionBar);
        super.onCreate(savedInstanceState);
        main = new Handler(Looper.getMainLooper());
        if (savedInstanceState != null) {
            pendingChat = savedInstanceState.getString("pendingChat");
            String ph = savedInstanceState.getString("pendingPhoto");
            if (ph != null) pendingPhoto = new File(ph);
        }

        bg = getSharedPreferences("p2pchat", MODE_PRIVATE).getBoolean("dark", true) ? BG_DARK : BG_LIGHT;
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(bg));

        web = new WebView(this);
        web.setBackgroundColor(bg);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setDomStorageEnabled(true);            // localStorage: выбранная тема
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;            // никаких переходов: мост доступен только нашей странице
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                return serve(req.getUrl());
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        web.loadUrl(ORIGIN + "index.html");

        root = new FrameLayout(this);
        root.setBackgroundColor(bg);
        root.addView(web);
        setContentView(root);
        applyEdgeToEdge(w, root);
        applyTheme(bg == BG_DARK);

        askPermissions();
        handleIntent(getIntent());
    }

    // ================================================== отдача страницы и файлов
    private WebResourceResponse serve(Uri u) {
        if (u == null || !"p2p.local".equals(u.getHost())) return blocked();
        String path = u.getPath() == null ? "" : u.getPath();
        try {
            if (path.equals("/index.html")) {
                return new WebResourceResponse("text/html", "utf-8", getAssets().open("index.html"));
            }
            if (path.startsWith("/a/") || path.startsWith("/acc/")) {      // фото профиля
                String id = path.substring(path.indexOf('/', 1) + 1);
                Node n = ChatService.node;
                File f = path.startsWith("/a/") && n != null ? n.avatarFile(id)
                        : ChatService.accounts(this).avatarFile(id);
                if (f != null) return new WebResourceResponse("image/jpeg", null, new FileInputStream(f));
            }
            if (path.startsWith("/f/")) {
                Node n = ChatService.node;
                String fid = path.substring(3);
                File f = n == null ? null : n.fileFor(fid);
                if (f != null && f.isFile()) {
                    String mime = n.fileMime(fid);
                    return new WebResourceResponse(mime == null || mime.isEmpty() ? "application/octet-stream" : mime, null, new FileInputStream(f));
                }
            }
        } catch (IOException ignored) {
            // нет файла
        }
        return blocked();
    }

    private static WebResourceResponse blocked() {
        WebResourceResponse r = new WebResourceResponse("text/plain", "utf-8", null);
        r.setStatusCodeAndReasonPhrase(404, "Not Found");
        return r;
    }

    // ================================================================= тема
    /** Цвет окна и значков системных панелей под тему страницы. */
    @SuppressWarnings("deprecation")
    private void applyTheme(boolean dark) {
        bg = dark ? BG_DARK : BG_LIGHT;
        getSharedPreferences("p2pchat", MODE_PRIVATE).edit().putBoolean("dark", dark).apply();
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(bg));
        if (root != null) root.setBackgroundColor(bg);
        web.setBackgroundColor(bg);
        if (Build.VERSION.SDK_INT < 35) {
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(dark ? 0 : light, light);   // тёмные значки на светлой теме
            }
        } else {
            int f = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            View d = w.getDecorView();
            d.setSystemUiVisibility(dark ? d.getSystemUiVisibility() & ~f : d.getSystemUiVisibility() | f);
        }
    }

    // ========================================================== отступы, «Назад»
    private void applyEdgeToEdge(Window w, View root) {
        if (Build.VERSION.SDK_INT < 30) return;
        w.setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            }
        });
    }

    /** Страница сообщает, открыт ли вложенный экран (чат, карточка) - тогда «Назад» закрывает его. */
    private void setBack(boolean enabled) {
        backEnabled = enabled;
        if (Build.VERSION.SDK_INT < 33) return;
        // Android 13+: системный «Назад» через OnBackInvokedDispatcher (onBackPressed на 16+ не вызывается)
        if (enabled && backCallback == null) {
            android.window.OnBackInvokedCallback cb = new android.window.OnBackInvokedCallback() {
                @Override
                public void onBackInvoked() {
                    web.evaluateJavascript("window.goBack&&goBack()", null);
                }
            };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
            backCallback = cb;
        } else if (!enabled && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) backCallback);
            backCallback = null;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (backEnabled) web.evaluateJavascript("window.goBack&&goBack()", null);
        else moveTaskToBack(true);     // свернуть: служба продолжает принимать сообщения
    }

    // ============================================================= разрешения
    private void askPermissions() {
        if (ChatService.accounts(this).current() == null) return;     // сначала вход или регистрация
        List<String> need = new ArrayList<String>();
        if (!ChatService.lanGranted(this)) need.add(ChatService.LAN);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(NOTIF) != PackageManager.PERMISSION_GRANTED
                && !getSharedPreferences("p2pchat", MODE_PRIVATE).getBoolean("notif_asked", false)) {
            need.add(NOTIF);
            getSharedPreferences("p2pchat", MODE_PRIVATE).edit().putBoolean("notif_asked", true).apply();
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        if (ChatService.lanGranted(this)) ChatService.start(this);
    }

    private void onGrantClicked() {
        if (ChatService.lanGranted(this)) {
            ChatService.start(this);
        } else if (shouldShowRequestPermissionRationale(ChatService.LAN)
                || !getSharedPreferences("p2pchat", MODE_PRIVATE).getBoolean("lan_asked", false)) {
            getSharedPreferences("p2pchat", MODE_PRIVATE).edit().putBoolean("lan_asked", true).apply();
            requestPermissions(new String[]{ChatService.LAN}, REQ_PERMS);
        } else {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        getSharedPreferences("p2pchat", MODE_PRIVATE).edit().putBoolean("lan_asked", true).apply();
        if (ChatService.lanGranted(this)) ChatService.start(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ChatService.uiVisible = true;
        Node n = ChatService.node;
        if (n != null) n.setUiVisible(true);
        if (n == null && ChatService.lanGranted(this) && ChatService.accounts(this).current() != null) {
            ChatService.start(this);                       // вернулись из настроек
        }
        ChatService.clearNotification(this, ChatService.uiChat);
    }

    @Override
    protected void onPause() {
        ChatService.uiVisible = false;
        Node n = ChatService.node;
        if (n != null) n.setUiVisible(false);
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("pendingChat", pendingChat);
        if (pendingPhoto != null) out.putString("pendingPhoto", pendingPhoto.getAbsolutePath());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    /** Нажали на уведомление - открыть нужный чат. */
    private void handleIntent(Intent i) {
        final String chat = i == null ? null : i.getStringExtra("chat");
        if (chat == null || !chat.matches("[0-9a-z:]{1,64}")) return;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript("window.openChat&&openChat('" + chat + "')", null);
            }
        }, 600);
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }

    // ============================================================ файлы и фото
    private void pickFile(String chat) {
        pendingChat = chat;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_FILE);
        } catch (ActivityNotFoundException e) {
            toast("Нет приложения для выбора файлов");
        }
    }

    private void takePhoto(String chat) {
        pendingChat = chat;
        pendingPhoto = new File(FilesProvider.camDir(this), "photo_" + System.currentTimeMillis() + ".jpg");
        Uri uri = FilesProvider.camUri(pendingPhoto.getName());
        Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        i.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        i.setClipData(ClipData.newRawUri("photo", uri));
        i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PHOTO);
        } catch (ActivityNotFoundException e) {
            toast("Камера недоступна");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, final Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        final String chat = pendingChat;
        if (resultCode != RESULT_OK) return;
        if (chat == null && requestCode != REQ_AVA_GALLERY && requestCode != REQ_AVA_CAMERA) return;
        if (requestCode == REQ_FILE && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            background(new Runnable() {
                @Override
                public void run() {
                    sendPicked(chat, uri);
                }
            });
        } else if (requestCode == REQ_AVA_GALLERY && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            background(new Runnable() {
                @Override
                public void run() {
                    setAvatarFrom(uri, null);
                }
            });
        } else if (requestCode == REQ_AVA_CAMERA && pendingPhoto != null) {
            final File photo = pendingPhoto;
            background(new Runnable() {
                @Override
                public void run() {
                    setAvatarFrom(null, photo);
                }
            });
        } else if (requestCode == REQ_PHOTO && pendingPhoto != null) {
            final File photo = pendingPhoto;
            background(new Runnable() {
                @Override
                public void run() {
                    sendPhoto(chat, photo);
                }
            });
        }
    }

    private void sendPicked(String chat, Uri uri) {
        Node n = ChatService.node;
        if (n == null) return;
        ContentResolver cr = getContentResolver();
        String name = "file";
        Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
        if (c != null) {
            if (c.moveToFirst() && c.getString(0) != null) name = c.getString(0);
            c.close();
        }
        File dir = new File(ChatService.accounts(this).currentDir(), "out");
        dir.mkdirs();
        File dst = new File(dir, System.currentTimeMillis() + "_" + name.replaceAll("[\\\\/:*?\"<>|]", "_"));
        try {
            InputStream in = cr.openInputStream(uri);
            if (in == null) throw new IOException("no stream");
            copy(in, new FileOutputStream(dst));
        } catch (IOException e) {
            toast("Не удалось прочитать файл");
            return;
        }
        if (n.sendFile(chat, dst, name, cr.getType(uri)) == null) toast("Файл слишком большой (максимум 100 МБ)");
    }

    /** Снимок уменьшаем до 2048 px и поворачиваем по EXIF - передача в 5-10 раз быстрее. */
    private void sendPhoto(String chat, File photo) {
        Node n = ChatService.node;
        if (n == null || !photo.isFile() || photo.length() == 0) return;
        File out = photo;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(photo.getAbsolutePath(), o);
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 2048) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            Bitmap b = BitmapFactory.decodeFile(photo.getAbsolutePath(), o);
            if (b != null) {
                float k = 2048f / Math.max(b.getWidth(), b.getHeight());
                Matrix m = new Matrix();
                if (k < 1) m.postScale(k, k);
                int rot = new ExifInterface(photo.getAbsolutePath())
                        .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (rot == ExifInterface.ORIENTATION_ROTATE_90) m.postRotate(90);
                else if (rot == ExifInterface.ORIENTATION_ROTATE_180) m.postRotate(180);
                else if (rot == ExifInterface.ORIENTATION_ROTATE_270) m.postRotate(270);
                Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                File dir = new File(ChatService.accounts(this).currentDir(), "out");
                dir.mkdirs();
                out = new File(dir, photo.getName());
                FileOutputStream fo = new FileOutputStream(out);
                r.compress(Bitmap.CompressFormat.JPEG, 85, fo);
                fo.close();
                photo.delete();
            }
        } catch (IOException | RuntimeException e) {
            out = photo;            // не вышло уменьшить - шлём как есть
        }
        n.sendFile(chat, out, "Фото " + new java.text.SimpleDateFormat("dd.MM HH-mm", java.util.Locale.ROOT)
                .format(new java.util.Date()) + ".jpg", "image/jpeg");
    }

    // ============================================================ фото профиля
    private void pickAvatar(String mode) {
        pendingChat = null;
        try {
            if ("camera".equals(mode)) {
                pendingPhoto = new File(FilesProvider.camDir(this), "avatar_" + System.currentTimeMillis() + ".jpg");
                Uri uri = FilesProvider.camUri(pendingPhoto.getName());
                Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                i.putExtra(MediaStore.EXTRA_OUTPUT, uri);
                i.putExtra("android.intent.extras.CAMERA_FACING", 1);      // фронтальная, если камера понимает
                i.setClipData(ClipData.newRawUri("photo", uri));
                i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(i, REQ_AVA_CAMERA);
            } else {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                startActivityForResult(i, REQ_AVA_GALLERY);
            }
        } catch (ActivityNotFoundException e) {
            toast("Нет подходящего приложения");
        }
    }

    /** Квадрат из центра снимка, 256x256, JPEG: около 15-25 КБ - быстро расходится по сети. */
    private void setAvatarFrom(Uri uri, File file) {
        Node n = ChatService.node;
        if (n == null) return;
        try {
            File src = file;
            if (uri != null) {                              // копия из галереи - чтобы прочитать EXIF
                src = new File(FilesProvider.camDir(this), "ava_src.jpg");
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new IOException("no stream");
                copy(in, new FileOutputStream(src));
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(src.getAbsolutePath(), o);
            int sample = 1;
            while (Math.min(o.outWidth, o.outHeight) / (sample * 2) >= 512) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            Bitmap b = BitmapFactory.decodeFile(src.getAbsolutePath(), o);
            if (b == null) throw new IOException("not an image");
            int side = Math.min(b.getWidth(), b.getHeight());
            Matrix m = new Matrix();
            m.postScale(256f / side, 256f / side);
            int rot = 0;
            try {
                int or = new ExifInterface(src.getAbsolutePath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
                rot = or == ExifInterface.ORIENTATION_ROTATE_90 ? 90 : or == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                        : or == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
            } catch (IOException ignored) {
                // без EXIF
            }
            if (rot != 0) m.postRotate(rot);
            Bitmap sq = Bitmap.createBitmap(b, (b.getWidth() - side) / 2, (b.getHeight() - side) / 2, side, side, m, true);
            byte[] jpeg = null;
            for (int q = 85; q >= 50; q -= 10) {            // уложиться в 60 КБ
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                sq.compress(Bitmap.CompressFormat.JPEG, q, out);
                jpeg = out.toByteArray();
                if (jpeg.length <= 60 * 1024) break;
            }
            src.delete();
            toast(n.setAvatar(jpeg) ? "Фото профиля обновлено" : "Не удалось поставить фото");
        } catch (IOException | RuntimeException e) {
            toast("Не удалось открыть изображение");
        }
    }

    private void openFile(String fid) {
        Node n = ChatService.node;
        File f = n == null ? null : n.fileFor(fid);
        if (f == null) return;
        Intent i = new Intent(Intent.ACTION_VIEW);
        String mime = n.fileMime(fid);
        String fname = n.fileName(fid);
        Uri uri = FilesProvider.fileUri(fid, fname == null ? f.getName() : fname);
        i.setDataAndType(uri, mime == null || mime.isEmpty() ? "*/*" : mime);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(i, "Открыть"));
        } catch (ActivityNotFoundException e) {
            toast("Нет приложения для этого файла");
        }
    }

    private void saveFile(final String fid) {
        final Node n = ChatService.node;
        final File f = n == null ? null : n.fileFor(fid);
        if (f == null) return;
        background(new Runnable() {
            @Override
            public void run() {
                String name = n.fileName(fid);
                if (name == null) name = f.getName();
                try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        ContentValues v = new ContentValues();
                        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                        String mime = n.fileMime(fid);
                        if (mime != null && !mime.isEmpty()) v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/P2P-chat");
                        Uri dst = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                        if (dst == null) throw new IOException("insert");
                        copy(new FileInputStream(f), getContentResolver().openOutputStream(dst));
                        toast("Сохранено: Загрузки/P2P-chat/" + name);
                    } else {
                        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                        if (dir == null) throw new IOException("no dir");
                        dir.mkdirs();
                        copy(new FileInputStream(f), new FileOutputStream(new File(dir, name)));
                        toast("Сохранено: " + dir.getAbsolutePath());
                    }
                } catch (IOException e) {
                    toast("Не удалось сохранить");
                }
            }
        });
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        if (out == null) throw new IOException("no output");
        try {
            byte[] buf = new byte[65536];
            int k;
            while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
        } finally {
            in.close();
            out.close();
        }
    }

    private void background(Runnable r) {
        new Thread(r, "io").start();
    }

    private void toast(final String text) {
        main.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, text, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void ui(Runnable r) {
        main.post(r);
    }

    // ================================================================ JS-мост
    /** Методы, доступные странице как window.Android.*. */
    final class Bridge {
        @JavascriptInterface
        public String state(String since) {
            Accounts acc = ChatService.accounts(MainActivity.this);
            if (acc.current() == null) {                     // никто не вошёл - экран входа
                return Json.stringify(Json.obj("rev", -1L, "auth", true, "accounts", acc.listJson()));
            }
            Node n = ChatService.node;
            if (n == null) {
                boolean lan = ChatService.lanGranted(MainActivity.this);
                return Json.stringify(Json.obj("rev", -1L, "noperm", !lan, "starting", lan));
            }
            long rev;
            try {
                rev = Long.parseLong(since);
            } catch (NumberFormatException e) {
                rev = 0;
            }
            return n.state(rev);
        }

        @JavascriptInterface
        public String messages(String chat) {
            Node n = ChatService.node;
            return n == null ? "{}" : n.messages(chat);
        }

        @JavascriptInterface
        public String act(String json) {
            Node n = ChatService.node;
            if (json == null || json.length() > 20000) return "{\"ok\":false}";
            if (json.contains("\"a\":\"open\"")) {
                java.util.Map<String, Object> a = Json.parseObject(json);
                ChatService.uiChat = Json.str(a, "chat");
                ChatService.clearNotification(MainActivity.this, ChatService.uiChat);
            }
            if (n == null) return "{\"ok\":false,\"error\":\"Сеть ещё запускается\"}";
            String r = n.act(json);
            if (json.contains("\"a\":\"profile\"") && r.contains("\"ok\":true")) {   // имя в списке входа
                java.util.Map<String, Object> a = Json.parseObject(json);
                ChatService.accounts(MainActivity.this).updateInfo(n.myId, Json.str(a, "fio"), Json.str(a, "pos"));
            }
            return r;
        }

        // --------------------------------------------------------- аккаунты
        @JavascriptInterface
        public String register(String json) {
            java.util.Map<String, Object> a = Json.parseObject(json);
            if (a == null) return "{\"ok\":false}";
            String[] err = new String[1];
            String id = ChatService.accounts(MainActivity.this).create(a, Json.str(a, "pass"), err);
            if (id == null) return Json.stringify(Json.obj("ok", false, "error", err[0]));
            afterLogin();
            return "{\"ok\":true}";
        }

        @JavascriptInterface
        public String login(String id, String pass) {
            if (!ChatService.accounts(MainActivity.this).login(id, pass)) {
                return Json.stringify(Json.obj("ok", false, "error", "Неверный пароль"));
            }
            afterLogin();
            return "{\"ok\":true}";
        }

        private void afterLogin() {
            ui(new Runnable() {
                @Override
                public void run() {
                    askPermissions();
                }
            });
        }

        @JavascriptInterface
        public String account() {
            Accounts acc = ChatService.accounts(MainActivity.this);
            String id = acc.current();
            return Json.stringify(Json.obj("id", id, "password", id != null && acc.hasPassword(id)));
        }

        @JavascriptInterface
        public String logout() {
            ChatService.stopNode(MainActivity.this);
            ChatService.accounts(MainActivity.this).logout();
            ((android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancelAll();
            return "{\"ok\":true}";
        }

        @JavascriptInterface
        public String deleteAccount(String pass) {
            Accounts acc = ChatService.accounts(MainActivity.this);
            String id = acc.current();
            if (id == null) return "{\"ok\":false}";
            if (!acc.verify(id, pass)) return Json.stringify(Json.obj("ok", false, "error", "Неверный пароль"));
            Node n = ChatService.node;
            if (n != null) {
                n.goodbye();                                 // коллеги уберут нас из справочника
                try {
                    Thread.sleep(700);
                } catch (InterruptedException ignored) {
                    // продолжаем
                }
            }
            ChatService.stopNode(MainActivity.this);
            acc.delete(id);
            ((android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancelAll();
            return "{\"ok\":true}";
        }

        @JavascriptInterface
        public String setPassword(String old, String pass) {
            Accounts acc = ChatService.accounts(MainActivity.this);
            String id = acc.current();
            if (pass == null || pass.length() < 4) return Json.stringify(Json.obj("ok", false, "error", "Пароль - не короче 4 символов"));
            return acc.setPassword(id, old, pass) ? "{\"ok\":true}" : Json.stringify(Json.obj("ok", false, "error", "Неверный текущий пароль"));
        }

        @JavascriptInterface
        public void pickAvatar(final String mode) {
            ui(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.pickAvatar(mode);
                }
            });
        }

        @JavascriptInterface
        public void setTheme(final boolean dark) {
            ui(new Runnable() {
                @Override
                public void run() {
                    applyTheme(dark);
                }
            });
        }

        @JavascriptInterface
        public void pickFile(final String chat) {
            ui(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.pickFile(chat);
                }
            });
        }

        @JavascriptInterface
        public void takePhoto(final String chat) {
            ui(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.takePhoto(chat);
                }
            });
        }

        @JavascriptInterface
        public void openFile(final String fid) {
            ui(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.openFile(fid);
                }
            });
        }

        @JavascriptInterface
        public void saveFile(String fid) {
            MainActivity.this.saveFile(fid);
        }

        @JavascriptInterface
        public void grantLan() {
            ui(new Runnable() {
                @Override
                public void run() {
                    onGrantClicked();
                }
            });
        }

        @JavascriptInterface
        public void setBack(final boolean enabled) {
            ui(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.setBack(enabled);
                }
            });
        }

        @JavascriptInterface
        public String perms() {
            boolean notif = Build.VERSION.SDK_INT < 33 || checkSelfPermission(NOTIF) == PackageManager.PERMISSION_GRANTED;
            return Json.stringify(Json.obj("lan", ChatService.lanGranted(MainActivity.this), "notif", notif,
                    "sdk", (long) Build.VERSION.SDK_INT));
        }

        @JavascriptInterface
        public void notifSettings() {
            ui(new Runnable() {
                @Override
                public void run() {
                    Intent i = Build.VERSION.SDK_INT >= 26
                            ? new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                            : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null));
                    startActivity(i);
                }
            });
        }

        @JavascriptInterface
        public void quit() {
            ui(new Runnable() {
                @Override
                public void run() {
                    ChatService.stop(MainActivity.this);
                    finishAndRemoveTask();
                }
            });
        }
    }
}
