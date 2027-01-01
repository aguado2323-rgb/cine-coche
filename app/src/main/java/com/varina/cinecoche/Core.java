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
import android.os.SystemClock;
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
    private int volumeLimit() {
        return Math.min(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), prefs.getInt("volumeLimit", Integer.MAX_VALUE));
    }
    private void applyLimit() {
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) > volumeLimit())
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, volumeLimit(), 0);
    }
    int brightness; // -1: ajuste del sistema; 5–100: brillo de VMCinema
    private int unmutedVolume = 1;
    private long timerDeadline;
    private boolean stopAfterVideo;
    private boolean tripActive;
    private final Set<String> favorites = new HashSet<>();
    private final List<String> recent = new ArrayList<>();

    private void loadCollection() {
        favorites.addAll(prefs.getStringSet("favorites", Collections.emptySet()));
        try {
            JSONArray a = new JSONArray(prefs.getString("recent", "[]"));
            for (int j = 0; j < a.length() && j < 50; j++) recent.add(a.getString(j));
        } catch (JSONException ignored) { }
    }

    private void remember(Library.Video v) {
        if (!recent.isEmpty() && recent.get(0).equals(v.id)) return;
        recent.remove(v.id);
        recent.add(0, v.id);
        if (recent.size() > 50) recent.remove(recent.size() - 1);
        prefs.edit().putString("recent", new JSONArray(recent).toString()).apply();
        lib.invalidate();
    }

    private void toggleFavorite(String id) {
        if (!favorites.remove(id)) favorites.add(id);
        prefs.edit().putStringSet("favorites", new HashSet<>(favorites)).apply();
        lib.invalidate();
    }

    private void startTrip(String csv) {
        if (csv == null || csv.length() > 12000) { fail("Selección de viaje no válida"); return; }
        List<String> ids = Arrays.asList(csv.split(","));
        if (ids.isEmpty() || ids.size() > 100 || new HashSet<>(ids).size() != ids.size()) {
            fail("Selección de viaje no válida"); return;
        }
        // Validar toda la selección antes de tocar la cola existente.
        for (String id : ids) {
            Library.Video v = lib.byId.get(id);
            if (v == null || !new File(v.path).isFile()) {
                fail("La biblioteca ha cambiado. Prepara otra selección"); return;
            }
        }
        cancelTimer();
        tripActive = true;
        queue.clear();
        queue.addAll(ids);
        played.clear();
        String first = queue.remove(0);
        played.add(first);
        play(lib.byId.get(first), 0);
    }
    private final Runnable timer = () -> {
        timerDeadline = 0;
        if (current != null) toggle(false);
        changed();
    };

    void cancelTimer() {
        main.removeCallbacks(timer);
        timerDeadline = 0;
        stopAfterVideo = false;
    }

    private void setTimer(int minutes) {
        cancelTimer();
        if (minutes > 0) {
            long delay = Math.min(240, minutes) * 60000L;
            timerDeadline = SystemClock.elapsedRealtime() + delay;
            main.postDelayed(timer, delay);
        }
    }

    /** Handler usa uptime: comprobar también el reloj real al volver del reposo. */
    void checkTimer() {
        if (timerDeadline > 0 && timerDeadline <= SystemClock.elapsedRealtime()) {
            main.removeCallbacks(timer);
            timer.run();
        }
    }

    private boolean attached, opened, pauseOnVout;
    private long lastPos, lastDur, lastSaved;
    /** Lo que ya ha sonado desde la cola, para "repetir todo". */
    private final List<String> played = new ArrayList<>();

    private final AudioFocusRequest focus;
    private boolean hasFocus, resumeOnGain;
    private String restoreId;
    private int restoredAudio = -1, restoredSubs = -2;
    private int progressVersion;
    private String queueVersion = random(12);
    private String lastSession;
    private List<String> previousQueue = Collections.emptyList();

    Core(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("cine", Context.MODE_PRIVATE);
        lib = new Library(c, prefs.getString("folder", null));
        audio = c.getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener(this::audioChanged, main).build();
        String t = prefs.getString("token", null);
        if (t == null) prefs.edit().putString("token", t = random(16)).apply();
        token = t;
        repeat = prefs.getString("repeat", "off");
        autoNext = prefs.getBoolean("autoNext", true);
        brightness = prefs.getInt("brightness", -1);
        loadLists();
        loadCollection();
        vlc = new LibVLC(c, new ArrayList<>(Arrays.asList("--audio-time-stretch", "--audio-language=spa,es")));
        mp = new MediaPlayer(vlc);
        mp.setEventListener(this::onVlc);
        loadSession();
        lib.onScanned = this::restoreSession;
    }

    private void audioChanged(int change) {
        if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (resumeOnGain && attached && current != null) toggle(true);
            return;
        }
        boolean transientLoss = change != AudioManager.AUDIOFOCUS_LOSS;
        boolean resume = transientLoss && (wantPlay || resumeOnGain);
        if (wantPlay) { wantPlay = false; mp.pause(); savePos(); changed(); }
        resumeOnGain = resume;
        if (!transientLoss) abandonFocus();
    }

    private boolean takeFocus() {
        if (!hasFocus) hasFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!hasFocus) { wantPlay = false; fail("Audio ocupado. Pulsa reproducir para volver a intentar"); }
        return hasFocus;
    }

    private void abandonFocus() {
        resumeOnGain = false;
        if (hasFocus) audio.abandonAudioFocusRequest(focus);
        hasFocus = false;
    }

    private void loadSession() {
        try {
            JSONObject o = new JSONObject(prefs.getString("session", "{}"));
            restoreId = o.optString("id", null);
            tripActive = o.optBoolean("tripActive");
            locked = o.optBoolean("locked") && prefs.contains("pin");
            restoredAudio = o.optInt("audio", -1);
            restoredSubs = o.optInt("subs", -2);
            JSONArray q = o.optJSONArray("queue"), h = o.optJSONArray("played");
            if (q != null) for (int j=0;j<q.length();j++) queue.add(q.getString(j));
            if (h != null) for (int j=0;j<h.length();j++) played.add(h.getString(j));
        } catch (JSONException e) { android.util.Log.w("VMCinema","Sesión dañada", e); }
    }

    private void saveSession() {
        if (!queue.equals(previousQueue)) {
            previousQueue = new ArrayList<>(queue);
            queueVersion = random(12);
        }
        try {
            String json = new JSONObject().put("id", current == null ? restoreId : current.id)
                .put("queue", new JSONArray(queue)).put("played", new JSONArray(played))
                .put("locked", locked).put("tripActive", tripActive).put("audio", restoredAudio).put("subs", restoredSubs).toString();
            if (!json.equals(lastSession)) {
                prefs.edit().putString("session", json).apply();
                lastSession = json;
            }
        } catch (JSONException e) { android.util.Log.w("VMCinema","Error al guardar sesión", e); }
    }

    private void restoreSession() {
        if (current != null) {
            Library.Video updated = lib.byId.get(current.id);
            if (updated != null && !updated.path.equals(current.path)) {
                current = updated;
                changed();
            }
            return;
        }
        if (restoreId == null) return;
        Library.Video v = lib.byId.get(restoreId);
        if (v == null) return;
        current = v;
        restoreId = null;
        lastPos = prefs.getLong("pos_" + v.id, 0);
        lastDur = v.dur;
        wantPlay = false;
        if (attached) open();
        changed();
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
                if (opened && e.getVoutCount() > 0) {
                    if (restoredAudio >= 0 && mp.getAudioTrack() != restoredAudio) mp.setAudioTrack(restoredAudio);
                    if (restoredSubs >= -1 && mp.getSpuTrack() != restoredSubs) mp.setSpuTrack(restoredSubs);
                }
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
        if (current != null && !current.id.equals(v.id)) stopAfterVideo = false;
        savePos();
        if (from < 0) from = prefs.getLong("pos_" + v.id, 0);
        restoreId = null;
        restoredAudio = -1; restoredSubs = -2;
        current = v;
        remember(v);
        saveSession();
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
        if (wantPlay && !takeFocus()) { opened = false; return; }
        if (!wantPlay) mp.setVolume(0);
        else mp.setVolume(100);
        applyLimit();
        mp.play();
    }

    void toggle(boolean play) {
        if (current == null) return;
        resumeOnGain = false;
        wantPlay = play;
        if (!play) abandonFocus();
        if (!attached) { if (play) bringToFront(); }
        else if (!opened) open();
        else if (play && takeFocus()) { pauseOnVout = false; mp.setVolume(100); mp.play(); }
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
        savePos();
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
        progressVersion++;
    }

    void stop() {
        savePos();
        opened = false;
        mp.stop();
        current = null;
        tripActive = false;
        restoreId = null;
        abandonFocus();
        saveSession();
        wantPlay = false;
        changed();
    }

    private void onEnd() {
        if (current == null) return;
        progressVersion++;
        prefs.edit().remove("pos_" + current.id).apply();
        lastPos = 0;
        if (stopAfterVideo) {
            cancelTimer();
            stop();
            return;
        }
        if (!tripActive && repeat.equals("one")) { play(current, 0); return; }
        next(true);
    }

    /** El que toca después: primero la cola, luego el siguiente de la misma carpeta. */
    Library.Video peekNext() {
        for (String id : queue) { Library.Video v = lib.byId.get(id); if (v != null) return v; }
        if (tripActive) return null;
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
        if (n == null && !tripActive && repeat.equals("all") && !played.isEmpty()) {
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
        tripActive = false;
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
        lib.invalidate();
    }

    // ---- Pantalla y bloqueo ------------------------------------------------------------------

    void attach(MainActivity a, VLCVideoLayout view) {
        activity = a;
        checkTimer();
        mp.attachViews(view, null, true, false);
        attached = true;
        if (current != null) open();
        changed();
    }

    void detach(boolean closing) {
        savePos();
        if (JourneyPolicy.shouldPauseWhenDetached(locked)) wantPlay = false;
        opened = false;
        if (!closing) mp.stop();
        mp.detachViews();
        abandonFocus();
        saveSession();
        attached = false;
        activity = null;
        if (locked && !closing) guard(0);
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
        saveSession();
        if (activity != null) activity.onLockChanged();
        else if (on) guard(0);
        changed();
    }

    // ---- Órdenes (iPhone y biblioteca de la tablet) --------------------------------------------

    private static int i(String s, int def) { try { return Integer.parseInt(s); } catch (Exception e) { return def; } }
    private static long l(String s, long def) { try { return Long.parseLong(s); } catch (Exception e) { return def; } }

    void command(Map<String, String> q) {
        String c = q.getOrDefault("c", ""), id = q.getOrDefault("id", "");
        RemoteService service = RemoteService.instance;
        if (service == null || service.isEnding() || activity == null) { fail("El viaje está finalizando"); return; }
        checkTimer();
        Library.Video v = lib.byId.get(id);
        Playlist p = list(q.getOrDefault("list", ""));
        int at = i(q.get("at"), -1), to = i(q.get("to"), -1);
        switch (c) {
            case "play": if (v == null) fail("Ese vídeo ya no está"); else playNow(v, l(q.get("from"), -1)); break;
            case "show_video":
                if (activity != null && current != null && current.id.equals(id)) activity.returnToVideo();
                break;
            case "end_journey":
                if (service != null) service.endJourney();
                else fail("El mando no está activo");
                break;
            case "keep_remote":
                prefs.edit().putBoolean("keepRemoteWhenScreenOff", "1".equals(q.get("v"))).apply();
                if (service != null) service.updateWake();
                break;
            case "brightness":
                int b = i(q.get("v"), -1);
                brightness = b < 0 ? -1 : Math.max(5, Math.min(100, b));
                prefs.edit().putInt("brightness", brightness).apply();
                if (activity != null) activity.applyBrightness();
                break;
            case "limit":
                int limit = i(q.get("v"), -1);
                if (limit < 0) prefs.edit().remove("volumeLimit").apply();
                else prefs.edit().putInt("volumeLimit", Math.min(limit,audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))).apply();
                applyLimit();
                break;
            case "mute":
                int volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
                if (volume > 0) unmutedVolume = volume;
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume == 0 ?
                    Math.min(unmutedVolume, volumeLimit()) : 0, 0);
                break;
            case "timer":
                setTimer(i(q.get("minutes"), 0));
                break;
            case "finish_video":
                if (current == null) { fail("Primero elige un vídeo"); break; }
                cancelTimer(); stopAfterVideo = true; break;
            case "favorite": if (v != null) toggleFavorite(id); break;
            case "trip_start": startTrip(q.get("ids")); break;
            case "restart": if (current != null) { seek(0); toggle(true); } break;
            case "resume": toggle(true); break;
            case "pause": toggle(false); break;
            case "seek": seek(l(q.get("ms"), pos())); break;
            case "skip": seek(pos() + l(q.get("ms"), 0)); break;
            case "next": next(false); break;
            case "stop": played.clear(); cancelTimer(); stop(); break;
            case "lock": if (activity != null) activity.lockHere(); else fail("Abre VMCinema en la tablet"); break;
            case "unlock": if (activity != null) activity.unlockHere(); else setLocked(false); break;
            case "volume":
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(i(q.get("v"), 5),
                    volumeLimit())), 0);
                break;
            case "audio": if (opened) mp.setAudioTrack(restoredAudio = i(q.get("t"), -1)); break;
            case "subs": if (opened) mp.setSpuTrack(restoredSubs = i(q.get("t"), -1)); break;
            case "repeat":
                tripActive = false;
                repeat = Arrays.asList("one", "all").contains(q.get("v")) ? q.get("v") : "off";
                prefs.edit().putString("repeat", repeat).apply();
                break;
            case "autonext":
                tripActive = false;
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
            case "q_save": {
                if (queue.isEmpty() || !queueVersion.equals(q.get("version"))) {
                    fail("La cola ha cambiado. Vuelve a guardarla"); break;
                }
                Playlist n = new Playlist();
                n.id = random(8);
                n.name = name(q);
                n.items.addAll(queue);
                lists.add(n);
                saveLists();
                queueVersion = random(12);
                break;
            }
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
        saveSession();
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
        checkTimer();
        JSONObject o = new JSONObject();
        RemoteService service = RemoteService.instance;
        BatteryManager bm = ctx.getSystemService(BatteryManager.class);
        o.put("ending", service != null && service.isEnding())
            .put("wifiState", RemoteService.wifiState)
            .put("charging", bm.isCharging())
            .put("screenOn", screenOn())
            .put("keepRemote", prefs.getBoolean("keepRemoteWhenScreenOff", true))
            .put("brightness", brightness)
            .put("timerRemaining", JourneyPolicy.remaining(timerDeadline, SystemClock.elapsedRealtime()))
            .put("stopAfterVideo", stopAfterVideo).put("tripActive", tripActive);
        o.put("queueVersion", queueVersion).put("progress", progressVersion)
            .put("pinned", activity != null && activity.pinned());
        o.put("lib", lib.version).put("locked", locked).put("visible", activity != null)
            .put("canReturnToVideo", activity != null && activity.canReturnToVideo())
            .put("vol", audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            .put("volMax", volumeLimit()).put("systemMax",audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            .put("repeat", repeat).put("autoNext", autoNext).put("error", error).put("errorNo", errorNo)
            .put("queue", new JSONArray(queue))
            .put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        Library.Video n = peekNext();
        o.put("next", n == null ? JSONObject.NULL : n.id);
        if (current != null) {
            o.put("id", current.id).put("title", current.title).put("thumb", current.thumb)
                .put("playing", wantPlay).put("preparing", wantPlay && !attached).put("pos", pos()).put("dur", dur());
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

    JSONObject positionsJson() throws JSONException {
        JSONObject positions = new JSONObject();
        for (Library.Video v : lib.videos) {
            long pos = prefs.getLong("pos_" + v.id, 0);
            if (pos > 0) positions.put(v.id, pos);
        }
        return new JSONObject().put("progress", progressVersion).put("positions", positions);
    }

    JSONObject libraryJson() throws JSONException {
        JSONArray a = new JSONArray();
        JSONObject r = new JSONObject().put("progress", progressVersion).put("lib", lib.version).put("access", android.os.Environment.isExternalStorageManager());
        String folder = lib.folder;
        if (folder != null) r.put("folder", new File(folder).getName()).put("folderPath", folder).put("folderOk", new File(folder).isDirectory());
        for (Library.Video v : lib.videos)
            a.put(new JSONObject().put("id", v.id).put("title", v.title).put("group", Long.toHexString(Library.hash(folder(v)))).put("folder", v.folder).put("dur", v.dur)
                .put("thumb", v.thumb).put("pos", prefs.getLong("pos_" + v.id, 0))
                .put("modified", v.modified).put("favorite", favorites.contains(v.id)).put("recent", recent.indexOf(v.id)));
        return r.put("videos", a).put("lists", listsJson());
    }
}
