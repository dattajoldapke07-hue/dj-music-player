package com.datta.djplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;

public class PlayerService extends Service {
    static final String CH = "dj_music";
    static volatile PlayerService me;
    static volatile String[] pIds, pNames;

    private final ArrayList<String> ids = new ArrayList<>(), names = new ArrayList<>();
    private int idx = -1, startPos, errors;
    private boolean shuffle, repeat, ready, wantPlay, resumeAfter, alive;
    private MediaPlayer mp;
    private MediaSession session;
    private AudioManager am;
    private AudioFocusRequest focus;
    private Bitmap art;
    private final Handler h = new Handler(Looper.getMainLooper());
    private Runnable sleepTask;
    private final AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { pause(); refresh(); }
    };

    static String state() {
        PlayerService s = me;
        return s == null ? "{\"idx\":-1}" : s.snap();
    }

    private synchronized String snap() {
        int pos = 0, dur = 0;
        try { if (ready) { pos = mp.getCurrentPosition(); dur = mp.getDuration(); } } catch (Exception e) { }
        String id = idx >= 0 && idx < ids.size() ? ids.get(idx) : "";
        return "{\"idx\":" + idx + ",\"id\":\"" + id + "\",\"pos\":" + pos + ",\"dur\":" + dur
                + ",\"playing\":" + isPlaying() + "}";
    }

    @Override public void onCreate() {
        super.onCreate();
        me = this;
        am = getSystemService(AudioManager.class);
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CH, "Music playback", NotificationManager.IMPORTANCE_LOW));
        session = new MediaSession(this, "DJ Music Player");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); refresh(); }
            @Override public void onPause() { pause(); refresh(); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onSeekTo(long p) { seek((int) p); refresh(); }
        });
        session.setActive(true);
        IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, f, Context.RECEIVER_EXPORTED);
        else registerReceiver(noisy, f);
    }

    private void fg() {
        Notification n = build();
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(1, n);
        alive = true;
    }

    @Override public synchronized int onStartCommand(Intent in, int flags, int startId) {
        fg();
        if (in == null || in.getAction() == null) return START_NOT_STICKY;
        switch (in.getAction()) {
            case "queue": {
                String[] a = pIds, b = pNames;
                if (a == null || b == null || a.length == 0 || a.length != b.length) break;
                ids.clear(); names.clear();
                ids.addAll(Arrays.asList(a)); names.addAll(Arrays.asList(b));
                shuffle = in.getBooleanExtra("shuf", false);
                repeat = in.getBooleanExtra("rep", false);
                load(in.getIntExtra("index", 0), in.getBooleanExtra("play", true), in.getIntExtra("pos", 0));
                break;
            }
            case "add": {
                int at = in.getBooleanExtra("next", false) && idx >= 0 ? idx + 1 : ids.size();
                at = Math.min(at, ids.size());
                ids.add(at, in.getStringExtra("id")); names.add(at, in.getStringExtra("name"));
                break;
            }
            case "toggle": if (isPlaying()) pause(); else play(); break;
            case "next": next(); break;
            case "prev": prev(); break;
            case "seek": seek(in.getIntExtra("ms", 0)); break;
            case "jump": if (!ids.isEmpty()) load(in.getIntExtra("index", 0), true, 0); break;
            case "mode":
                shuffle = in.getBooleanExtra("shuf", false);
                repeat = in.getBooleanExtra("rep", false);
                break;
            case "sleep": {
                if (sleepTask != null) h.removeCallbacks(sleepTask);
                sleepTask = null;
                int min = in.getIntExtra("min", 0);
                if (min > 0) {
                    sleepTask = () -> { pause(); refresh(); };
                    h.postDelayed(sleepTask, min * 60000L);
                }
                break;
            }
            case "stop":
                releasePlayer();
                alive = false;
                stopForeground(Service.STOP_FOREGROUND_REMOVE);
                stopSelf();
                return START_NOT_STICKY;
            default: break;
        }
        refresh();
        return START_NOT_STICKY;
    }

    private static Uri uri(String id) {
        return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Long.parseLong(id));
    }

    private synchronized void releasePlayer() {
        if (mp != null) { try { mp.release(); } catch (Exception e) { } }
        mp = null; ready = false;
    }

    private synchronized boolean isPlaying() {
        try { return mp != null && ready && mp.isPlaying(); } catch (Exception e) { return false; }
    }

    private synchronized void load(int i, boolean play, int pos) {
        if (ids.isEmpty()) return;
        idx = ((i % ids.size()) + ids.size()) % ids.size();
        releasePlayer();
        wantPlay = play; startPos = pos; art = null;
        try {
            MediaPlayer m = new MediaPlayer();
            mp = m;
            m.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            m.setAudioAttributes(attrs);
            m.setDataSource(this, uri(ids.get(idx)));
            m.setOnPreparedListener(p -> {
                synchronized (PlayerService.this) {
                    if (p != mp) return;
                    ready = true; errors = 0;
                    if (startPos > 0) p.seekTo(startPos);
                    if (wantPlay && gainFocus()) p.start();
                    refresh();
                }
            });
            m.setOnCompletionListener(p -> {
                synchronized (PlayerService.this) {
                    if (p != mp) return;
                    if (repeat) load(idx, true, 0); else next();
                }
            });
            m.setOnErrorListener((p, w, e) -> {
                synchronized (PlayerService.this) {
                    if (p == mp && ++errors <= ids.size()) next();
                }
                return true;
            });
            m.prepareAsync();
        } catch (Exception e) { releasePlayer(); }
        fetchArt(ids.get(idx));
        refresh();
    }

    private synchronized void next() {
        if (ids.isEmpty()) return;
        int n = shuffle && ids.size() > 1 ? (idx + 1 + new Random().nextInt(ids.size() - 1)) % ids.size() : idx + 1;
        load(n, true, 0);
        refresh();
    }

    private synchronized void prev() {
        try {
            if (ready && mp.getCurrentPosition() > 3000) { mp.seekTo(0); refresh(); return; }
        } catch (Exception e) { }
        load(idx - 1, true, 0);
        refresh();
    }

    private synchronized void play() {
        wantPlay = true;
        try { if (ready && gainFocus()) mp.start(); } catch (Exception e) { }
    }

    private synchronized void pause() {
        wantPlay = false; resumeAfter = false;
        try { if (ready) mp.pause(); } catch (Exception e) { }
    }

    private synchronized void seek(int ms) {
        try { if (ready) mp.seekTo(ms); } catch (Exception e) { }
    }

    private boolean gainFocus() {
        if (focus == null)
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs).setOnAudioFocusChangeListener(this::onFocus).build();
        return am.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private synchronized void onFocus(int c) {
        try {
            if (c == AudioManager.AUDIOFOCUS_LOSS) { wantPlay = false; resumeAfter = false; if (ready) mp.pause(); }
            else if (c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) { if (isPlaying()) { resumeAfter = true; mp.pause(); } }
            else if (c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) { if (mp != null) mp.setVolume(.25f, .25f); }
            else if (c == AudioManager.AUDIOFOCUS_GAIN) {
                if (mp != null) mp.setVolume(1f, 1f);
                if (resumeAfter) { resumeAfter = false; mp.start(); }
            }
        } catch (Exception e) { }
        refresh();
    }

    private void fetchArt(String id) {
        new Thread(() -> {
            Bitmap b = null;
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(this, uri(id));
                byte[] d = r.getEmbeddedPicture();
                if (d != null) {
                    b = BitmapFactory.decodeByteArray(d, 0, d.length);
                    if (b != null && b.getWidth() > 512)
                        b = Bitmap.createScaledBitmap(b, 512, 512 * b.getHeight() / b.getWidth(), true);
                }
            } catch (Exception e) {
            } finally {
                try { r.release(); } catch (Exception e) { }
            }
            final Bitmap bb = b;
            h.post(() -> {
                synchronized (PlayerService.this) {
                    if (me == PlayerService.this && idx >= 0 && idx < ids.size() && ids.get(idx).equals(id)) {
                        art = bb; refresh();
                    }
                }
            });
        }).start();
    }

    private Notification.Action act(int icon, String title, String action) {
        Intent i = new Intent(this, PlayerService.class).setAction(action);
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), title,
                PendingIntent.getService(this, action.hashCode(), i,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build();
    }

    private synchronized Notification build() {
        boolean pl = isPlaying();
        String title = idx >= 0 && idx < names.size() ? names.get(idx) : "DJ Music Player";
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText("DJ Music Player")
                .setLargeIcon(art)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(act(android.R.drawable.ic_media_previous, "Previous", "prev"))
                .addAction(act(pl ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        pl ? "Pause" : "Play", "toggle"))
                .addAction(act(android.R.drawable.ic_media_next, "Next", "next"))
                .addAction(act(android.R.drawable.ic_menu_close_clear_cancel, "Close", "stop"))
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2))
                .build();
    }

    private synchronized void refresh() {
        if (session == null) return;
        boolean pl = isPlaying();
        long pos = 0, dur = 0;
        try { if (ready) { pos = mp.getCurrentPosition(); dur = mp.getDuration(); } } catch (Exception e) { }
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO)
                .setState(pl ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, pos, pl ? 1f : 0f)
                .build());
        if (idx >= 0 && idx < names.size()) {
            MediaMetadata.Builder m = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, names.get(idx))
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
            if (art != null) m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
            session.setMetadata(m.build());
        }
        if (alive) getSystemService(NotificationManager.class).notify(1, build());
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onDestroy() {
        releasePlayer();
        try { unregisterReceiver(noisy); } catch (Exception e) { }
        if (session != null) session.release();
        if (focus != null) am.abandonAudioFocusRequest(focus);
        me = null;
        super.onDestroy();
    }
}
