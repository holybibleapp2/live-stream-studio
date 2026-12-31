package com.divinelove.livestream;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;

import androidx.core.app.ActivityCompat;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * Saves a recording (already written to app-private storage by
 * @capacitor/filesystem) into the phone Gallery / Downloads via MediaStore,
 * so the user can actually find it on the device. Plain <a download> does
 * not save anything inside an Android WebView.
 */
@CapacitorPlugin(name = "MediaSaver")
public class MediaSaverPlugin extends Plugin {
    private File pendingFile;
    private FileOutputStream pendingOut;
    private String pendingName;
    private String pendingMime;

    /** Direct chunked save: JS sends base64 chunks, no Filesystem plugin needed. */
    @PluginMethod
    public synchronized void beginSave(PluginCall call) {
        try {
            closePending();
            pendingName = call.getString("fileName", "Live-Stream.mp4");
            pendingMime = call.getString("mimeType", "video/mp4");
            File dir = new File(getContext().getCacheDir(), "recordings");
            if (!dir.exists()) dir.mkdirs();
            pendingFile = new File(dir, pendingName);
            pendingOut = new FileOutputStream(pendingFile, false);
            JSObject ret = new JSObject(); ret.put("ok", true); call.resolve(ret);
        } catch (Exception e) { call.reject("beginSave failed: " + e.getMessage()); }
    }

    @PluginMethod
    public synchronized void appendChunk(PluginCall call) {
        try {
            if (pendingOut == null) { call.reject("beginSave pehle karo"); return; }
            String b64 = call.getString("data", "");
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            pendingOut.write(bytes); pendingOut.flush();
            JSObject ret = new JSObject(); ret.put("bytes", pendingFile.length()); call.resolve(ret);
        } catch (Exception e) { call.reject("appendChunk failed: " + e.getMessage()); }
    }

    @PluginMethod
    public synchronized void finishSave(PluginCall call) {
        try {
            closePending();
            if (pendingFile == null || !pendingFile.exists() || pendingFile.length() == 0) {
                call.reject("Recording file khaali hai"); return;
            }
            boolean isMp4 = pendingMime != null && pendingMime.contains("mp4");
            String uri; String location;
            if (Build.VERSION.SDK_INT >= 29) {
                uri = saveViaMediaStore(pendingFile, pendingName, pendingMime, isMp4);
                location = isMp4 ? "Gallery > Movies > LiveStreamStudio" : "Downloads > LiveStreamStudio";
            } else {
                uri = saveLegacy(pendingFile, pendingName);
                location = "Gallery > Movies > LiveStreamStudio";
            }
            JSObject ret = new JSObject();
            ret.put("uri", uri); ret.put("location", location); ret.put("bytes", pendingFile.length());
            call.resolve(ret);
        } catch (Exception e) { call.reject("Gallery save failed: " + e.getMessage()); }
    }

    private void closePending() throws Exception {
        if (pendingOut != null) { pendingOut.flush(); pendingOut.close(); pendingOut = null; }
    }


    @PluginMethod
    public void requestMediaPermissions(PluginCall call) {
        try {
            ActivityCompat.requestPermissions(
                getActivity(),
                new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO},
                7101
            );
            JSObject ret = new JSObject();
            ret.put("requested", true);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("Permission request failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void saveToGallery(PluginCall call) {
        String path = call.getString("path");
        String fileName = call.getString("fileName", "Live-Stream.mp4");
        String mimeType = call.getString("mimeType", "video/mp4");
        if (path == null || path.isEmpty()) {
            call.reject("Recording file path missing");
            return;
        }
        try {
            String clean = path;
            if (clean.startsWith("file://")) clean = clean.substring(7);
            clean = URLDecoder.decode(clean, StandardCharsets.UTF_8.name());
            File src = new File(clean);
            if (!src.exists() || src.length() == 0) {
                call.reject("Recording file empty/missing: " + clean);
                return;
            }
            boolean isMp4 = mimeType != null && mimeType.contains("mp4");
            String uri;
            String location;
            if (Build.VERSION.SDK_INT >= 29) {
                uri = saveViaMediaStore(src, fileName, mimeType, isMp4);
                location = isMp4 ? "Gallery > Movies > LiveStreamStudio"
                                 : "Downloads > LiveStreamStudio";
            } else {
                uri = saveLegacy(src, fileName);
                location = "Gallery > Movies > LiveStreamStudio";
            }
            JSObject ret = new JSObject();
            ret.put("uri", uri);
            ret.put("location", location);
            ret.put("bytes", src.length());
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("Gallery save failed: " + e.getMessage());
        }
    }

    private String saveViaMediaStore(File src, String fileName, String mimeType, boolean isMp4) throws Exception {
        ContentResolver resolver = getContext().getContentResolver();
        Uri collection = isMp4
            ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            : MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
            (isMp4 ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_DOWNLOADS) + "/LiveStreamStudio");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri item = resolver.insert(collection, values);
        if (item == null) throw new Exception("MediaStore insert returned null");
        try (InputStream in = new FileInputStream(src);
             OutputStream out = resolver.openOutputStream(item)) {
            if (out == null) throw new Exception("MediaStore output stream null");
            copy(in, out);
        } catch (Exception e) {
            try { resolver.delete(item, null, null); } catch (Exception ignored) {}
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        resolver.update(item, done, null, null);
        return item.toString();
    }

    private String saveLegacy(File src, String fileName) throws Exception {
        File dir = new File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "LiveStreamStudio");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("Folder create failed");
        File dest = new File(dir, fileName);
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dest)) {
            copy(in, out);
        }
        Intent scan = new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE);
        scan.setData(Uri.fromFile(dest));
        getContext().sendBroadcast(scan);
        return Uri.fromFile(dest).toString();
    }

    private void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }
}
