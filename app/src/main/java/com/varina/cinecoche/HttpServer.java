package com.varina.cinecoche;

import android.net.Uri;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Servidor web mínimo: sirve el mando y recibe sus órdenes. Sin la clave del QR no contesta nada. */
class HttpServer {
    static final int PORT = 8080;
    private final Core core;
    private ServerSocket ss;
    private final ExecutorService pool = new ThreadPoolExecutor(0, 24, 30, TimeUnit.SECONDS, new SynchronousQueue<>());

    HttpServer(Core c) { core = c; }

    void start() throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(PORT));
        Thread t = new Thread(() -> {
            while (!ss.isClosed()) {
                try {
                    Socket s = ss.accept();
                    try { pool.execute(() -> serve(s)); } catch (RejectedExecutionException e) { s.close(); }
                } catch (IOException e) { /* cerrado o conexión fallida */ }
            }
        }, "http");
        t.start();
    }

    void stop() { closed = true; try { ss.close(); } catch (IOException ignored) { } pool.shutdownNow(); }

    private void serve(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(10000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            String[] req = line(in).split(" ");
            long len = 0;
            int headerBytes = 0;
            for (String h; !(h = line(in)).isEmpty(); ) {
                headerBytes += h.length();
                if (headerBytes > 32768) throw new IOException("Cabeceras demasiado grandes");
                if (h.toLowerCase(Locale.ROOT).startsWith("content-length:")) len = Long.parseLong(h.substring(15).trim());
            }
            if (req.length >= 2 && req[0].equals("POST") && req[1].startsWith("/api/upload?")) {
                receive(Uri.parse("http://x" + req[1]), len, in, sock.getOutputStream());
                return;
            }
            if (len < 0 || len > 65536) throw new IOException("Petición demasiado grande");
            for (int i = 0; i < Math.min(len, 65536); i++) if (in.read() < 0) break;
            OutputStream out = new BufferedOutputStream(sock.getOutputStream());
            if (req.length < 2) return;
            handle(req[0], Uri.parse("http://x" + req[1]), sock.getInetAddress().isLoopbackAddress(), out);
            out.flush();
        } catch (Exception ignored) { }
    }

    private final java.util.concurrent.atomic.AtomicBoolean uploading = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean closed;

    private void receive(Uri uri, long size, InputStream in, OutputStream out) throws Exception {
        String key = uri.getQueryParameter("k");
        if (key == null || !java.security.MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), core.token.getBytes(StandardCharsets.UTF_8))) {
            send(out,403,"text/plain",new byte[0],false); return;
        }
        String name = uri.getQueryParameter("name");
        if (!Transfer.valid(name,size,Library.EXT)) { send(out,400,"text/plain",new byte[0],false); return; }
        if (!uploading.compareAndSet(false,true)) { send(out,409,"text/plain",new byte[0],false); return; }
        File tmp = null;
        try {
            File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MOVIES),"VMCinema");
            if (!android.os.Environment.isExternalStorageManager() || !dir.equals(dir.getCanonicalFile()) ||
                (!dir.isDirectory() && !dir.mkdirs())) { send(out,403,"text/plain",new byte[0],false); return; }
            File target = new File(dir,name);
            if (target.exists()) { send(out,409,"text/plain",new byte[0],false); return; }
            if (dir.getUsableSpace() < size + 256L*1024*1024) { send(out,507,"text/plain",new byte[0],false); return; }
            tmp = File.createTempFile(".incoming-", ".part", dir);
            try (OutputStream file = new BufferedOutputStream(new FileOutputStream(tmp))) {
                Transfer.copy(in,file,size,()->closed);
            }
            android.media.MediaMetadataRetriever meta = new android.media.MediaMetadataRetriever();
            try {
                meta.setDataSource(tmp.getPath());
                if (!"yes".equals(meta.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))) throw new IOException();
            } catch (Exception e) { send(out,422,"text/plain",new byte[0],false); return; }
            finally { meta.release(); }
            if (closed) return;
            java.nio.file.Files.move(tmp.toPath(),target.toPath());
            core.main.post(core.lib::rescan);
            json(out,new JSONObject().put("saved",true));
        } finally {
            if (tmp != null && tmp.exists()) tmp.delete();
            uploading.set(false);
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0 || b.length() > 8192) throw new IOException("petición incorrecta");
            if (c != '\r') b.append((char) c);
        }
        return b.toString();
    }

    private void handle(String method, Uri u, boolean local, OutputStream out) throws Exception {
        String path = u.getPath() == null ? "/" : u.getPath();
        String k = u.getQueryParameter("k");
        if (path.equals("/icon.png")) { send(out, 200, "image/png", asset("icon.png"), true); return; }
        if (k == null || !java.security.MessageDigest.isEqual(k.getBytes(), core.token.getBytes())) {
            send(out, 403, "text/html; charset=utf-8", ("<meta name=viewport content='width=device-width'><body style='font:18px -apple-system,sans-serif;"
                + "background:#101418;color:#eee;padding:15vh 24px;text-align:center'><h2>VMCinema</h2>Escanea el código QR que sale en la tablet, en «Conectar iPhone».")
                .getBytes(StandardCharsets.UTF_8), false);
            return;
        }
        switch (path) {
            case "/": send(out, 200, "text/html; charset=utf-8", asset("mando.html"), false); break;
            case "/api/state": json(out, onMain(core::stateJson)); break;
            case "/api/positions": json(out, onMain(core::positionsJson)); break;
            case "/api/library": json(out, onMain(core::libraryJson)); break;
            case "/api/dirs": json(out, core.lib.browse(u.getQueryParameter("path"))); break;
            case "/api/thumb": {
                Library.Video v = core.lib.byId.get(String.valueOf(u.getQueryParameter("id")));
                File f = v == null ? null : core.lib.thumbFile(v.id);
                if (f == null || f.length() == 0) send(out, 404, "text/plain", new byte[0], false);
                else send(out, 200, "image/jpeg", java.nio.file.Files.readAllBytes(f.toPath()), true);
                break;
            }
            case "/api/cmd": {
                if (!method.equals("POST")) { send(out, 405, "text/plain", new byte[0], false); break; }
                Map<String, String> q = new HashMap<>();
                for (String n : u.getQueryParameterNames()) q.put(n, u.getQueryParameter(n));
                if ("ui".equals(q.get("c")) && !local) { send(out, 403, "text/plain", new byte[0], false); break; }
                json(out, onMain(() -> { core.command(q); return core.stateJson(); }));
                break;
            }
            default: send(out, 404, "text/plain", new byte[0], false);
        }
    }

    private JSONObject onMain(Callable<JSONObject> c) throws Exception {
        FutureTask<JSONObject> t = new FutureTask<>(c);
        core.main.post(t);
        try { return t.get(4, TimeUnit.SECONDS); }
        catch (TimeoutException | InterruptedException e) {
            core.main.removeCallbacks(t);
            t.cancel(false);
            android.util.Log.w("VMCinema", "Tiempo de espera del mando agotado");
            throw e;
        }
    }

    private byte[] asset(String n) throws IOException {
        try (InputStream in = core.ctx.getAssets().open(n)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            for (int r; (r = in.read(b)) > 0; ) o.write(b, 0, r);
            return o.toByteArray();
        }
    }

    private static void json(OutputStream out, JSONObject o) throws IOException {
        send(out, 200, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8), false);
    }

    private static void send(OutputStream out, int code, String type, byte[] body, boolean cache) throws IOException {
        out.write(("HTTP/1.1 " + code + " X\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
            + "\r\nCache-Control: " + (cache ? "max-age=604800" : "no-store")
            + "\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
    }
}
