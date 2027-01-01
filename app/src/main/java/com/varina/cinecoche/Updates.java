package com.varina.cinecoche;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.*;
import android.net.Uri;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import java.io.*;
import java.net.*;
import java.util.Arrays;
import org.json.JSONObject;

final class Updates {
    private static boolean busy;
    private static final String REPO = "aguado2323-rgb/cine-coche";
    static void check(MainActivity a) {
        if (busy) return;
        busy = true;
        a.toast("Buscando actualizaciones…");
        new Thread(() -> {
            try {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                fetch("https://api.github.com/repos/"+REPO+"/releases/latest",data,2000000);
                JSONObject release = new JSONObject(data.toString("UTF-8"));
                String tag = release.getString("tag_name");
                if (!tag.matches("v[0-9]+([.][0-9]+)+") || release.getBoolean("prerelease") || release.getBoolean("draft")) throw new IOException();
                if (tag.equals("v"+BuildConfig.VERSION_NAME)) {
                    a.runOnUiThread(() -> a.toast("Ya tienes la última versión estable"));
                    return;
                }
                File dir = new File(a.getCacheDir(),"updates");
                dir.mkdirs();
                File file = new File(dir,"update.apk");
                a.runOnUiThread(() -> a.toast("Descargando "+tag));
                try (FileOutputStream stream = new FileOutputStream(file)) {
                    fetch("https://github.com/"+REPO+"/releases/download/"+tag+"/VMCinema-"+tag.substring(1)+".apk",stream,200000000);
                }
                PackageManager pm = a.getPackageManager();
                PackageInfo apk = pm.getPackageArchiveInfo(file.getPath(),PackageManager.GET_SIGNING_CERTIFICATES);
                PackageInfo self = pm.getPackageInfo(a.getPackageName(),PackageManager.GET_SIGNING_CERTIFICATES);
                if (apk == null || !self.packageName.equals(apk.packageName) || !tag.equals("v"+apk.versionName)
                    || apk.getLongVersionCode() <= self.getLongVersionCode()
                    || !Arrays.equals(self.signingInfo.getApkContentsSigners(),apk.signingInfo.getApkContentsSigners())) {
                    file.delete();
                    a.runOnUiThread(() -> a.toast("Actualización incompatible o firma incorrecta"));
                    return;
                }
                a.runOnUiThread(() -> {
                    if (a.isDestroyed() || App.core.locked || App.core.activity != a) return;
                    new AlertDialog.Builder(a).setTitle("Instalar VMCinema "+tag.substring(1))
                        .setMessage("La instalación cerrará la aplicación. Android pedirá confirmación.")
                        .setNegativeButton("Más tarde",null).setPositiveButton("Instalar",(d,i)->{
                            try {
                                if (!pm.canRequestPackageInstalls()) {
                                    a.toast("Permite instalar desde VMCinema y pulsa Actualizar de nuevo");
                                    a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+self.packageName)));
                                    return;
                                }
                                Uri uri=FileProvider.getUriForFile(a,self.packageName+".updates",file);
                                a.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                            } catch (Exception e) { a.toast("No se pudo abrir el instalador"); }
                        }).show();
                });
            } catch (Exception e) { a.runOnUiThread(() -> a.toast("No se pudo actualizar. Comprueba internet y la versión publicada.")); }
            finally { a.runOnUiThread(() -> busy=false); }
        },"updates").start();
    }
    private static void fetch(String url,OutputStream out,long max) throws IOException {
        javax.net.ssl.HttpsURLConnection c=(javax.net.ssl.HttpsURLConnection)new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent","VMCinema");
        try (InputStream in=c.getInputStream()) {
            byte[] buf=new byte[65536];
            for(int n;(n=in.read(buf))!=-1;) {
                if ((max-=n)<0) throw new IOException();
                out.write(buf,0,n);
            }
        } finally { c.disconnect(); }
    }
}
