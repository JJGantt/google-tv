package com.jaredgantt.tvcompanion;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The TV Guide (docs/GUIDE.md): titled shelves of thumbnails, one row each, read from the hub's
 *  /api/tv/guide whenever the screen comes up and again on TvLink's `guide_refresh`. Each card opens
 *  its item: an `intent:` deep link as is, any other URL viewed in the item's package. The corner badge
 *  is the service's own site icon (its logo, mostly on a transparent ground), with a thin white rim
 *  traced around its shape so it reads on any thumbnail. The apps' launcher icons are full square
 *  tiles, too heavy for a badge. */
public class Guide extends Activity {
    /** The screen while it is in front, for TvLink's refresh. */
    static volatile Guide shown;
    private static final int CARD_W = 400;
    private LinearLayout shelves;
    /** Package to the site whose icon badges its items. A package not here gets no badge. */
    private static final Map<String, String> SITES = Map.of(
            "com.google.android.youtube.tv", "youtube.com",
            "com.netflix.ninja", "netflix.com",
            "com.amazon.amazonvideo.livingroom", "primevideo.com",
            "com.apple.atve.androidtv.appletv", "tv.apple.com",
            "com.disney.disneyplus", "disneyplus.com",
            "com.hulu.livingroomplus", "hulu.com",
            "com.wbd.stream", "max.com",
            "com.tubitv", "tubitv.com");
    private static final Map<String, Bitmap> BADGES = new ConcurrentHashMap<>();
    private static final int BADGE = 40;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF101010);
        shelves = new LinearLayout(this);
        shelves.setOrientation(LinearLayout.VERTICAL);
        shelves.setPadding(0, 32, 0, 48);
        scroll.addView(shelves);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        shown = this;
        reload();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (shown == this) shown = null;
    }

    void reload() {
        new Thread(() -> {
            try {
                JSONArray list = new JSONObject(get(Config.HUB + "/api/tv/guide")).getJSONArray("shelves");
                runOnUiThread(() -> draw(list));
            } catch (Exception e) {
                Log.e(BootReceiver.TAG, "guide: load: " + e);
                Report.fail(this, "guide-load-failed", "error", String.valueOf(e.getMessage() != null ? e.getMessage() : e));
            }
        }, "guide-load").start();
    }

    private String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestProperty("X-Hub-Token", String.valueOf(Config.token(this)));
            c.setConnectTimeout(10_000);
            c.setReadTimeout(15_000);
            // "HTTP 502" is how the hub's own reported 5xx is recognised (status-hub lib/clientfail.js).
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode() + " " + url);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } finally {
            c.disconnect();
        }
    }

    /** Redraws every shelf, keeping focus on the card that had it when it is still there. */
    private void draw(JSONArray list) {
        View f = getCurrentFocus();
        Object focusedId = f != null ? f.getTag() : null;
        shelves.removeAllViews();
        View refocus = null, first = null;
        for (int s = 0; s < list.length(); s++) {
            JSONObject shelf = list.optJSONObject(s);
            JSONArray items = shelf.optJSONArray("items");
            if (items == null || items.length() == 0) continue;
            TextView title = new TextView(this);
            title.setText(shelf.optString("title"));
            title.setTextColor(Color.WHITE);
            title.setTextSize(22);
            title.setPadding(64, 24, 64, 8);
            shelves.addView(title);
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.setHorizontalScrollBarEnabled(false);
            hs.setClipToPadding(false);
            LinearLayout row = new LinearLayout(this);
            row.setPadding(48, 8, 48, 8);
            row.setBaselineAligned(false);
            hs.addView(row);
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                View card = card(it);
                row.addView(card);
                if (first == null) first = card;
                if (it.optString("id").equals(focusedId)) refocus = card;
            }
            shelves.addView(hs);
        }
        if (refocus == null) refocus = first;
        if (refocus != null) refocus.requestFocus();
    }

    private View card(JSONObject it) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(8, 8, 8, 12);
        card.setFocusable(true);
        card.setTag(it.optString("id"));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(12);
        bg.setColor(Color.TRANSPARENT);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(CARD_W + 16, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(8, 8, 8, 8);
        card.setLayoutParams(lp);

        FrameLayout thumb = new FrameLayout(this);
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackgroundColor(0xFF2A2A2A);
        thumb.addView(img, new FrameLayout.LayoutParams(CARD_W, CARD_W * 9 / 16));
        String site = SITES.get(it.optString("package"));
        if (site != null) {
            ImageView badge = new ImageView(this);
            badge.setScaleType(ImageView.ScaleType.FIT_CENTER);
            FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(BADGE, BADGE, Gravity.TOP | Gravity.END);
            bp.setMargins(0, 12, 12, 0);
            thumb.addView(badge, bp);
            new Thread(() -> {
                Bitmap bm = badge(this, site);
                if (bm != null) runOnUiThread(() -> badge.setImageBitmap(bm));
            }, "guide-badge").start();
        }
        String note = it.optString("note");
        if (!note.isEmpty() && !"null".equals(note)) {
            // The item's annotation (tvGuide.ts `annotate`): a pill at the bottom left, where streaming
            // apps put a runtime, clear of the badge at the top right.
            TextView pill = new TextView(this);
            pill.setText(note);
            pill.setTextColor(0xFF33D6F0);
            pill.setTextSize(14);
            // Any length: it wraps, growing up from the bottom; four lines reach the badge's lower
            // edge, and a longer note ends in an ellipsis there. Cyan on opaque black, so it never
            // reads as part of the picture.
            pill.setMaxWidth(CARD_W - 24);
            pill.setMaxLines(4);
            pill.setEllipsize(TextUtils.TruncateAt.END);
            pill.setPadding(14, 4, 14, 6);
            GradientDrawable pb = new GradientDrawable();
            pb.setCornerRadius(10);
            pb.setColor(0xFF000000);
            pill.setBackground(pb);
            FrameLayout.LayoutParams np = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START);
            np.setMargins(12, 0, 0, 12);
            thumb.addView(pill, np);
        }
        card.addView(thumb);

        TextView title = new TextView(this);
        title.setText(it.optString("title"));
        title.setTextColor(Color.WHITE);
        title.setTextSize(16);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(4, 12, 4, 0);
        card.addView(title);

        String desc = it.optString("description");
        if (!desc.isEmpty() && !"null".equals(desc)) {
            // The item's description (tvGuide.ts `describe`), in full: no line limit, so the card and
            // with it the row grow as tall as the longest one on the shelf.
            TextView d = new TextView(this);
            d.setText(desc);
            d.setTextColor(0xFFB8C0CA);
            d.setTextSize(13);
            d.setLineSpacing(0, 1.15f);
            d.setPadding(4, 6, 4, 0);
            card.addView(d);
        }

        card.setOnFocusChangeListener((v, focused) -> {
            bg.setColor(focused ? 0xFF3A3A3A : Color.TRANSPARENT);
            v.animate().scaleX(focused ? 1.06f : 1f).scaleY(focused ? 1.06f : 1f).setDuration(120).start();
        });
        card.setOnClickListener(v -> open(it));

        String image = it.optString("image");
        if (!image.isEmpty() && !"null".equals(image)) new Thread(() -> {
            Bitmap bm = fetch(this, image);
            if (bm != null) runOnUiThread(() -> img.setImageBitmap(bm));
        }, "guide-image").start();
        return card;
    }

    /** The site's icon with a white rim following its outline, fetched once per run of the app. */
    private static Bitmap badge(android.content.Context ctx, String site) {
        Bitmap b = BADGES.get(site);
        if (b != null) return b;
        Bitmap src = fetch(ctx, "https://www.google.com/s2/favicons?domain=" + site + "&sz=128");
        if (src == null) return null;
        int r = Math.max(2, src.getWidth() / 20);
        b = Bitmap.createBitmap(src.getWidth() + 2 * r, src.getHeight() + 2 * r, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint white = new Paint(Paint.FILTER_BITMAP_FLAG);
        white.setColorFilter(new PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN));
        for (int a = 0; a < 360; a += 15) {
            double t = Math.toRadians(a);
            c.drawBitmap(src, (float) (r + r * Math.cos(t)), (float) (r + r * Math.sin(t)), white);
        }
        c.drawBitmap(src, r, r, new Paint(Paint.FILTER_BITMAP_FLAG));
        BADGES.put(site, b);
        return b;
    }

    private static Bitmap fetch(android.content.Context ctx, String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10_000);
            c.setReadTimeout(15_000);
            try (InputStream in = c.getInputStream()) { return BitmapFactory.decodeStream(in); }
        } catch (Exception e) {
            Log.e(BootReceiver.TAG, "guide: image " + url + ": " + e);
            Report.failOnce(ctx, "image " + url, "guide-image-failed", "url", url, "error", String.valueOf(e));
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void open(JSONObject it) {
        try {
            String url = it.getString("url");
            Intent i = url.startsWith("intent:") ? Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                    : new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            String pkg = it.optString("package");
            if (i.getPackage() == null && i.getComponent() == null && !pkg.isEmpty() && !"null".equals(pkg)) i.setPackage(pkg);
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Log.e(BootReceiver.TAG, "guide: open " + it + ": " + e);
            Report.fail(this, "guide-open-failed", "url", it.optString("url"), "error", String.valueOf(e));
        }
    }
}
