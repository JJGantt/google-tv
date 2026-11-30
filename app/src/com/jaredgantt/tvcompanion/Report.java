package com.jaredgantt.tvcompanion;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** **The app's failures, reported** to the ops responder through the hub's /api/clientlog as `src: tv`
 *  lines (status-hub server/lib/clientfail.js decides which are failures; docs/VOICE.md § Failures).
 *
 *  `fail` is a failure (`level: error`, raised as an incident). `warn` is one the app outlasts by itself
 *  (a link that reconnects, a play post held to resend): the responder counts it and raises it only past
 *  its watch. `note` is a plain line, kept in client_log and never raised.
 *
 *  **Held until the hub has it.** A failure is most often the network or the hub failing, exactly when a
 *  line sent once would be lost with it, so every line waits in the app's preferences and leaves only
 *  once the hub has answered 2xx for its batch. The outbox is sent after each new line and whenever
 *  TvLink's stream connects (the hub answering again). Capped, oldest dropped. With no hub token, or a
 *  token the hub refuses, nothing can be sent; the lines wait, and the hub's link probe reports a TV that
 *  is on with its app not connected (docs/VOICE.md). */
final class Report {
    static final String TAG = BootReceiver.TAG;
    private static final String KEY = "lines";
    private static final int CAP = 200;
    // One thread, so one batch is in flight at a time and lines leave in order.
    private static final ExecutorService OUT = Executors.newSingleThreadExecutor();

    private Report() {}

    /** A failure: `kv` is field name, value, field name, value... (`error` is what went wrong). */
    static void fail(Context c, String ev, Object... kv) { add(c, ev, "error", kv); }

    /** A failure the app outlasts by itself: counted at the responder, not raised. */
    static void warn(Context c, String ev, Object... kv) { add(c, ev, "warn", kv); }

    /** A plain line, never raised. */
    static void note(Context c, String ev, Object... kv) { add(c, ev, null, kv); }

    private static final Set<String> ONCE = new HashSet<>();

    /** `fail`, but only the first time `key` is seen in this process (a missing token, a dead thumbnail
     *  url), so a condition hit on every attempt is one report rather than one a minute. */
    static void failOnce(Context c, String key, String ev, Object... kv) {
        synchronized (ONCE) { if (!ONCE.add(key)) return; }
        fail(c, ev, kv);
    }

    private static SharedPreferences box(Context c) {
        return c.getSharedPreferences("clientlog", Context.MODE_PRIVATE);
    }

    private static List<String> read(Context c) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(box(c).getString(KEY, "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception e) {
            Log.e(TAG, "report: outbox unreadable, starting over: " + e);
        }
        return out;
    }

    private static void write(Context c, List<String> lines) {
        box(c).edit().putString(KEY, new JSONArray(lines).toString()).commit();
    }

    /** To the millisecond: the hub drops a line identical to one it already stored as a resend
     *  (status-hub server/lib/clientresend.js), so two real events in one second must not share every field. */
    static String stamp(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    /** Which install sent it: the APK's install time, since versionCode never changes. */
    private static String build(Context c) {
        try {
            return stamp(c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime).substring(0, 16);
        } catch (Exception e) {
            return "?";
        }
    }

    private static void add(Context c, String ev, String level, Object[] kv) {
        Context app = c.getApplicationContext();
        JSONObject l = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) l.put(String.valueOf(kv[i]), kv[i + 1] == null ? JSONObject.NULL : kv[i + 1]);
            l.put("src", "tv").put("ev", ev).put("t", stamp(System.currentTimeMillis())).put("build", build(app));
            if (level != null) l.put("level", level);
        } catch (Exception e) {
            Log.e(TAG, "report: " + ev + " could not be written: " + e);
            return;
        }
        String text = l.toString();
        if ("error".equals(level)) Log.e(TAG, "report: " + text);
        else Log.w(TAG, "report: " + text);
        synchronized (Report.class) {
            List<String> lines = read(app);
            lines.add(text);
            while (lines.size() > CAP) lines.remove(0);
            write(app, lines);
        }
        flush(app);
    }

    /** Sends what is held. Called after each line and when TvLink's stream connects. */
    static void flush(Context c) {
        Context app = c.getApplicationContext();
        OUT.execute(() -> send(app));
    }

    /** On OUT. A batch leaves the outbox only once the hub has answered 2xx for it. */
    private static void send(Context c) {
        while (true) {
            String token = Config.token(c);
            if (token == null) return;
            List<String> lines;
            synchronized (Report.class) { lines = read(c); }
            if (lines.isEmpty()) return;
            JSONArray batch = new JSONArray();
            for (String s : lines) {
                try { batch.put(new JSONObject(s)); } catch (Exception e) { Log.e(TAG, "report: unreadable line dropped: " + s); }
            }
            HttpURLConnection h = null;
            int code = 0;
            try {
                h = (HttpURLConnection) new URL(Config.HUB + "/api/clientlog").openConnection();
                h.setRequestProperty("X-Hub-Token", token);
                h.setRequestMethod("POST");
                h.setDoOutput(true);
                h.setConnectTimeout(15_000);
                h.setReadTimeout(20_000);
                h.setRequestProperty("Content-Type", "application/json");
                try (OutputStream o = h.getOutputStream()) {
                    o.write(new JSONObject().put("lines", batch).toString().getBytes(StandardCharsets.UTF_8));
                }
                code = h.getResponseCode();
            } catch (Exception e) {
                Log.w(TAG, "report: outbox not sent, kept (" + lines.size() + "): " + e);
            } finally {
                if (h != null) h.disconnect();
            }
            if (code / 100 != 2) {
                if (code != 0) Log.w(TAG, "report: hub answered " + code + ", outbox kept (" + lines.size() + ")");
                return;
            }
            synchronized (Report.class) {
                List<String> now = read(c);
                now.removeAll(new HashSet<>(lines));
                write(c, now);
            }
        }
    }
}
