package com.varina.cinecoche;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import java.io.File;
import java.io.FileOutputStream;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Busca los vídeos guardados en la tablet y prepara sus miniaturas. */
class Library {
    static final Set<String> EXT = new HashSet<>(Arrays.asList((
        "3g2 3gp 3gp2 3gpp amv asf avi divx drc dv f4v flv gvi gxf h264 h265 hevc iso m1v m2t m2ts m2v m4v mkv mov "
        + "mp2v mp4 mp4v mpe mpeg mpeg1 mpeg2 mpeg4 mpg mpv2 mts mtv mxf nsv nuv ogg ogm ogv ogx ps rec rm rmvb tod "
        + "ts tts vob vro webm wm wmv wtv xesc").split(" ")));

    static class Video {
        String id, path, title, folder;
        long size, modified;
        volatile long dur;
        volatile boolean thumb;
    }

    private final Context ctx;
    private final File thumbs;
    private final ExecutorService thumbExec = Executors.newSingleThreadExecutor();
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "biblioteca");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    volatile List<Video> videos = Collections.emptyList();
    volatile Map<String, Video> byId = Collections.emptyMap();
    /** Cambia cada vez que hay algo nuevo que enseñar. */
    volatile int version = 1;
    Runnable onScanned;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.concurrent.Semaphore slots = new java.util.concurrent.Semaphore(2);
    synchronized void invalidate() { version++; }
    private volatile int scanNo;
    /** Carpeta elegida para las películas, o null para buscar en toda la tablet. */
    volatile String folder;

    Library(Context c, String folder) {
        ctx = c;
        this.folder = folder;
        thumbs = new File(c.getCacheDir(), "thumbs");
        thumbs.mkdirs();
    }

    void rescan() {
        final int no = ++scanNo;
        exec.execute(() -> {
            if (no != scanNo) return;
            List<Video> out = new ArrayList<>();
            String only = folder;
            if (only != null) {
                File d = new File(only);
                walk(d, d, d.getName(), out, 1);
            } else for (StorageVolume v : volumes()) walk(v.getDirectory(), v.getDirectory(), v.getDescription(ctx), out, 0);
            Collections.sort(out, (a, b) -> {
                int c = natural(a.folder, b.folder);
                if (c == 0) c = new File(a.path).getParent().compareTo(new File(b.path).getParent());
                if (c == 0) c = natural(a.title, b.title);
                return c != 0 ? c : a.path.compareTo(b.path);
            });
            preserveIds(out);
            Map<String, Video> m = new HashMap<>();
            for (Video v : out) {
                v.modified = new File(v.path).lastModified();
                m.put(v.id, v);
                File t = thumbFile(v.id), d = new File(thumbs, v.id + ".dur");
                v.thumb = t.length() > 0;
                if (d.exists()) try { v.dur = Long.parseLong(new String(java.nio.file.Files.readAllBytes(d.toPath()))); } catch (Exception e) { v.dur = 0; }
            }
            boolean same = out.size() == videos.size();
            for (int i = 0; same && i < out.size(); i++) same = out.get(i).id.equals(videos.get(i).id) && out.get(i).path.equals(videos.get(i).path);
            if (no != scanNo) return;
            byId = m;
            videos = out;
            if (!same) invalidate();
            main.post(() -> { if (no == scanNo && onScanned != null) onScanned.run(); });
            pruneCache(m);
            // Aparte, para que una miniatura lenta no retrase el cambio de carpeta.
            thumbExec.execute(() -> {
                for (Video v : out) {
                    if (no != scanNo) return;
                    // Hay ficheros con los que Android se queda colgado: a los 30 s se pasa al siguiente.
                    if (thumbFile(v.id).exists() && new File(thumbs, v.id + ".dur").exists()) continue;
                    if (!slots.tryAcquire()) {
                        android.util.Log.w("VMCinema", "Miniaturas ocupadas, reintentar al actualizar");
                        return;
                    }
                    Thread t = new Thread(() -> {
                        try { makeThumb(v); } finally { slots.release(); }
                    }, "miniatura");
                    t.setPriority(Thread.MIN_PRIORITY);
                    t.start();
                    try { t.join(30000); } catch (InterruptedException e) { return; }
                }
            });
        });
    }

    // Conserva los ID anteriores al renombrar dentro de una carpeta si el sistema
    // de archivos mantiene el inodo, la longitud y la fecha. Evita unir copias.
    private void preserveIds(List<Video> found) {
        android.content.SharedPreferences index = ctx.getSharedPreferences("video_ids", Context.MODE_PRIVATE);
        android.content.SharedPreferences.Editor updates = index.edit();
        Set<String> reserved = new HashSet<>();
        for (Video v : found) reserved.add(v.id);
        Set<String> assigned = new HashSet<>();
        for (Video v : found) {
            try {
                android.system.StructStat st = android.system.Os.stat(v.path);
                if (st.st_ino <= 0) continue;
                String key = Long.toHexString(hash(new File(v.path).getParent() + "|" + st.st_ino
                        + "|" + v.size + "|" + st.st_mtime));
                String old = index.getString(key, null);
                if (old != null && !reserved.contains(old) && !assigned.contains(old)) v.id = old;
                assigned.add(v.id);
                if (!v.id.equals(old)) updates.putString(key, v.id);
            } catch (android.system.ErrnoException ignored) {
                // Se sigue usando el ID de la ruta original.
            }
        }
        updates.apply();
    }

    private void pruneCache(Map<String, Video> active) {
        File[] files = thumbs.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - 7L * 86400000;
        long bytes = 0;
        List<File> unused = new ArrayList<>();
        for (File f : files) {
            String name = f.getName();
            if (!name.endsWith(".jpg") && !name.endsWith(".dur")) continue;
            bytes += f.length();
            if (!active.containsKey(name.substring(0, name.length()-4))) unused.add(f);
        }
        unused.sort(Comparator.comparingLong(File::lastModified));
        for (File f : unused) {
            if (bytes <= 128L * 1024 * 1024 && f.lastModified() >= cutoff) break;
            long size = f.length();
            if (f.delete()) bytes -= size;
        }
    }

    void setFolder(String path) {
        folder = path;
        invalidate();
        rescan();
    }

    private List<StorageVolume> volumes() {
        List<StorageVolume> r = new ArrayList<>();
        for (StorageVolume v : ctx.getSystemService(StorageManager.class).getStorageVolumes())
            if (v.getDirectory() != null && Environment.MEDIA_MOUNTED.equals(v.getState())) r.add(v);
        return r;
    }

    /** La carpeta, si existe y está dentro de la memoria de la tablet, de una tarjeta o de un USB. */
    File allowed(String path) {
        try {
            File f = new File(path).getCanonicalFile();
            for (StorageVolume v : volumes()) {
                File r = v.getDirectory().getCanonicalFile();
                if ((f.equals(r) || f.getPath().startsWith(r.getPath() + "/")) && f.isDirectory()) return f;
            }
        } catch (java.io.IOException | SecurityException ignored) { }
        return null;
    }

    /** Contenido de una carpeta para el selector. Sin ruta, las memorias que hay. */
    org.json.JSONObject browse(String path) throws org.json.JSONException {
        org.json.JSONArray a = new org.json.JSONArray();
        org.json.JSONObject o = new org.json.JSONObject();
        File d = path == null ? null : allowed(path);
        List<StorageVolume> vs = volumes();
        if (d == null && vs.size() == 1) d = vs.get(0).getDirectory();
        if (d == null) {
            for (StorageVolume v : vs) a.put(dir(v.getDirectory(), v.getDescription(ctx)));
            return o.put("name", "Memorias").put("dirs", a);
        }
        o.put("name", d.getName()).put("path", d.getPath()).put("videos", count(d, 0));
        for (StorageVolume v : vs) if (v.getDirectory().equals(d)) {
            o.put("root", true).put("name", v.getDescription(ctx));
            if (vs.size() > 1) o.put("up", "");
        }
        if (!o.optBoolean("root")) o.put("up", d.getParent());
        File[] fs = d.listFiles(f -> f.isDirectory() && !f.getName().startsWith("."));
        if (fs != null) {
            Arrays.sort(fs, (x, y) -> natural(x.getName(), y.getName()));
            for (File f : fs) if (!(o.optBoolean("root") && f.getName().equals("Android"))) a.put(dir(f, f.getName()));
        }
        return o.put("dirs", a);
    }

    private org.json.JSONObject dir(File f, String name) throws org.json.JSONException {
        return new org.json.JSONObject().put("name", name).put("path", f.getPath()).put("videos", count(f, 0));
    }

    private static boolean isVideo(String n) {
        int dot = n.lastIndexOf('.');
        return dot > 0 && n.charAt(0) != '.' && EXT.contains(n.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static int count(File d, int depth) {
        File[] fs = depth > 12 ? null : d.listFiles();
        int n = 0;
        if (fs != null) for (File f : fs) {
            if (f.getName().startsWith(".")) continue;
            if (isVideo(f.getName()) && f.isFile()) n++;
            else if (f.isDirectory()) n += count(f, depth + 1);
        }
        return n;
    }

    private void walk(File root, File dir, String rootName, List<Video> out, int depth) {
        File[] fs = dir.listFiles();
        if (fs == null || depth > 12) return;
        for (File f : fs) {
            String n = f.getName();
            if (n.startsWith(".")) continue;
            if (f.isDirectory()) {
                // Ni datos de otras apps ni los vídeos grabados con la cámara.
                if (depth == 0 && (n.equalsIgnoreCase("Android") || n.equalsIgnoreCase("DCIM"))) continue;
                walk(root, f, rootName, out, depth + 1);
                continue;
            }
            if (!isVideo(n) || f.length() == 0) continue;
            int dot = n.lastIndexOf('.');
            Video v = new Video();
            v.path = f.getAbsolutePath();
            v.size = f.length();
            v.id = Long.toHexString(hash(v.path + "|" + v.size));
            v.title = clean(n.substring(0, dot));
            v.folder = dir.equals(root) ? rootName : dir.getName();
            out.add(v);
        }
    }

    static String clean(String s) {
        String t = s.replace('_', ' ');
        if (t.indexOf(' ') < 0) t = t.replace('.', ' ');
        t = t.replaceAll("(?i)[\\[(]?\\b(2160p|1080p|720p|480p|4k|uhd|bluray|bdrip|brrip|web-?dl|webrip|hdtv|dvdrip|x26[45]|h ?26[45]|hevc|xvid)\\b.*$", "");
        t = t.replaceAll("\\s+", " ").replaceAll("[\\s\\-\\[(]+$", "").trim();
        return t.isEmpty() ? s : t;
    }

    static long hash(String s) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < s.length(); i++) { h ^= s.charAt(i); h *= 0x100000001b3L; }
        return h;
    }

    /** "Capítulo 2" antes que "Capítulo 10". */
    static int natural(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            char x = a.charAt(i), y = b.charAt(j);
            if (Character.isDigit(x) && Character.isDigit(y)) {
                int si = i, sj = j;
                while (i < a.length() && Character.isDigit(a.charAt(i))) i++;
                while (j < b.length() && Character.isDigit(b.charAt(j))) j++;
                int c = new java.math.BigInteger(a.substring(si, i)).compareTo(new java.math.BigInteger(b.substring(sj, j)));
                if (c != 0) return c;
            } else {
                int c = Character.compare(Character.toLowerCase(x), Character.toLowerCase(y));
                if (c != 0) return c;
                i++; j++;
            }
        }
        return (a.length() - i) - (b.length() - j);
    }

    File thumbFile(String id) { return new File(thumbs, id + ".jpg"); }

    private void makeThumb(Video v) {
        File f = thumbFile(v.id), d = new File(thumbs, v.id + ".dur");
        if (f.exists() && d.exists()) return;
        long dur = 0;
        byte[] jpg = new byte[0];
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(v.path);
            String s = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (s != null) dur = Long.parseLong(s);
            Bitmap b = r.getScaledFrameAtTime(dur * 150, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 270);
            if (b != null) {
                java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.JPEG, 80, o);
                jpg = o.toByteArray();
            }
        } catch (Throwable e) {
            // Formato que Android no conoce (VLC sí lo reproduce): se queda sin miniatura.
        }
        try { r.release(); } catch (Throwable ignored) { }
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(jpg); } catch (Exception ignored) { }
        try (FileOutputStream o = new FileOutputStream(d)) { o.write(Long.toString(dur).getBytes()); } catch (Exception ignored) { }
        v.dur = dur;
        v.thumb = jpg.length > 0;
        invalidate();
    }
}
