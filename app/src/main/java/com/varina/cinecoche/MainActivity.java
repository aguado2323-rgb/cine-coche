package com.varina.cinecoche;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.widget.*;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.util.*;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

public class MainActivity extends Activity {
    static final int BG = 0xFF101418, CARD = 0xFF1C2229, FG = 0xFFF2F4F6, DIM = 0xFF9AA5B1, ACC = 0xFFFFB020;

    private final Core core = App.core;
    private final Handler h = new Handler(Looper.getMainLooper());
    private FrameLayout root, panel;
    private VLCVideoLayout video;
    private WebView web;
    private LinearLayout controls;
    private TextView title, now, total;
    private SeekBar bar;
    private ImageButton playBtn;
    private LockView lock;
    private boolean dragging, showLibrary = true;
    private Library.Video shown;
    private String panelName = "";

    // ---- Ciclo de vida -------------------------------------------------------------------------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video = new VLCVideoLayout(this);
        root.addView(video, match());
        buildControls();
        buildWeb(-1);
        panel = new FrameLayout(this);
        panel.setBackgroundColor(BG);
        panel.setClickable(true);
        panel.setVisibility(View.GONE);
        root.addView(panel, match());
        lock = new LockView(this);
        root.addView(lock, match());
        setContentView(root);
        video.setOnClickListener(v -> showControls(controls.getVisibility() != View.VISIBLE));
    }

    @Override protected void onStart() {
        super.onStart();
        startForegroundService(new Intent(this, RemoteService.class));
        if (RemoteService.instance == null || RemoteService.instance.isEnding()) loadWeb();
        core.attach(this, video);
        applyBrightness();
        core.lib.rescan();
        h.post(tick);
        if (core.prefs.getString("pin", null) == null) openPanel("pin");
        else if (!Environment.isExternalStorageManager()) openPanel("setup");
        else if (panelName.equals("setup")) openPanel("setup");
        onLockChanged();
        if (core.locked && !pinned()) h.post(() -> {
            if (core.activity == this && core.locked && !pinned()) lockHere();
        });
    }

    @Override protected void onStop() {
        h.removeCallbacks(tick);
        boolean closing = !isChangingConfigurations() && core.activity == this;
        if (closing) {
            core.cancelTimer();
            core.stop();
            RemoteService service = RemoteService.instance;
            if (service != null) service.closeFromTablet();
            else stopService(new Intent(this, RemoteService.class));
        }
        if (core.activity == this) core.detach(closing);
        super.onStop();
    }

    @Override protected void onDestroy() {
        web.destroy();
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersive(); }

    void applyBrightness() {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = core.brightness < 0 ? -1f : Math.max(0.05f, core.brightness / 100f);
        getWindow().setAttributes(lp);
    }

    private void immersive() {
        WindowInsetsController c = getWindow().getInsetsController();
        getWindow().setDecorFitsSystemWindows(false);
        if (c != null) {
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsets.Type.systemBars());
        }
    }

    // ---- Bloqueo -------------------------------------------------------------------------------

    /** Con la pantalla bloqueada ninguna tecla ni toque llega al reproductor. */
    @SuppressLint("RestrictedApi")
    @Override public boolean dispatchKeyEvent(KeyEvent e) { return core.locked || super.dispatchKeyEvent(e); }
    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) { return core.locked || super.dispatchGenericMotionEvent(e); }

    @Override public void onBackPressed() {
        if (core.locked) return;
        if (panel.getVisibility() == View.VISIBLE) { if (!panelName.equals("pin")) closePanel(); }
        else if (!showLibrary && core.current != null) { showLibrary = true; refresh(); }
        else if (web.canGoBack()) web.goBack();
        else leave();
    }

    boolean pinned() { return getSystemService(ActivityManager.class).getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE; }

    void lockHere() {
        if (core.prefs.getString("pin", null) == null || panelName.equals("pin")) {
            core.fail("Termina de configurar el PIN en la tablet"); return;
        }
        core.setLocked(true);
        // Fijar la app impide además salir con los gestos de Android y bajar las notificaciones.
        if (!pinned()) try { startLockTask(); } catch (Exception ignored) { }
    }

    void unlockHere() {
        if (pinned()) try { stopLockTask(); } catch (Exception ignored) { }
        core.setLocked(false);
        if (core.current != null) showControls(true);
    }

    void leave() {
        if (pinned()) try { stopLockTask(); } catch (Exception ignored) { }
        moveTaskToBack(true);
    }

    void onLockChanged() {
        if (core.locked) { if (!panelName.equals("pin")) closePanel(); showControls(false); if (core.current != null) showLibrary = false; }
        lock.set(core.locked);
        refresh();
    }

    // ---- Biblioteca (la misma página que ve el iPhone) --------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private void buildWeb(int at) {
        web = new WebView(this);
        web.setBackgroundColor(BG);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) h.postDelayed(MainActivity.this::loadWeb, 700);   // el servicio aún está arrancando
            }
            // Android puede cerrar el proceso de la página. Sin esto se cerraría la app entera, con la película puesta.
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                if (v != web) return true;
                int i = root.indexOfChild(web);
                root.removeView(web);
                web.destroy();
                buildWeb(i);
                refresh();
                return true;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return !"127.0.0.1".equals(r.getUrl().getHost()); }
        });
        root.addView(web, at, match());
        h.postDelayed(this::loadWeb, 400);
    }

    private void loadWeb() { if (!isDestroyed() && core.activity == this) web.loadUrl("http://127.0.0.1:" + HttpServer.PORT + "/?tablet=1&k=" + core.token); }

    // ---- Controles del vídeo ----------------------------------------------------------------------

    private void buildControls() {
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setVisibility(View.GONE);

        LinearLayout top = row();
        top.setPadding(dp(16), dp(16), dp(24), dp(32));
        top.setBackground(fade(true));
        top.addView(icon(R.drawable.ic_back, "Volver a la biblioteca", v -> { showLibrary = true; refresh(); }));
        title = text("", 20, FG);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(icon(R.drawable.ic_tracks, "Idioma y subtítulos", v -> tracks()));
        Button lk = button("Bloquear", true, v -> lockHere());
        lk.setCompoundDrawablesRelativeWithIntrinsicBounds(tint(R.drawable.ic_lock, BG), null, null, null);
        lk.setCompoundDrawablePadding(dp(8));
        top.addView(lk);
        controls.addView(top, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout mid = row();
        mid.setGravity(Gravity.CENTER);
        mid.addView(skip("−10", -10000));
        playBtn = icon(R.drawable.ic_pause, "Reproducir o pausar", v -> { core.toggle(!core.wantPlay); showControls(true); });
        playBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44000000), round(ACC, 48), null));
        playBtn.setImageTintList(ColorStateList.valueOf(BG));
        playBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
        playBtn.setPadding(dp(20), dp(20), dp(20), dp(20));
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(dp(88), dp(88));
        pl.setMargins(dp(40), 0, dp(40), 0);
        mid.addView(playBtn, pl);
        mid.addView(skip("+30", 30000));
        ImageButton nx = icon(R.drawable.ic_next, "Siguiente", v -> core.next(false));
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(dp(56), dp(56));
        np.setMarginStart(dp(24));
        mid.addView(nx, np);
        View even = new View(this);   // para que el botón de reproducir quede en el centro
        even.setLayoutParams(new LinearLayout.LayoutParams(dp(80), 1));
        mid.addView(even, 0);
        controls.addView(mid, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout bot = row();
        bot.setPadding(dp(28), dp(32), dp(28), dp(24));
        bot.setBackground(fade(false));
        now = text("0:00", 15, FG);
        total = text("0:00", 15, FG);
        bar = new SeekBar(this);
        bar.setMax(1000);
        bar.setProgressTintList(ColorStateList.valueOf(ACC));
        bar.setThumbTintList(ColorStateList.valueOf(ACC));
        bar.setContentDescription("Posición");
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) { if (user) now.setText(time(core.dur() * p / 1000)); }
            @Override public void onStartTrackingTouch(SeekBar s) { dragging = true; h.removeCallbacks(hide); }
            @Override public void onStopTrackingTouch(SeekBar s) { dragging = false; core.seek(core.dur() * s.getProgress() / 1000); showControls(true); }
        });
        bot.addView(now);
        bot.addView(bar, new LinearLayout.LayoutParams(0, dp(40), 1));
        bot.addView(total);
        controls.addView(bot, new LinearLayout.LayoutParams(-1, -2));
        root.addView(controls, match());
        controls.setOnClickListener(v -> showControls(false));
    }

    private View skip(String s, long ms) {
        TextView t = text(s, 22, FG);
        t.setGravity(Gravity.CENTER);
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), round(0x66000000, 36), null));
        t.setLayoutParams(new LinearLayout.LayoutParams(dp(72), dp(72)));
        t.setOnClickListener(v -> { core.seek(core.pos() + ms); showControls(true); });
        t.setContentDescription(ms < 0 ? "Atrás 10 segundos" : "Adelante 30 segundos");
        return t;
    }

    private final Runnable hide = () -> { if (core.wantPlay) controls.setVisibility(View.GONE); };

    void showControls(boolean on) {
        h.removeCallbacks(hide);
        controls.setVisibility(on && !core.locked && core.current != null ? View.VISIBLE : View.GONE);
        if (on) h.postDelayed(hide, 4500);
    }

    private void tracks() {
        MediaPlayer.TrackDescription[] a = core.mp.getAudioTracks(), s = core.mp.getSpuTracks();
        List<String> names = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        if (a != null) for (MediaPlayer.TrackDescription t : a) if (t.id >= 0) {
            names.add((core.mp.getAudioTrack() == t.id ? "●  " : "○  ") + "Audio: " + t.name);
            acts.add(() -> core.mp.setAudioTrack(t.id));
        }
        names.add((core.mp.getSpuTrack() < 0 ? "●  " : "○  ") + "Sin subtítulos");
        acts.add(() -> core.mp.setSpuTrack(-1));
        if (s != null) for (MediaPlayer.TrackDescription t : s) if (t.id >= 0) {
            names.add((core.mp.getSpuTrack() == t.id ? "●  " : "○  ") + "Subtítulos: " + t.name);
            acts.add(() -> core.mp.setSpuTrack(t.id));
        }
        new AlertDialog.Builder(this).setTitle("Idioma y subtítulos")
            .setItems(names.toArray(new String[0]), (d, i) -> acts.get(i).run()).show();
    }

    // ---- Refresco -----------------------------------------------------------------------------------

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            progress();
            // Los avisos de Android pueden dejar las barras a la vista: se vuelven a esconder.
            WindowInsets in = root.getRootWindowInsets();
            if (hasWindowFocus() && in != null && (in.isVisible(WindowInsets.Type.navigationBars()) || in.isVisible(WindowInsets.Type.statusBars()))) immersive();
            h.postDelayed(this, 500);
        }
    };

    private void progress() {
        if (dragging || controls.getVisibility() != View.VISIBLE) return;
        long d = core.dur();
        now.setText(time(core.pos()));
        total.setText(time(d));
        bar.setProgress(d > 0 ? (int) (core.pos() * 1000 / d) : 0);
    }

    void refresh() {
        if (core.current != shown) {
            if (core.current != null) { showLibrary = false; closePanelUnlessPin(); if (!core.locked) h.post(() -> showControls(true)); }
            else showLibrary = true;
            shown = core.current;
        }
        if (core.current == null) showLibrary = true;
        web.setVisibility(showLibrary ? View.VISIBLE : View.GONE);
        if (showLibrary) controls.setVisibility(View.GONE);
        title.setText(core.current == null ? "" : core.current.title);
        playBtn.setImageResource(core.wantPlay ? R.drawable.ic_pause : R.drawable.ic_play);
        if (core.wantPlay) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (panelName.equals("connect") && !connectKey().equals(panelKey)) openPanel("connect");
        progress();
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    static String time(long ms) {
        long s = Math.max(0, ms) / 1000;
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
            : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    // ---- Paneles: PIN, permisos y conexión -----------------------------------------------------------

    private String panelKey = "";

    void closePanel() { panel.setVisibility(View.GONE); panel.removeAllViews(); panelName = ""; }
    private void closePanelUnlessPin() { if (!panelName.equals("pin")) closePanel(); }

    boolean canReturnToVideo() {
        return showLibrary && core.current != null && !core.locked && panelName.isEmpty();
    }

    void returnToVideo() {
        if (!canReturnToVideo()) return;
        showLibrary = false;
        refresh();
        showControls(true);
    }

    void openPanel(String name) {
        if (core.locked && !name.equals("pin")) return;
        if (name.equals("video")) { returnToVideo(); return; }
        if (name.equals("lock")) { lockHere(); return; }
        if (name.equals("exit")) { leave(); return; }
        View v;
        switch (name) {
            case "pin": v = pinPanel(); break;
            case "setup": v = setupPanel(); break;
            case "connect": panelKey = connectKey(); v = connectPanel(); break;
            default: return;
        }
        panelName = name;
        panel.removeAllViews();
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.addView(v);
        panel.addView(s, match());
        panel.setVisibility(View.VISIBLE);
    }

    private View pinPanel() {
        LinearLayout l = col();
        l.setGravity(Gravity.CENTER);
        TextView e = text("Elige un PIN de 4 cifras", 26, FG);
        e.setGravity(Gravity.CENTER);
        l.addView(e);
        TextView t = text("Sirve para desbloquear la pantalla en la propia tablet.", 16, DIM);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(8), 0, dp(20));
        l.addView(t);
        l.addView(new PinPad(this, p -> {
            core.prefs.edit().putString("pin", p).apply();
            openPanel("setup");
            return true;
        }));
        return l;
    }

    private View setupPanel() {
        LinearLayout l = col();
        l.addView(text("Preparar la tablet", 26, FG));
        l.addView(step("VMCinema " + BuildConfig.VERSION_NAME, "Buscar una versión estable con internet.", "Actualizar", () -> Updates.check(this)));
        TextView t = text("Solo hace falta una vez.", 16, DIM);
        t.setPadding(0, dp(4), 0, dp(12));
        l.addView(t);
        Uri me = Uri.parse("package:" + getPackageName());
        l.addView(step("Acceso a los vídeos", "Para encontrar las películas guardadas en la tablet.", Environment.isExternalStorageManager(),
            () -> open(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, me))));
        l.addView(step("Conexión con el iPhone", "Permite crear la wifi propia de la tablet, sin internet.",
            checkSelfPermission(RemoteService.wifiPermission()) == PackageManager.PERMISSION_GRANTED,
            () -> requestPermissions(Build.VERSION.SDK_INT >= 33
                ? new String[]{RemoteService.wifiPermission(), android.Manifest.permission.POST_NOTIFICATIONS}
                : new String[]{RemoteService.wifiPermission(), android.Manifest.permission.ACCESS_COARSE_LOCATION}, 1)));
        l.addView(step("Volver sola a la película", "Si las niñas consiguen salir, la app se pone delante otra vez."
            + (Build.VERSION.SDK_INT >= 35 && !Settings.canDrawOverlays(this)
                ? "\nSi Android no te deja activarlo: Ajustes > Aplicaciones > VMCinema > ⋮ > «Permitir ajustes restringidos», y vuelve a intentarlo." : ""), Settings.canDrawOverlays(this),
            () -> open(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, me))));
        String f = core.lib.folder;
        l.addView(step("Carpeta de las películas", f == null ? "Ahora busca en toda la tablet." : f.replace("/storage/emulated/0", "Memoria interna"),
            "Elegir carpeta", () -> { showLibrary = true; closePanel(); refresh(); web.evaluateJavascript("folders()", null); }));
        LinearLayout r = row();
        r.setPadding(0, dp(20), 0, 0);
        r.addView(button("Listo", true, v -> closePanel()));
        r.addView(space());
        r.addView(button("Cambiar PIN", false, v -> openPanel("pin")));
        l.addView(r);
        return l;
    }

    private void open(Intent i) { try { startActivity(i); } catch (Exception e) { toast("Actívalo en Ajustes > Aplicaciones > VMCinema"); } }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) {
        if (RemoteService.instance != null) RemoteService.instance.checkWifi();
        if (r.length > 0 && r[0] != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(p[0]))
            open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        if (panelName.equals("setup")) openPanel("setup");
    }

    private View step(String name, String why, boolean ok, Runnable act) { return step(name, why, ok ? null : "Permitir", act); }

    private View step(String name, String why, String action, Runnable act) {
        LinearLayout r = row();
        r.setPadding(dp(20), dp(16), dp(20), dp(16));
        r.setBackground(round(CARD, 16));
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.addView(text(name, 18, FG));
        c.addView(text(why, 14, DIM));
        r.addView(c, new LinearLayout.LayoutParams(0, -2, 1));
        if (action == null) r.addView(text("✓ Hecho", 16, 0xFF6FD08C)); else r.addView(button(action, !action.startsWith("Elegir"), v -> act.run()));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(10), 0, 0);
        r.setLayoutParams(lp);
        return r;
    }

    private String url(String ip) { return "http://" + ip + ":" + HttpServer.PORT + "/?k=" + core.token; }

    private List<String> otherIps() {
        List<String> r = new ArrayList<>();
        for (String[] a : RemoteService.addresses()) if (!a[1].equals(RemoteService.ownIp)) r.add(a[1]);
        return r;
    }

    private String connectKey() { return RemoteService.ssid(core) + RemoteService.password(core) + RemoteService.wifiState + RemoteService.ownIp + otherIps(); }

    private static String wifiEscape(String value) {
        return value.replace("\\","\\\\").replace(";","\\;").replace(",","\\,").replace(":","\\:").replace("\"","\\\"");
    }

    private View connectPanel() {
        LinearLayout l = col();
        LinearLayout head = row();
        head.addView(text("Conectar el iPhone", 26, FG), new LinearLayout.LayoutParams(0, -2, 1));
        if ("ok".equals(RemoteService.wifiState)) head.addView(button("Renovar wifi", false, v ->
            new AlertDialog.Builder(this).setTitle("¿Crear otra red y clave?")
                .setMessage("El mando se desconectará. Escanea el nuevo QR para volver a entrar. El vídeo seguirá reproduciéndose.")
                .setNegativeButton("Cancelar", null).setPositiveButton("Renovar", (d,i) -> {
                    if (RemoteService.instance != null) RemoteService.instance.resetWifi();
                }).show()));
        head.addView(button("Cerrar", false, v -> closePanel()));
        l.addView(head);
        String st = RemoteService.wifiState;
        List<String> ips = otherIps();
        if (st.equals("ok")) {
            LinearLayout r = row();
            r.setPadding(0, dp(16), 0, 0);
            String pass = RemoteService.password(core);
            r.addView(qrCard("1. Entra en la wifi de la tablet", "Apunta con la cámara del iPhone y toca «Conectarse».",
                "WIFI:T:WPA;S:" + RemoteService.ssid(core) + ";P:" + wifiEscape(pass) + ";;", "Red: " + RemoteService.ssid(core) + "\nClave: " + pass));
            r.addView(space());
            r.addView(qrCard("2. Abre el mando", "Se abre en Safari. Con Compartir > «Añadir a pantalla de inicio» te queda como una app.",
                url(RemoteService.ownIp), "Solo hay que escanearlo la primera vez."));
            l.addView(r);
        } else {
            String msg; String btn = null; Runnable act = null;
            switch (st) {
                case "wifi_off": msg = "La wifi de la tablet está apagada. Enciéndela, aunque no haya ninguna red cerca."; btn = "Encender wifi";
                    act = () -> open(new Intent(Settings.Panel.ACTION_WIFI)); break;
                case "permission": msg = "Falta el permiso para crear la wifi de la tablet."; btn = "Dar permiso"; act = () -> openPanel("setup"); break;
                case "busy": msg = "Otra aplicación está usando Wi-Fi Direct. Cierra esa conexión para crear la red de VMCinema."; break;
                case "starting": msg = "Creando la wifi de la tablet…"; break;
                default: msg = "Esta tablet no ha podido crear su propia wifi. Activa «Compartir internet» en el iPhone, conecta la tablet a él y vuelve aquí.";
            }
            TextView t = text(msg, 18, FG);
            t.setPadding(0, dp(20), 0, dp(12));
            l.addView(t);
            if (btn != null) { Runnable a = act; Button b = button(btn, true, v -> a.run()); l.addView(b, new LinearLayout.LayoutParams(-2, -2)); }
            if (!ips.isEmpty()) {
                LinearLayout r = row();
                r.setPadding(0, dp(16), 0, 0);
                r.addView(qrCard("Abrir el mando", "El iPhone y la tablet tienen que estar en la misma wifi.", url(ips.get(0)), ips.get(0)));
                r.addView(space());
                r.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
                l.addView(r);
            }
        }
        return l;
    }

    private View qrCard(String head, String why, String data, String foot) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(dp(20), dp(20), dp(20), dp(20));
        c.setBackground(round(CARD, 20));
        TextView a = text(head, 20, FG), b = text(why, 14, DIM), f = text(foot, 15, FG);
        for (TextView t : new TextView[]{a, b, f}) t.setGravity(Gravity.CENTER);
        c.addView(a);
        c.addView(b);
        b.setMinLines(2);
        ImageView i = new ImageView(this);
        i.setImageBitmap(qr(data));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(220), dp(220));
        p.setMargins(0, dp(12), 0, dp(12));
        c.addView(i, p);
        c.addView(f);
        f.setMinLines(2);
        f.setTextIsSelectable(false);
        c.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        return c;
    }

    private Bitmap qr(String s) {
        try {
            int n = 600;
            BitMatrix m = new QRCodeWriter().encode(s, BarcodeFormat.QR_CODE, n, n, Collections.singletonMap(EncodeHintType.MARGIN, 3));
            int[] px = new int[n * n];
            for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) px[y * n + x] = m.get(x, y) ? 0xFF000000 : 0xFFFFFFFF;
            return Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888);
        } catch (Exception e) { return null; }
    }

    // ---- Piezas de interfaz ------------------------------------------------------------------------

    int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    static FrameLayout.LayoutParams match() { return new FrameLayout.LayoutParams(-1, -1); }
    private LinearLayout row() { LinearLayout l = new LinearLayout(this); l.setGravity(Gravity.CENTER_VERTICAL); return l; }
    private LinearLayout col() { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); l.setPadding(dp(40), dp(28), dp(40), dp(28)); return l; }
    private View space() { View v = new View(this); v.setLayoutParams(new LinearLayout.LayoutParams(dp(20), 1)); return v; }

    TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        return t;
    }

    GradientDrawable round(int color, int r) { GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(r)); return g; }

    private static GradientDrawable fade(boolean top) {
        return new GradientDrawable(top ? GradientDrawable.Orientation.TOP_BOTTOM : GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xCC000000, 0});
    }

    private android.graphics.drawable.Drawable tint(int res, int color) {
        android.graphics.drawable.Drawable d = getDrawable(res).mutate();
        d.setTint(color);
        return d;
    }

    private Button button(String s, boolean primary, View.OnClickListener c) {
        Button b = new Button(this);
        b.setText(s); b.setAllCaps(false); b.setTextSize(16);
        b.setTextColor(primary ? BG : FG);
        b.setStateListAnimator(null);
        b.setPadding(dp(22), dp(10), dp(22), dp(10));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44888888), round(primary ? ACC : 0xFF2B333C, 24), null));
        b.setOnClickListener(c);
        return b;
    }

    private ImageButton icon(int res, String label, View.OnClickListener c) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(res);
        b.setImageTintList(ColorStateList.valueOf(FG));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), null, round(Color.WHITE, 28)));
        b.setContentDescription(label);
        b.setOnClickListener(c);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(56), dp(56));
        p.setMarginEnd(dp(12));
        b.setLayoutParams(p);
        return b;
    }
}
