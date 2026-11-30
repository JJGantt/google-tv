package com.jaredgantt.tvcompanion;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** **The play log** (docs/WATCHING.md § The play log): everything that plays on the TV, whoever started
 *  it, posted to the hub's /api/tv/play, which writes data-layer's tv_plays. Push only: the system calls
 *  back on every session added or removed and on every title and playback-state change, so nothing here
 *  polls.
 *
 *  A play is one title in one app. It is sent as `start` only once the same title has held for
 *  SETTLE_MS, so an ad or a title flashing past while something loads is not logged as something he
 *  watched. Pauses send `update` with how far in it is; a new title, the session going away, or the
 *  screen going off sends `end`. `watched_s` is the furthest position seen, extrapolated from the last
 *  state report the way TvLink.now does.
 *
 *  Needs the notification-listener grant, the same one TvLink.now uses; without it nothing is logged,
 *  which is reported (Report).
 *
 *  **No post is dropped.** Each one is queued in the app's preferences, stamped with when it happened
 *  (`at`, which the hub uses as the play's time), and leaves the queue only once the hub has it. Posts go
 *  out one at a time on their own thread, in order, each retried for about a quarter of a minute; one
 *  that still has not landed stays at the head of the queue and the queue waits, reported once as a
 *  `warn`, until the next post or until TvLink's stream connects again (`flush`). Capped at QUEUE_CAP,
 *  oldest dropped, which is reported. */
public class PlayWatcher implements MediaSessionManager.OnActiveSessionsChangedListener {
    static final String TAG = BootReceiver.TAG;
    static final long SETTLE_MS = 8000;
    static final int QUEUE_CAP = 500;
    private static final String QUEUE = "queue";

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService out = Executors.newSingleThreadExecutor();
    private final List<MediaController> watched = new ArrayList<>();
    private final List<PlayCallback> callbacks = new ArrayList<>();

    // The play being logged (sent as start), and the candidate waiting out SETTLE_MS.
    private String playId, playPkg, playTitle;
    private long playWatchedS;
    private String pendPkg, pendTitle;
    private final Runnable confirm = this::confirm;

    // The current session's latest state, kept so `end` can say how far in it got.
    private PlaybackState lastState;
    private long lastDurationS;
    private String lastArtist;

    PlayWatcher(Context ctx) {
        this.ctx = ctx;
    }

    void start() {
        MediaSessionManager m = ctx.getSystemService(MediaSessionManager.class);
        ComponentName listener = new ComponentName(ctx, Listener.class);
        try {
            m.addOnActiveSessionsChangedListener(this, listener, main);
            onActiveSessionsChanged(m.getActiveSessions(listener));
            Log.i(TAG, "plays: watching");
        } catch (SecurityException e) {
            Log.e(TAG, "plays: no notification-listener grant, nothing is logged: " + e);
            Report.fail(ctx, "plays-no-grant", "error", String.valueOf(e));
        }
        flush();
    }

    @Override
    public void onActiveSessionsChanged(List<MediaController> list) {
        for (int i = 0; i < watched.size(); i++) watched.get(i).unregisterCallback(callbacks.get(i));
        watched.clear();
        callbacks.clear();
        if (list != null) for (MediaController mc : list) {
            PlayCallback cb = new PlayCallback(this);
            mc.registerCallback(cb, main);
            watched.add(mc);
            callbacks.add(cb);
        }
        evaluate();
    }

    /** Re-reads what is playing; called on every callback. */
    void evaluate() {
        MediaController mc = current();
        if (mc == null) { endPlay(); cancelPending(); return; }
        PlaybackState st = mc.getPlaybackState();
        MediaMetadata md = mc.getMetadata();
        String title = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_TITLE);
        String pkg = mc.getPackageName();
        if (title == null || title.isEmpty()) return;
        boolean same = pkg.equals(playPkg) && title.equals(playTitle);
        if (same) {
            noteState(st, md);
            if (st != null && st.getState() == PlaybackState.STATE_PAUSED) send("update");
            return;
        }
        if (pkg.equals(pendPkg) && title.equals(pendTitle)) { noteState(st, md); return; }
        // A different title: the one on before has ended, and this one is a candidate until it settles.
        endPlay();
        pendPkg = pkg;
        pendTitle = title;
        noteState(st, md);
        main.removeCallbacks(confirm);
        main.postDelayed(confirm, SETTLE_MS);
    }

    private void confirm() {
        MediaController mc = current();
        MediaMetadata md = mc == null ? null : mc.getMetadata();
        String title = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_TITLE);
        if (mc == null || !mc.getPackageName().equals(pendPkg) || pendTitle == null || !pendTitle.equals(title)) { cancelPending(); return; }
        playId = UUID.randomUUID().toString();
        playPkg = pendPkg;
        playTitle = pendTitle;
        playWatchedS = 0;
        cancelPending();
        noteState(mc.getPlaybackState(), md);
        send("start");
    }

    private void cancelPending() {
        main.removeCallbacks(confirm);
        pendPkg = null;
        pendTitle = null;
    }

    /** The screen went off: whatever was on has ended, even if the app keeps its session. */
    void screenOff() {
        endPlay();
        cancelPending();
    }

    private void endPlay() {
        if (playId == null) return;
        send("end");
        playId = null;
        playPkg = null;
        playTitle = null;
    }

    private void noteState(PlaybackState st, MediaMetadata md) {
        if (st != null) lastState = st;
        if (md != null) {
            long len = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            lastDurationS = len > 0 ? len / 1000 : 0;
            lastArtist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
        }
        if (playId != null && lastState != null) playWatchedS = Math.max(playWatchedS, positionS(lastState));
    }

    private static long positionS(PlaybackState st) {
        long p = st.getPosition();
        if (st.getState() == PlaybackState.STATE_PLAYING)
            p += (long) ((SystemClock.elapsedRealtime() - st.getLastPositionUpdateTime()) * st.getPlaybackSpeed());
        return Math.max(0, p) / 1000;
    }

    /** The session to log: the first one playing, else the first paused (TvLink.current). */
    private MediaController current() {
        MediaController paused = null;
        for (MediaController mc : watched) {
            PlaybackState st = mc.getPlaybackState();
            if (st == null) continue;
            if (st.getState() == PlaybackState.STATE_PLAYING) return mc;
            if (st.getState() == PlaybackState.STATE_PAUSED && paused == null) paused = mc;
        }
        return paused;
    }

    private void send(String event) {
        if (playId == null) return;
        if (lastState != null) playWatchedS = Math.max(playWatchedS, positionS(lastState));
        final JSONObject body = new JSONObject();
        try {
            body.put("id", playId).put("event", event).put("package", playPkg).put("title", playTitle)
                .put("watched_s", playWatchedS).put("at", Report.stamp(System.currentTimeMillis()));
            if (lastArtist != null) body.put("artist", lastArtist);
            if (lastDurationS > 0) body.put("duration_s", lastDurationS);
        } catch (Exception e) {
            Log.e(TAG, "plays: " + e);
            Report.fail(ctx, "play-unwritable", "event", event, "error", String.valueOf(e));
            return;
        }
        enqueue(body.toString());
        flush();
    }

    private SharedPreferences box() {
        return ctx.getSharedPreferences("plays", Context.MODE_PRIVATE);
    }

    private synchronized List<String> queue() {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(box().getString(QUEUE, "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception e) {
            Log.e(TAG, "plays: queue unreadable, starting over: " + e);
            Report.fail(ctx, "play-queue-unreadable", "error", String.valueOf(e));
        }
        return out;
    }

    private synchronized void enqueue(String body) {
        List<String> q = queue();
        q.add(body);
        int dropped = 0;
        while (q.size() > QUEUE_CAP) { q.remove(0); dropped++; }
        box().edit().putString(QUEUE, new JSONArray(q).toString()).commit();
        if (dropped > 0) Report.fail(ctx, "play-dropped", "dropped", dropped, "cap", QUEUE_CAP);
    }

    private synchronized void dequeue(String body) {
        List<String> q = queue();
        q.remove(body);
        box().edit().putString(QUEUE, new JSONArray(q).toString()).commit();
    }

    /** Sends what is queued: after every post and whenever TvLink's stream connects. */
    void flush() {
        out.execute(this::drain);
    }

    // Only touched on `out`: whether the head of the queue is waiting, so the wait is reported once.
    private boolean held;

    /** On `out`: posts the queue in order until it is empty or the head will not land. */
    private void drain() {
        while (true) {
            List<String> q = queue();
            if (q.isEmpty()) { held = false; return; }
            String head = q.get(0);
            JSONObject body;
            try { body = new JSONObject(head); } catch (Exception e) { dequeue(head); continue; }
            String err = post(body);
            if (err == null) {
                if (held) Report.note(ctx, "play-sent-late", "event", body.optString("event"), "at", body.optString("at"));
                held = false;
                dequeue(head);
                continue;
            }
            if (err.startsWith("refused")) {
                Log.e(TAG, "plays: refused " + body);
                Report.fail(ctx, "play-refused", "event", body.optString("event"), "error", err);
                dequeue(head);
                continue;
            }
            Log.w(TAG, "plays: " + body.optString("event") + " of " + body.optString("title") + " held to resend (" + q.size() + " queued): " + err);
            if (!held) Report.warn(ctx, "play-held", "event", body.optString("event"), "queued", q.size(), "error", err);
            held = true;
            return;
        }
    }

    /** Null once the hub has it; `refused …` when the hub will never take it; else what went wrong after
     *  about a quarter of a minute of retries. */
    private String post(JSONObject body) {
        String token = Config.token(ctx);
        if (token == null) return "no hub token";
        String err = null;
        for (long wait = 1000; ; wait *= 2) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(Config.HUB + "/api/tv/play").openConnection();
                c.setRequestProperty("X-Hub-Token", token);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(15_000);
                c.setReadTimeout(15_000);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
                int code = c.getResponseCode();
                if (code == 200) return null;
                Log.w(TAG, "plays: hub answered " + code);
                if (code == 400) return "refused HTTP 400";
                err = "HTTP " + code;
            } catch (Exception e) {
                Log.w(TAG, "plays: post failed " + e);
                err = String.valueOf(e);
            } finally {
                if (c != null) c.disconnect();
            }
            if (wait > 8000) return err;
            try { Thread.sleep(wait); } catch (InterruptedException ignored) { return err; }
        }
    }
}
