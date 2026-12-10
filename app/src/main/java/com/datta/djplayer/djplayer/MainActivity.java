package com.datta.djplayer;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;

public class MainActivity extends Activity {
    private WebView web;

    private String audioPerm() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        getWindow().setStatusBarColor(0xFF08070D);
        getWindow().setNavigationBarColor(0xFF08070D);
        web.setBackgroundColor(0xFF08070D);
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    private void js(String code) { web.post(() -> web.evaluateJavascript(code, null)); }

    @Override public void onRequestPermissionsResult(int r, String[] p, int[] g) {
        boolean ok = checkSelfPermission(audioPerm()) == PackageManager.PERMISSION_GRANTED;
        js(ok ? "onLibrary()" : "onDenied()");
    }

    @Override public void onBackPressed() {
        web.evaluateJavascript("onBack()", v -> { if (!"true".equals(v)) moveTaskToBack(true); });
    }

    private void cmd(Intent i) {
        try {
            i.setClass(this, PlayerService.class);
            startForegroundService(i);
        } catch (Exception ignored) { }
    }

    private static Uri songUri(String id) {
        return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
    }

    private static String[] arr(String json) throws Exception {
        JSONArray a = new JSONArray(json);
        String[] o = new String[a.length()];
        for (int k = 0; k < o.length; k++) o[k] = a.getString(k);
        return o;
    }

    private class Bridge {
        @JavascriptInterface public void ask() {
            runOnUiThread(() -> {
                ArrayList<String> need = new ArrayList<>();
                if (checkSelfPermission(audioPerm()) != PackageManager.PERMISSION_GRANTED) need.add(audioPerm());
                if (Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    need.add(Manifest.permission.POST_NOTIFICATIONS);
                if (need.isEmpty()) js("onLibrary()");
                else requestPermissions(need.toArray(new String[0]), 1);
            });
        }

        @JavascriptInterface public String library() {
            JSONObject result = new JSONObject();
            try {
                JSONArray songs = new JSONArray(), lists = new JSONArray();
                String[] cols = { MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.DATA,
                        MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DATE_ADDED,
                        MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DURATION };
                String where = "(" + MediaStore.Audio.Media.IS_MUSIC + " != 0 OR " + MediaStore.Audio.Media.DURATION
                        + " >= 30000) AND " + MediaStore.Audio.Media.IS_RINGTONE + " = 0 AND "
                        + MediaStore.Audio.Media.IS_NOTIFICATION + " = 0 AND " + MediaStore.Audio.Media.IS_ALARM + " = 0";
                try (Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols,
                        where, null, MediaStore.Audio.Media.TITLE + " COLLATE NOCASE")) {
                    while (c != null && c.moveToNext()) {
                        String path = c.getString(2);
                        File parent = path == null ? null : new File(path).getParentFile();
                        songs.put(new JSONObject().put("url", c.getString(0)).put("name", c.getString(1))
                                .put("folder", parent == null ? "Other" : parent.getName())
                                .put("path", path == null ? "" : path)
                                .put("artist", c.getString(3) == null ? "" : c.getString(3))
                                .put("album", c.getString(5) == null ? "" : c.getString(5))
                                .put("added", c.getLong(4)).put("dur", c.getLong(6)));
                    }
                }
                try (Cursor c = getContentResolver().query(MediaStore.Audio.Playlists.EXTERNAL_CONTENT_URI,
                        new String[]{ MediaStore.Audio.Playlists._ID, MediaStore.Audio.Playlists.NAME }, null, null, null)) {
                    while (c != null && c.moveToNext()) {
                        JSONArray ids = new JSONArray();
                        Uri members = MediaStore.Audio.Playlists.Members.getContentUri("external", c.getLong(0));
                        try (Cursor m = getContentResolver().query(members,
                                new String[]{ MediaStore.Audio.Playlists.Members.AUDIO_ID }, null, null, null)) {
                            while (m != null && m.moveToNext()) ids.put(m.getString(0));
                        } catch (Exception ignored) { }
                        lists.put(new JSONObject().put("name", c.getString(1)).put("ids", ids));
                    }
                } catch (Exception ignored) { }
                result.put("songs", songs).put("playlists", lists);
            } catch (Exception ignored) { }
            return result.toString();
        }

        @JavascriptInterface public void queue(String ids, String names, int index, boolean play, int pos,
                                               boolean shuf, boolean rep) {
            try {
                PlayerService.pIds = arr(ids);
                PlayerService.pNames = arr(names);
                cmd(new Intent("queue").putExtra("index", index).putExtra("play", play).putExtra("pos", pos)
                        .putExtra("shuf", shuf).putExtra("rep", rep));
            } catch (Exception ignored) { }
        }

        @JavascriptInterface public void add(String id, String name, boolean next) {
            cmd(new Intent("add").putExtra("id", id).putExtra("name", name).putExtra("next", next));
        }
        @JavascriptInterface public void toggle() { cmd(new Intent("toggle")); }
        @JavascriptInterface public void next() { cmd(new Intent("next")); }
        @JavascriptInterface public void prev() { cmd(new Intent("prev")); }
        @JavascriptInterface public void seek(int ms) { cmd(new Intent("seek").putExtra("ms", ms)); }
        @JavascriptInterface public void jump(int index) { cmd(new Intent("jump").putExtra("index", index)); }
        @JavascriptInterface public void mode(boolean shuf, boolean rep) {
            cmd(new Intent("mode").putExtra("shuf", shuf).putExtra("rep", rep));
        }
        @JavascriptInterface public void sleep(int min) { cmd(new Intent("sleep").putExtra("min", min)); }
        @JavascriptInterface public String state() { return PlayerService.state(); }

        @JavascriptInterface public String cover(String id) {
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(MainActivity.this, songUri(id));
                byte[] art = r.getEmbeddedPicture();
                if (art == null) return "";
                Bitmap bm = BitmapFactory.decodeByteArray(art, 0, art.length);
                if (bm == null) return "";
                if (bm.getWidth() > 640) bm = Bitmap.createScaledBitmap(bm, 640, 640 * bm.getHeight() / bm.getWidth(), true);
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                bm.compress(Bitmap.CompressFormat.JPEG, 85, o);
                return "data:image/jpeg;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            } finally {
                try { r.release(); } catch (Exception ignored) { }
            }
        }
    }

    @Override protected void onDestroy() { web.destroy(); super.onDestroy(); }
}
