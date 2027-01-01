package com.varina.cinecoche;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.*;
import android.os.*;
import java.net.*;
import java.util.*;

/** Mantiene vivos el mando y la wifi propia de la tablet (Wi-Fi Direct, no necesita internet). */
public class RemoteService extends Service {
    static final String LEGACY = BuildConfig.APPLICATION_ID.endsWith(".preview") ? "DIRECT-tv-VMPrueba" : "DIRECT-tv-VMCinema";
    /** ok | wifi_off | permission | unsupported | starting | error */
    static volatile String wifiState = "starting";
    static volatile String ownIp;
    static RemoteService instance;

    private Core core;
    private HttpServer http;
    private WifiP2pManager p2p;
    private WifiP2pManager.Channel ch;
    private PowerManager.WakeLock wake;
    private int errors;
    private boolean ending;
    static final String END_ACTION = "com.varina.cinecoche.END_JOURNEY";
    private final Runnable finish = () -> stopSelf();

    boolean isEnding() { return ending; }

    /** Da tiempo a responder al mando antes de cerrar HTTP y quitar la red. */
    void endJourney() {
        if (ending) return;
        ending = true;
        core.cancelTimer();
        core.stop();
        if (core.activity != null) {
            core.activity.unlockHere();
            core.activity.leave();
        } else core.setLocked(false);
        updateWake();
        core.main.removeCallbacks(tick);
        core.main.postDelayed(finish, 1500);
    }

    void closeFromTablet() {
        if (ending) return; // Finalizar viaje ya programó el cierre tras responder al mando.
        ending = true;
        core.main.removeCallbacks(tick);
        updateWake();
        stopSelf();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (!ending && (core.activity == null || core.activity.isFinishing())) {
            core.cancelTimer();
            core.stop();
            closeFromTablet();
        }
        super.onTaskRemoved(rootIntent);
    }

    void updateWake() {
        if (wake == null) return;
        boolean keep = JourneyPolicy.keepCpuAwake(ending, core.screenOn(),
            core.prefs.getBoolean("keepRemoteWhenScreenOff", true));
        if (keep && !wake.isHeld()) wake.acquire();
        else if (!keep && wake.isHeld()) wake.release();
    }

    static String ssid(Core c) {
        return c.prefs.getString("networkV2", LEGACY);
    }

    static String password(Core c) {
        return c.prefs.getString("wifiPass", null);
    }

    private boolean removing;
    private void rotate() {
        core.prefs.edit().putString("previousNetwork", ssid(core))
            .putString("networkV2", LEGACY + "-" + Core.random(5))
            .putString("wifiPass", Core.random(12)).apply();
        set("starting");
    }

    void resetWifi() {
        if (ending || creating || removing) return;
        if ("ok".equals(wifiState)) rotate();
        checkWifi();
    }

    private void retrySoon() {
        core.main.postDelayed(() -> { if (instance == this && !ending) checkWifi(); }, 750);
    }

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                updateWake();
            } else if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) updateWake();
            else if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(i.getAction())
                || WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(i.getAction())) checkWifi();
            else core.lib.rescan();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (ending) return;
            checkWifi();
            core.checkTimer();
            updateWake();
            core.main.postDelayed(this, "ok".equals(wifiState) ? 25000 : 5000);
        }
    };

    @Override public void onCreate() {
        core = App.core;
        instance = this;
        if (!core.prefs.contains("networkV2") || password(core) == null) rotate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("mando", "Mando a distancia", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "mando").setSmallIcon(R.drawable.ic_play)
            .setContentTitle("VMCinema · Viaje activo").setContentText("Mando disponible incluso entre vídeos")
            .setOngoing(true)
            .addAction(new Notification.Action.Builder(R.drawable.ic_play, "Finalizar viaje",
                PendingIntent.getService(this, 1, new Intent(this, RemoteService.class).setAction(END_ACTION),
                    PendingIntent.FLAG_IMMUTABLE)).build())
            .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE)).build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);

        http = new HttpServer(core);
        try { http.start(); } catch (Exception e) { core.fail("No se ha podido iniciar el mando: " + e.getMessage()); }

        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cine:mando");
        wake.setReferenceCounted(false);
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        registerReceiver(rx, f);
        IntentFilter m = new IntentFilter(Intent.ACTION_MEDIA_MOUNTED);
        m.addAction(Intent.ACTION_MEDIA_REMOVED);
        m.addDataScheme("file");
        registerReceiver(rx, m);

        p2p = getSystemService(WifiP2pManager.class);
        tick.run();
    }

    static String wifiPermission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
    }

    @SuppressWarnings("MissingPermission")
    void checkWifi() {
        if (ending) return;
        if (p2p == null || !getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) { set("unsupported"); return; }
        if (ch == null) { creating = false; ch = p2p.initialize(this, getMainLooper(), () -> ch = null); }
        if (ch == null) { set("error"); return; }
        if (checkSelfPermission(wifiPermission()) != PackageManager.PERMISSION_GRANTED) { set("permission"); return; }
        if (!getSystemService(WifiManager.class).isWifiEnabled()) { set("wifi_off"); return; }
        if (removing) return;
        WifiP2pManager.Channel requested = ch;
        String expected = ssid(core);
        p2p.requestGroupInfo(ch, g -> {
            if (instance != this || ch != requested || ending || removing || !expected.equals(ssid(core))) return;
            if (g != null && g.isGroupOwner() && expected.equals(g.getNetworkName())) {
                String actual = g.getPassphrase();
                if (actual != null && actual.matches("[ -~]{8,63}") && !actual.matches("[*]+")
                        && !actual.equals("<unknown>") && !actual.equals(password(core))) {
                    core.prefs.edit().putString("wifiPass", actual).apply();
                    core.changed();
                }
                core.prefs.edit().remove("previousNetwork").apply();
                errors = 0;
                set("ok");
            } else if (g != null && g.isGroupOwner() && g.getNetworkName().equals(core.prefs.getString("previousNetwork", null))) {
                removing = true;
                set("starting");
                p2p.removeGroup(requested, new WifiP2pManager.ActionListener() {
                    public void onSuccess() { removing = false; retrySoon(); }
                    public void onFailure(int reason) { removing = false; retrySoon(); }
                });
            }
            else {
                if (g != null) set("busy");
                else { set("starting"); create(); }
            }
        });
    }

    @SuppressWarnings("MissingPermission")
    private void create() {
        if (creating || ending) return;
        creating = true;
        // Nombre y clave fijos: el iPhone la recuerda y entra solo en los siguientes viajes.
        WifiP2pConfig cfg = new WifiP2pConfig.Builder().setNetworkName(ssid(core)).setPassphrase(password(core))
            .setGroupOperatingBand(errors % 2 == 0 ? WifiP2pConfig.GROUP_OWNER_BAND_2GHZ : WifiP2pConfig.GROUP_OWNER_BAND_AUTO).build();
        p2p.createGroup(ch, cfg, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() { creating = false; retrySoon(); }
            @Override public void onFailure(int r) { creating = false; if (++errors > 2) set("error"); }
        });
    }
    private boolean creating;

    private void set(String s) {
        String ip = s.equals("ok") ? p2pIp() : null;
        if (s.equals(wifiState) && Objects.equals(ip, ownIp)) return;
        wifiState = s;
        ownIp = ip;
        core.changed();
    }

    private static String p2pIp() {
        for (String[] a : addresses()) if (a[0].startsWith("p2p") || a[1].startsWith("192.168.49.")) return a[1];
        return "192.168.49.1";
    }

    /** {interfaz, IPv4} de cada red local en la que está la tablet. */
    static List<String[]> addresses() {
        List<String[]> r = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                if (n.isUp() && !n.isLoopback() && !n.getName().startsWith("rmnet") && !n.getName().startsWith("tun"))
                    for (InetAddress a : Collections.list(n.getInetAddresses()))
                        if (a instanceof Inet4Address) r.add(new String[]{n.getName(), a.getHostAddress()});
        } catch (Exception ignored) { }
        return r;
    }

    @Override public int onStartCommand(Intent i, int f, int id) {
        if (i != null && END_ACTION.equals(i.getAction())) endJourney();
        else if (ending) {
            // Si el adulto vuelve a abrir la app durante el cierre, empieza otra sesión.
            core.main.removeCallbacks(finish);
            ending = false;
            tick.run();
        }
        return START_NOT_STICKY;
    }
    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onDestroy() {
        ending = true;
        instance = null;
        core.main.removeCallbacks(tick);
        core.main.removeCallbacks(finish);
        unregisterReceiver(rx);
        http.stop();
        if (ch != null && checkSelfPermission(wifiPermission()) == PackageManager.PERMISSION_GRANTED) {
            WifiP2pManager.Channel channel = ch;
            new Shutdown(channel).check(0);
        } else if (ch != null) ch.close();
        if (wake.isHeld()) wake.release();
        super.onDestroy();
        wifiState = "starting";
        ownIp = null;
    }

    // Mantener el canal hasta que Android confirme la retirada del grupo.
    private final class Shutdown {
        final WifiP2pManager.Channel channel;
        final Runnable timeout = this::close;
        boolean closed;
        Shutdown(WifiP2pManager.Channel channel) {
            this.channel = channel;
            core.main.postDelayed(timeout, 4000);
        }
        void close() {
            if (closed) return;
            closed = true;
            core.main.removeCallbacks(timeout);
            channel.close();
        }
        void retry(int attempt) {
            if (attempt >= 5) close();
            else core.main.postDelayed(() -> check(attempt + 1), 350);
        }
        @SuppressWarnings("MissingPermission")
        void check(int attempt) {
            if (closed) return;
            if (instance != null || checkSelfPermission(wifiPermission()) != PackageManager.PERMISSION_GRANTED) {
                close();
                return;
            }
            p2p.requestGroupInfo(channel, group -> {
                if (closed) return;
                if (instance != null) { close(); return; }
                if (group == null) {
                    if (creating || attempt < 2) retry(attempt);
                    else close();
                    return;
                }
                String name = group.getNetworkName();
                if (!group.isGroupOwner() || name == null ||
                        !(name.equals(ssid(core)) || name.equals(core.prefs.getString("previousNetwork", null)))) {
                    close();
                    return;
                }
                p2p.removeGroup(channel, new WifiP2pManager.ActionListener() {
                    public void onSuccess() { close(); }
                    public void onFailure(int reason) { retry(attempt); }
                });
            });
        }
    }
}
