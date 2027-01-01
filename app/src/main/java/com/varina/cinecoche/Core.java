package com.varina.cinecoche;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import java.io.File;
import java.security.SecureRandom;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

/** Estado único de la app: reproductor, cola, listas y bloqueo. Todo se usa desde el hilo principal. */
class Core {
    static class Playlist { String id, name; final List<String> items = new ArrayList<>(); }

    final Context ctx;
    final SharedPreferences prefs;
    final Library lib;
    final Handler main = new Handler(Looper.getMainLooper());
    final AudioManager audio;
    final String token;
    private final LibVLC vlc;
    final MediaPlayer mp;

    MainActivity activity;       // no nulo solo mientras está en pantalla
    boolean locked;
    boolean wantPlay;
    boolean buffering;
    Library.Video current;
    final List<String> queue = new ArrayList<>();
    final List<Playlist> lists = new ArrayList<>();
    String repeat;               // "off" | "one" | "all"
    boolean autoNext;
    String error = "";
    int errorNo;

    private boolean attached, opened, pauseOnVout;
    private long lastPos, lastDur, lastSaved;
    /** Lo que ya ha sonado desde la cola, para "repetir todo". */
    private final List<String> played = new ArrayList<>();

    Core(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("cine", Context.MODE_PRIVATE);
        lib = new Library(c, prefs.getString("folder", null));
        audio = c.getSystemService(AudioManager.class);
        String t = prefs.getString("token", null);
        if (t == null) prefs.edit().putString("token", t = random(16)).apply();
        token = t;
        repeat = prefs.getString("repeat", "off");
        autoNext = prefs.getBoolean("autoNext", true);
        loadLists();
        vlc = new LibVLC(c, new ArrayList<>(Arrays.asList("--audio-time-stretch", "--audio-language=spa,es")));
        mp = new MediaPlayer(vlc);
        mp.setEventListener(this::onVlc);
    }

    static String random(int n) {
        String abc = "abcdefghjkmnpqrstuvwxyz23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder b = new StringBuilder();
        while (n-- > 0) b.append(abc.charAt(r.nextInt(abc.length())));
        return b.toString();
    }

    // ---- Reproductor -------------------------------------------------------------------------

    private void onVlc(MediaPlayer.Event e) {
        switch (e.type) {
            case MediaPlayer.Event.TimeChanged:
                if (!opened) return;
                lastPos = e.getTimeChanged();
                if (Math.abs(lastPos - lastSaved) > 5000) savePos();
                break;
            case MediaPlayer.Event.LengthChanged:
                if (opened) lastDur = e.getLengthChanged();
                break;
            case MediaPlayer.Event.Buffering:
                buffering = e.getBuffering() < 100f;
                break;
            case MediaPlayer.Event.Vout:
                if (pauseOnVout && e.getVoutCount() > 0) { pauseOnVout = false; mp.pause(); }
                break;
            case MediaPlayer.Event.EndReached:
                main.post(this::onEnd);
                break;
            case MediaPlayer.Event.EncounteredError:
                main.post(() -> {
                    if (current != null) fail("No se ha podido reproducir «" + current.title + "»");
                    stop();
                });
                break;
        }
        if (e.type != MediaPlayer.Event.TimeChanged && e.type != MediaPlayer.Event.PositionChanged) changed();
    }

    void fail(String msg) { error = msg; errorNo++; if (activity != null) activity.toast(msg); }

    void changed() { if (activity != null) activity.refresh(); }

    /** Pone un vídeo. from &lt; 0: seguir donde se dejó. */
    void play(Library.Video v, long from) {
        if (v == null) return;
        if (!new File(v.path).exists()) { fail("Ya no está en la tablet: «" + v.title + "»"); lib.rescan(); return; }
        savePos();
        if (from < 0) from = prefs.getLong("pos_" + v.id, 0);
        current = v;
        lastPos = from;
        lastDur = v.dur;
        wantPlay = true;
        if (attached) open(); else bringToFront();
        changed();
    }

    private void open() {
        opened = false;
        mp.stop();
        Media m = new Media(vlc, current.path);
        m.setHWDecoderEnabled(true, false);
        if (lastPos > 3000) m.addOption(":start-time=" + (lastPos / 1000));
        mp.setMedia(m);
        m.release();
        pauseOnVout = !wantPlay;
        opened = true;
        lastSaved = lastPos;
        audio.requestAudioFocus(new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()).build());
        mp.play();
    }

    void toggle(boolean play) {
        if (current == null) return;
        wantPlay = play;
        if (!attached) { if (play) bringToFront(); }
        else if (!opened) open();
        else if (play) { pauseOnVout = false; mp.play(); }
        else { mp.pause(); savePos(); }
        changed();
    }

    void seek(long ms) {
        if (current == null) return;
        long d = dur();
        if (d > 0) ms = Math.min(ms, d - 1000);
        ms = Math.max(0, ms);
        lastPos = ms;
        if (opened) mp.setTime(ms);
        changed();
    }

    long pos() { return lastPos; }
    long dur() { return lastDur > 0 ? lastDur : current != null ? current.dur : 0; }

    private void savePos() {
        if (current == null) return;
        lastSaved = lastPos;
        long d = dur();
        SharedPreferences.Editor e = prefs.edit();
        if (lastPos < 10000 || (d > 0 && lastPos > d * 95 / 100)) e.remove("pos_" + current.id);
        else e.putLong("pos_" + current.id, lastPos);
        e.apply();
    }

    void stop() {
        savePos();
        opened = false;
        mp.stop();
        current = null;
        wantPlay = false;
        changed();
    }

    private void onEnd() {
        if (current == null) return;
        prefs.edit().remove("pos_" + current.id).apply();
        lastPos = 0;
        if (repeat.equals("one")) { play(current, 0); return; }
        next(true);
    }

    /** El que toca después: primero la cola, luego el siguiente de la misma carpeta. */
    Library.Video peekNext() {
        for (String id : queue) { Library.Video v = lib.byId.get(id); if (v != null) return v; }
        if (repeat.equals("all") && !played.isEmpty()) return lib.byId.get(played.get(0));
        if (autoNext && current != null && played.isEmpty()) {
            List<Library.Video> l = lib.videos;
            for (int i = 0; i + 1 < l.size(); i++)
                if (l.get(i).id.equals(current.id)) return folder(l.get(i + 1)).equals(folder(current)) ? l.get(i + 1) : null;
        }
        return null;
    }

    private static String folder(Library.Video v) { return new File(v.path).getParent(); }

    void next(boolean fromEnd) {
        Library.Video n = null;
        while (!queue.isEmpty() && n == null) {
            String id = queue.remove(0);
            n = lib.byId.get(id);
            if (n != null) played.add(id);
        }
        if (n == null && repeat.equals("all") && !played.isEmpty()) {
            queue.addAll(played);
            played.clear();
            next(fromEnd);
            return;
        }
        if (n == null) n = peekNext();
        if (n != null) play(n, 0);
        else if (fromEnd) { played.clear(); stop(); }
        else fail("No hay nada más en la cola");
    }

    /** Empieza algo nuevo a mano: la cola que hubiera se conserva detrás. */
    void playNow(Library.Video v, long from) {
        played.clear();
        if (v != null && !queue.isEmpty()) played.add(v.id);
        play(v, from);
    }

    void playList(Playlist p, int start, boolean shuffle) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < p.items.size(); i++) {
            String id = p.items.get(i);
            if (i >= start && lib.byId.containsKey(id)) ids.add(id);
        }
        if (ids.isEmpty()) { fail("La lista está vacía"); return; }
        if (shuffle) Collections.shuffle(ids);
        queue.clear();
        played.clear();
        queue.addAll(ids);
        String first = queue.remove(0);
        played.add(first);
        play(lib.byId.get(first), 0);
    }

    // ---- Listas ------------------------------------------------------------------------------

    Playlist list(String id) { for (Playlist p : lists) if (p.id.equals(id)) return p; return null; }

    private void loadLists() {
        try {
            JSONArray a = new JSONArray(prefs.getString("lists", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Playlist p = new Playlist();
                p.id = o.getString("id"); p.name = o.getString("name");
                JSONArray it = o.getJSONArray("items");
                for (int j = 0; j < it.length(); j++) p.items.add(it.getString(j));
                lists.add(p);
            }
        } catch (JSONException ignored) { }
    }

    JSONArray listsJson() throws JSONException {
        JSONArray a = new JSONArray();
        for (Playlist p : lists) a.put(new JSONObject().put("id", p.id).put("name", p.name).put("items", new JSONArray(p.items)));
        return a;
    }

    private void saveLists() {
        try { prefs.edit().putString("lists", listsJson().toString()).apply(); } catch (JSONException ignored) { }
        lib.version++;
    }

    // ---- Pantalla y bloqueo ------------------------------------------------------------------

    void attach(MainActivity a, VLCVideoLayout view) {
        activity = a;
        mp.attachViews(view, null, true, false);
        attached = true;
        if (current != null) open();
        changed();
    }

    void detach() {
        savePos();
        opened = false;
        mp.stop();
        mp.detachViews();
        attached = false;
        activity = null;
        if (locked) guard(0);
    }

    /** Si estando bloqueada alguien consigue salir de la app, vuelve a ponerla delante. */
    private void guard(int n) {
        main.postDelayed(() -> {
            if (!locked || activity != null || n > 40) return;
            if (screenOn() || wantPlay) bringToFront();
            guard(n + 1);
        }, n == 0 ? 250 : 800);
    }

    boolean screenOn() { return ctx.getSystemService(PowerManager.class).isInteractive(); }

    @SuppressWarnings("deprecation")
    void bringToFront() {
        if (!screenOn()) {
            PowerManager.WakeLock w = ctx.getSystemService(PowerManager.class).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "cine:pantalla");
            w.acquire(3000);
        }
        if (activity != null) return;
        if (!Settings.canDrawOverlays(ctx) && !screenOn()) return;
        try {
            ctx.startActivity(new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (Exception ignored) { }
    }

    void setLocked(boolean on) {
        locked = on;
        if (activity != null) activity.onLockChanged();
        else if (on) guard(0);
        changed();
    }

    // ---- Órdenes (iPhone y biblioteca de la tablet) --------------------------------------------

    private static int i(String s, int def) { try { return Integer.parseInt(s); } catch (Exception e) { return def; } }
    private static long l(String s, long def) { try { return Long.parseLong(s); } catch (Exception e) { return def; } }

    void command(Map<String, String> q) {
        String c = q.getOrDefault("c", ""), id = q.getOrDefault("id", "");
        Library.Video v = lib.byId.get(id);
        Playlist p = list(q.getOrDefault("list", ""));
        int at = i(q.get("at"), -1), to = i(q.get("to"), -1);
        switch (c) {
            case "play": if (v == null) fail("Ese vídeo ya no está"); else playNow(v, l(q.get("from"), -1)); break;
            case "show_video":
                if (activity != null && current != null && current.id.equals(id)) activity.returnToVideo();
                break;
            case "resume": toggle(true); break;
            case "pause": toggle(false); break;
            case "seek": seek(l(q.get("ms"), pos())); break;
            case "skip": seek(pos() + l(q.get("ms"), 0)); break;
            case "next": next(false); break;
            case "stop": played.clear(); stop(); break;
            case "lock": setLocked(true); break;
            case "unlock": setLocked(false); break;
            case "volume":
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(i(q.get("v"), 5),
                    audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))), 0);
                break;
            case "audio": if (opened) mp.setAudioTrack(i(q.get("t"), -1)); break;
            case "subs": if (opened) mp.setSpuTrack(i(q.get("t"), -1)); break;
            case "repeat":
                repeat = Arrays.asList("one", "all").contains(q.get("v")) ? q.get("v") : "off";
                prefs.edit().putString("repeat", repeat).apply();
                break;
            case "autonext":
                autoNext = "1".equals(q.get("v"));
                prefs.edit().putBoolean("autoNext", autoNext).apply();
                break;
            case "q_next": if (v != null) queue.add(0, id); break;
            case "q_add": if (v != null) queue.add(id); break;
            case "q_del": if (at >= 0 && at < queue.size() && queue.get(at).equals(id)) queue.remove(at); break;
            case "q_move": move(queue, at, to, id); break;
            case "q_play":
                if (at >= 0 && at < queue.size() && queue.get(at).equals(id)) {
                    for (int k = 0; k < at; k++) played.add(queue.remove(0));
                    next(false);
                }
                break;
            case "q_clear": queue.clear(); break;
            case "l_new": {
                Playlist n = new Playlist();
                n.id = random(8);
                n.name = name(q);
                if (v != null) n.items.add(id);
                lists.add(n);
                saveLists();
                break;
            }
            case "l_name": if (p != null) { p.name = name(q); saveLists(); } break;
            case "l_drop": if (p != null) { lists.remove(p); saveLists(); } break;
            case "l_add": if (p != null && v != null) { p.items.add(id); saveLists(); } break;
            case "l_del": if (p != null && at >= 0 && at < p.items.size() && p.items.get(at).equals(id)) { p.items.remove(at); saveLists(); } break;
            case "l_move": if (p != null) { move(p.items, at, to, id); saveLists(); } break;
            case "l_play": if (p != null) playList(p, Math.max(0, at), "1".equals(q.get("shuffle"))); break;
            case "l_queue": if (p != null) for (String s : p.items) if (lib.byId.containsKey(s)) queue.add(s); break;
            case "folder": {   // sin ruta: toda la tablet
                String path = q.get("path");
                File f = path == null ? null : lib.allowed(path);
                if (path != null && f == null) { fail("No se puede usar esa carpeta"); break; }
                prefs.edit().putString("folder", f == null ? null : f.getPath()).apply();
                lib.setFolder(f == null ? null : f.getPath());
                break;
            }
            case "rescan": lib.rescan(); break;
            // Solo desde la propia tablet; ver HttpServer.
            case "ui": if (activity != null) activity.openPanel(q.getOrDefault("v", "")); break;
        }
        changed();
    }

    private static String name(Map<String, String> q) {
        String n = q.getOrDefault("name", "").trim();
        if (n.length() > 60) n = n.substring(0, 60);
        return n.isEmpty() ? "Lista" : n;
    }

    private static void move(List<String> l, int at, int to, String id) {
        if (at < 0 || at >= l.size() || to < 0 || to >= l.size() || !l.get(at).equals(id)) return;
        l.add(to, l.remove(at));
    }

    // ---- JSON ----------------------------------------------------------------------------------

    JSONObject stateJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("lib", lib.version).put("locked", locked).put("visible", activity != null)
            .put("canReturnToVideo", activity != null && activity.canReturnToVideo())
            .put("vol", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            .put("volMax", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            .put("repeat", repeat).put("autoNext", autoNext).put("error", error).put("errorNo", errorNo)
            .put("queue", new JSONArray(queue))
            .put("battery", ctx.getSystemService(BatteryManager.class).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        Library.Video n = peekNext();
        o.put("next", n == null ? JSONObject.NULL : n.id);
        if (current != null) {
            o.put("id", current.id).put("title", current.title).put("thumb", current.thumb)
                .put("playing", wantPlay).put("pos", pos()).put("dur", dur());
            if (opened) {
                o.put("audio", tracks(mp.getAudioTracks())).put("audioCur", mp.getAudioTrack());
                o.put("subs", tracks(mp.getSpuTracks())).put("subsCur", mp.getSpuTrack());
            }
        }
        return o;
    }

    private static JSONArray tracks(MediaPlayer.TrackDescription[] ts) throws JSONException {
        JSONArray a = new JSONArray();
        if (ts != null) for (MediaPlayer.TrackDescription t : ts)
            if (t.id >= 0) a.put(new JSONObject().put("id", t.id).put("name", t.name));
        return a;
    }

    JSONObject libraryJson() throws JSONException {
        JSONArray a = new JSONArray();
        JSONObject r = new JSONObject().put("lib", lib.version).put("access", android.os.Environment.isExternalStorageManager());
        String folder = lib.folder;
        if (folder != null) r.put("folder", new File(folder).getName()).put("folderPath", folder).put("folderOk", new File(folder).isDirectory());
        for (Library.Video v : lib.videos)
            a.put(new JSONObject().put("id", v.id).put("title", v.title).put("folder", v.folder).put("dur", v.dur)
                .put("thumb", v.thumb).put("pos", prefs.getLong("pos_" + v.id, 0)));
        return r.put("videos", a).put("lists", listsJson());
    }
}
