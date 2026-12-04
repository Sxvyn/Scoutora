package io.github.sxvyn.scoutora;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.graphics.Typeface;
import android.net.Uri;
import android.widget.Toast;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Marketplace overlay: a floating bubble. Each tap reads what's on screen (on-device text recognition),
 * finds listing prices + titles, matches them to Scoutora's prices and draws profit tags over them.
 * Screen capture only runs while the overlay is on, and Android shows its capture indicator the whole time.
 */
public class OverlayService extends Service {
    static final String CHANNEL = "overlay";
    static volatile boolean running = false;
    private static final Pattern PRICE = Pattern.compile("^\\$\\s?([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\b.*");

    private WindowManager wm;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private Image latest;
    private final Object lock = new Object();
    private HandlerThread captureThread;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private TextRecognizer recognizer;
    private ImageView bubble;
    private TagView tags;
    private int width, height, dpi;

    private volatile List<Item> catalog = new ArrayList<>();
    private double feePct = 13, ship = 5;
    private String ebayUrl = "", ebayKey = "";

    static class Item { String name; double resale; Set<String> words; }
    static class Tag { RectF box; String text; int color; String query; TextView view; boolean side; }
    private final List<View> chipViews = new ArrayList<>();

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        if (running || intent == null) return START_NOT_STICKY;
        startInForeground();
        int code = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra("data");
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) { stopSelf(); return START_NOT_STICKY; }
        running = true;
        loadCatalog();
        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        startCapture();
        addTagLayer();
        addBubble();
        Toast.makeText(this, "Scoutora overlay on. Open Marketplace and tap the bubble.", Toast.LENGTH_LONG).show();
        return START_NOT_STICKY;
    }

    private void startInForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Marketplace overlay", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, OverlayService.class).setAction("stop"),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .setContentTitle("Scoutora overlay is on")
                .setContentText("Tap the bubble on a Marketplace page to see profit. Tap Stop to turn off.")
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(7, n);
    }

    private static String normUrl(String u) {
        u = u == null ? "" : u.trim();
        if (u.isEmpty()) return "";
        if (!u.matches("(?i)^https?://.*")) u = "https://" + u;
        try { URL x = new URL(u); return x.getProtocol() + "://" + x.getHost(); } catch (Exception e) { return ""; }
    }

    private void loadCatalog() {
        try {
            File f = new File(getFilesDir(), "overlay.json");
            JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            JSONObject s = o.optJSONObject("settings");
            if (s != null) {
                feePct = s.optDouble("fee", 13); ship = s.optDouble("ship", 5);
                ebayUrl = normUrl(s.optString("ebayProxy", "")); ebayKey = s.optString("ebayKey", "").trim();
            }
            JSONArray a = o.optJSONArray("catalog");
            List<Item> fresh = new ArrayList<>();
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject j = a.getJSONObject(i);
                Item it = new Item();
                it.name = j.optString("n"); it.resale = j.optDouble("r", 0); it.words = words(it.name);
                if (it.resale > 0 && it.words.size() >= 2) fresh.add(it);
            }
            catalog = fresh;
        } catch (Exception ignored) { }
    }

    private void startCapture() {
        DisplayMetrics m = getResources().getDisplayMetrics();
        if (Build.VERSION.SDK_INT >= 30) {
            Rect b = ((WindowManager) getSystemService(WINDOW_SERVICE)).getMaximumWindowMetrics().getBounds();
            width = b.width(); height = b.height();
        } else { width = m.widthPixels; height = m.heightPixels; }
        dpi = m.densityDpi;
        captureThread = new HandlerThread("capture"); captureThread.start();
        Handler h = new Handler(captureThread.getLooper());
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(OverlayService.this::stopSelf); }
        }, h);
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(r -> {
            Image img = r.acquireLatestImage();
            if (img == null) return;
            synchronized (lock) { if (latest != null) latest.close(); latest = img; }
        }, h);
        display = projection.createVirtualDisplay("scoutora", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, h);
    }

    private WindowManager.LayoutParams params(int w, int h, int extraFlags) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | extraFlags,
                PixelFormat.TRANSLUCENT);
        if (Build.VERSION.SDK_INT >= 28)
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        p.gravity = Gravity.TOP | Gravity.START;
        return p;
    }

    private void addTagLayer() {
        tags = new TagView(this);
        wm.addView(tags, params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS));
    }

    private void addBubble() {
        int size = (int) (58 * getResources().getDisplayMetrics().density);
        bubble = new ImageView(this);
        bubble.setImageResource(R.mipmap.ic_launcher);
        GradientDrawable bg = new GradientDrawable(); bg.setShape(GradientDrawable.OVAL); bg.setColor(Color.parseColor("#0a0910"));
        bg.setStroke((int) (3 * getResources().getDisplayMetrics().density), Color.parseColor("#a78bfa"));
        bubble.setBackground(bg); bubble.setClipToOutline(true); bubble.setElevation(12);
        int pad = size / 10; bubble.setPadding(pad, pad, pad, pad);
        WindowManager.LayoutParams p = params(size, size, 0);
        p.x = width - size - size / 4; p.y = height / 3;
        bubble.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy; int px, py; long down; boolean moved;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN: sx = e.getRawX(); sy = e.getRawY(); px = p.x; py = p.y; down = System.currentTimeMillis(); moved = false; return true;
                    case MotionEvent.ACTION_MOVE:
                        if (Math.abs(e.getRawX() - sx) + Math.abs(e.getRawY() - sy) > 20) moved = true;
                        if (moved) { p.x = px + (int) (e.getRawX() - sx); p.y = py + (int) (e.getRawY() - sy); wm.updateViewLayout(bubble, p); }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) { if (System.currentTimeMillis() - down > 700) stopSelf(); else scan(); }
                        return true;
                }
                return false;
            }
        });
        wm.addView(bubble, p);
    }

    /** Clear old tags, wait for a fresh frame, then read the screen. */
    private void scan() {
        loadCatalog();
        showChips(Collections.emptyList());
        tags.set(Collections.emptyList(), "Reading listings…");
        bubble.setAlpha(0.5f);
        main.postDelayed(() -> {
            Bitmap shot = grab();
            if (shot == null) { done(Collections.emptyList(), "Couldn't read the screen. Try again."); return; }
            recognizer.process(InputImage.fromBitmap(shot, 0))
                    .addOnSuccessListener(text -> pool.execute(() -> analyze(text)))
                    .addOnFailureListener(e -> done(Collections.emptyList(), "Text reading failed. Try again."));
        }, 250);
    }

    private Bitmap grab() {
        synchronized (lock) {
            if (latest == null) return null;
            Image.Plane pl = latest.getPlanes()[0];
            ByteBuffer buf = pl.getBuffer();
            int ps = pl.getPixelStride(), rs = pl.getRowStride(), w = latest.getWidth(), h = latest.getHeight();
            Bitmap b = Bitmap.createBitmap(rs / ps, h, Bitmap.Config.ARGB_8888);
            buf.rewind(); b.copyPixelsFromBuffer(buf);
            return Bitmap.createBitmap(b, 0, 0, w, h);
        }
    }

    private void analyze(Text text) {
        List<Text.Line> lines = new ArrayList<>();
        for (Text.TextBlock b : text.getTextBlocks()) for (Text.Line l : b.getLines()) if (l.getBoundingBox() != null) lines.add(l);
        List<Tag> out = new ArrayList<>();
        List<String> unknownTitles = new ArrayList<>(); List<Tag> unknownTags = new ArrayList<>(); List<Double> unknownPrices = new ArrayList<>();
        for (Text.Line pl : lines) {
            Matcher mt = PRICE.matcher(pl.getText().trim());
            if (!mt.matches() || ITEM_AFTER.matcher(pl.getText().trim()).matches()) continue;
            double price;
            try { price = Double.parseDouble(mt.group(1).replace(",", "")); } catch (NumberFormatException e) { continue; }
            Rect pb = pl.getBoundingBox();
            String title = findTitle(lines, pl, pb);
            if (title.isEmpty()) continue;
            Tag t = new Tag(); t.box = new RectF(pb);
            Item best = match(title);
            t.query = best != null ? best.name : title;
            if (best != null) fill(t, price, best.resale, shortName(best.name));
            else if (!ebayUrl.isEmpty() && unknownTitles.size() < 8) {
                t.text = "Checking eBay…"; t.color = Color.parseColor("#4b4560");
                unknownTitles.add(title); unknownTags.add(t); unknownPrices.add(price);
            } else { t.text = "? not in Scoutora"; t.color = Color.parseColor("#4b4560"); }
            out.add(t);
        }
        // bulk lots: description lines like "Zelda BOTW - $40" or "$15 Pikachu plush"
        int inline = 0;
        for (Text.Line l : lines) {
            if (inline >= 15) break;
            String raw = l.getText().trim();
            String item = null; double price = 0;
            Matcher a = ITEM_THEN_PRICE.matcher(raw), b = ITEM_AFTER.matcher(raw), c = ITEM_THEN_DOLLARS.matcher(raw);
            try {
                if (a.matches()) { item = a.group(1); price = Double.parseDouble(a.group(2).replace(",", "")); }
                else if (b.matches()) { item = b.group(2); price = Double.parseDouble(b.group(1).replace(",", "")); }
                else if (c.matches()) { item = c.group(1); price = Double.parseDouble(c.group(2)); }
            } catch (NumberFormatException e) { continue; }
            if (item == null || price <= 0) continue;
            item = item.replaceAll("^[\\s\\-–—•*·>#0-9.)]+(?=[A-Za-z])", "").replaceAll("(?i)[\\s\\-–—:=@|,(]+$", "")
                       .replaceAll("(?i)\\b(each|ea|obo|firm|or best offer|for all|for both)\\b", "").trim();
            if (item.length() < 3 || !item.matches(".*[A-Za-z]{2,}.*") || JUNK.matcher(item).matches()) continue;
            Tag t = new Tag(); t.box = new RectF(l.getBoundingBox()); t.side = true;
            Item best = match(item);
            t.query = best != null ? best.name : item;
            if (best != null) fill(t, price, best.resale, shortName(best.name));
            else if (!ebayUrl.isEmpty() && unknownTitles.size() < 18) {
                t.text = "Checking eBay…"; t.color = Color.parseColor("#4b4560");
                unknownTitles.add(item); unknownTags.add(t); unknownPrices.add(price);
            } else { t.text = "? not in Scoutora"; t.color = Color.parseColor("#4b4560"); }
            out.add(t); inline++;
        }
        done(out, out.isEmpty() ? "No prices found. Tap \"See more\" to open the description, then tap the bubble." : null);
        for (int i = 0; i < unknownTitles.size(); i++) {
            final String q = unknownTitles.get(i); final Tag t = unknownTags.get(i); final double price = unknownPrices.get(i);
            pool.execute(() -> {
                double est = ebayEstimate(q);
                if (est > 0) fill(t, price, est, "eBay est.");
                else t.text = est == -1 ? "eBay key wrong: fix in Settings" : est == -2 ? "? eBay not reachable" : "? no eBay match";
                main.post(() -> styleChip(t));
            });
        }
    }

    // "Zelda BOTW - $40", "Pikachu plush $15 each"
    private static final Pattern ITEM_THEN_PRICE = Pattern.compile("^(.*?[A-Za-z]{2,}.*?)[\\s\\-–—:=@|,(]*\\$\\s?([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\b.*$");
    // "$40 Zelda BOTW", "$40 - Zelda"
    private static final Pattern ITEM_AFTER = Pattern.compile("^\\$\\s?([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*[-–—:=]?\\s*(.*[A-Za-z]{3,}.*)$");
    // "Zelda BOTW 40$", "Zelda 40 dollars"
    private static final Pattern ITEM_THEN_DOLLARS = Pattern.compile("(?i)^(.*?[A-Za-z]{2,}.*?)[\\s\\-–—:=]+([0-9]{1,5}(?:\\.[0-9]{1,2})?)\\s?(\\$|dollars|bucks)(\\W.*)?$");

    private static final Pattern JUNK = Pattern.compile("(?i).*(\\bago\\b|just listed|listed |\\bmiles?\\b|\\bmi\\b|away|shipping|\\bships?\\b|tax|\\$|delivery|pickup|buy now|make an offer|add to cart|message|send|seller|details|condition|is this still|sponsored|today's picks|·).*");

    private boolean titleLike(String t) {
        t = t.trim();
        return t.length() >= 4 && t.matches(".*[A-Za-z]{2,}.*") && !PRICE.matcher(t).matches() && !JUNK.matcher(t).matches();
    }

    // Grid view: the title sits under the price. Listing page: the title sits above it (often 2 lines).
    private String findTitle(List<Text.Line> lines, Text.Line price, Rect pb) {
        int maxGap = Math.max(pb.height() * 4, 40), maxDx = Math.max(width / 8, 40);
        Text.Line below = null; int bestBelow = Integer.MAX_VALUE;
        List<Text.Line> above = new ArrayList<>();
        for (Text.Line l : lines) {
            if (l == price) continue;
            Rect b = l.getBoundingBox();
            if (Math.abs(b.left - pb.left) > maxDx) continue;
            int down = b.top - pb.top, up = pb.top - b.bottom;
            if (down > 0 && down <= maxGap && down < bestBelow && titleLike(l.getText())) { bestBelow = down; below = l; }
            if (up >= -pb.height() / 2 && b.top < pb.top && up <= maxGap * 2 && titleLike(l.getText())) above.add(l);
        }
        above.sort((x, y) -> y.getBoundingBox().top - x.getBoundingBox().top);   // nearest first
        // a title right on top of the price means a listing page: use it even if there's text underneath
        boolean tightAbove = !above.isEmpty() && pb.top - above.get(0).getBoundingBox().bottom <= pb.height() * 1.5;
        if (below != null && !tightAbove) return below.getText().trim();
        if (above.isEmpty()) return "";
        StringBuilder t = new StringBuilder(above.get(0).getText().trim());
        Rect last = above.get(0).getBoundingBox();
        for (int i = 1; i < above.size() && i < 3; i++) {
            Rect b = above.get(i).getBoundingBox();
            if (last.top - b.bottom > last.height()) break;
            t.insert(0, above.get(i).getText().trim() + " "); last = b;
        }
        return t.toString();
    }

    private void fill(Tag t, double price, double resale, String label) {
        double profit = resale * (1 - feePct / 100.0) - ship - price;
        String sign = profit >= 0 ? "+$" : "-$";
        t.text = sign + Math.round(Math.abs(profit)) + " profit · " + label;
        t.color = profit >= Math.max(10, price * 0.3) ? Color.parseColor("#1f9d55")
                : profit > 0 ? Color.parseColor("#b8860b") : Color.parseColor("#b3343a");
    }

    private Item match(String title) {
        Set<String> q = words(title);
        if (q.size() < 2) return null;
        Item best = null; double bestScore = 0;
        for (Item it : catalog) {
            int hits = 0; for (String w : it.words) if (q.contains(w)) hits++;
            double score = hits / (double) Math.min(it.words.size(), 6);
            if (hits >= 2 && score > bestScore) { bestScore = score; best = it; }
        }
        return bestScore >= 0.6 ? best : null;
    }

    private double ebayEstimate(String title) {
        String clean = title.replaceAll("(\\.\\.\\.|…)$", "").replaceAll("[^A-Za-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
        String[] w = clean.split(" ");
        double r = ebaySearch(String.join(" ", java.util.Arrays.copyOf(w, Math.min(w.length, 9))));
        if (r == 0 && w.length > 5) r = ebaySearch(String.join(" ", java.util.Arrays.copyOf(w, 5)));
        return r;
    }

    private double ebaySearch(String q) {
        try {
            URL u = new URL(ebayUrl + "/search?q=" + URLEncoder.encode(q, "UTF-8"));
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(10000);
            c.setRequestProperty("X-App-Key", ebayKey);
            c.setRequestProperty("Origin", "https://sxvyn.github.io");
            int code = c.getResponseCode();
            if (code == 401) return -1;
            if (code != 200) return -2;
            InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] chunk = new byte[8192]; int n; while ((n = in.read(chunk)) > 0) bo.write(chunk, 0, n);
            JSONArray items = new JSONObject(bo.toString("UTF-8")).optJSONArray("items");
            List<Double> ps = new ArrayList<>();
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                double v = it.optDouble("price", 0) + it.optDouble("ship", 0);
                if (v > 0) ps.add(v);
            }
            if (ps.size() < 3) return 0;
            Collections.sort(ps);
            List<Double> core = ps.subList((int) (ps.size() * .1), Math.max((int) (ps.size() * .9), (int) (ps.size() * .1) + 1));
            return core.get(core.size() / 2) * 0.85;   // asking prices run above sold prices
        } catch (Exception e) { return -2; }
    }

    private void done(List<Tag> list, String message) {
        main.post(() -> {
            bubble.setAlpha(1f);
            tags.set(Collections.emptyList(), message);
            showChips(list);
            main.removeCallbacksAndMessages("clear");
            main.postAtTime(() -> { tags.set(Collections.emptyList(), null); showChips(Collections.emptyList()); }, "clear",
                    android.os.SystemClock.uptimeMillis() + (list.isEmpty() ? 4000 : 30000));
        });
    }

    /** Each tag is a small tappable window: tap it to open eBay sold listings for that item. */
    private void showChips(List<Tag> list) {
        for (View v : chipViews) try { wm.removeView(v); } catch (Exception ignored) { }
        chipViews.clear();
        float d = getResources().getDisplayMetrics().density;
        for (Tag t : list) {
            TextView tv = new TextView(this);
            tv.setTextColor(Color.WHITE); tv.setTextSize(13); tv.setTypeface(Typeface.DEFAULT_BOLD); tv.setSingleLine(true);
            int px = (int) (8 * d), py = (int) (4 * d); tv.setPadding(px, py, px, py);
            tv.setElevation(6 * d);
            t.view = tv; styleChip(t);
            tv.setOnClickListener(v -> openSold(t));
            WindowManager.LayoutParams p = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
            int h = (int) (28 * d);
            if (t.side) {
                p.gravity = Gravity.TOP | Gravity.END; p.x = (int) (4 * d);
                p.y = (int) (t.box.centerY() - h / 2f);
            } else {
                p.x = Math.max((int) (4 * d), Math.min((int) t.box.left, width - (int) (250 * d)));
                p.y = (int) t.box.top - h - (int) (2 * d);
                if (p.y < 0) p.y = (int) t.box.bottom + (int) (2 * d);
            }
            try { wm.addView(tv, p); chipViews.add(tv); } catch (Exception ignored) { }
        }
    }

    private void styleChip(Tag t) {
        if (t.view == null) return;
        t.view.setText(t.query != null ? t.text + "  ·  Sold ›" : t.text);
        GradientDrawable g = new GradientDrawable();
        g.setColor(t.color); g.setCornerRadius(9 * getResources().getDisplayMetrics().density);
        g.setStroke((int) getResources().getDisplayMetrics().density, Color.parseColor("#55ffffff"));
        t.view.setBackground(g);
    }

    private void openSold(Tag t) {
        if (t.query == null) return;
        try {
            String q = t.query.replaceAll("(\\.\\.\\.|…)$", "").replaceAll("[^A-Za-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
            String[] w = q.split(" ");
            q = String.join(" ", java.util.Arrays.copyOf(w, Math.min(w.length, 9)));
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.ebay.com/sch/i.html?_nkw=" + URLEncoder.encode(q, "UTF-8")
                    + "&LH_Sold=1&LH_Complete=1&_sop=13"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) { Toast.makeText(this, "Couldn't open eBay", Toast.LENGTH_SHORT).show(); }
    }

    static Set<String> words(String s) {
        Set<String> out = new HashSet<>();
        for (String w : s.toLowerCase(Locale.US).replaceAll("[^a-z0-9 ]", " ").split("\\s+"))
            if (w.length() > 2 && !w.equals("the") && !w.equals("and") && !w.equals("for") && !w.equals("new")) out.add(w);
        return out;
    }

    static String shortName(String n) { return n.length() > 22 ? n.substring(0, 21) + "…" : n; }

    @Override
    public void onDestroy() {
        running = false;
        main.removeCallbacksAndMessages(null);
        try { if (bubble != null) wm.removeView(bubble); } catch (Exception ignored) { }
        try { if (tags != null) wm.removeView(tags); } catch (Exception ignored) { }
        for (View v : chipViews) try { wm.removeView(v); } catch (Exception ignored) { }
        if (display != null) display.release();
        synchronized (lock) { if (latest != null) { latest.close(); latest = null; } }
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (captureThread != null) captureThread.quitSafely();
        if (recognizer != null) recognizer.close();
        pool.shutdownNow();
        stopForeground(true);
        super.onDestroy();
    }

    /** Full-screen, touch-through layer that draws the profit tags. */
    static class TagView extends View {
        private final List<Tag> items = new ArrayList<>();
        private String message;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] loc = new int[2];
        private final float d;
        TagView(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            ink.setColor(Color.WHITE); ink.setTextSize(13 * d); ink.setFakeBoldText(true);
        }
        void set(List<Tag> list, String msg) { items.clear(); items.addAll(list); message = msg; invalidate(); }
        @Override protected void onDraw(Canvas c) {
            getLocationOnScreen(loc);
            for (Tag t : items) {
                float tw = ink.measureText(t.text), pad = 6 * d, h = 24 * d;
                float x = Math.max(4 * d, Math.min(t.box.left - loc[0], getWidth() - tw - pad * 2 - 4 * d));
                float y = t.box.top - loc[1] - h - 2 * d;
                if (y < 0) y = t.box.bottom - loc[1] + 2 * d;
                fill.setColor(t.color);
                c.drawRoundRect(new RectF(x, y, x + tw + pad * 2, y + h), 8 * d, 8 * d, fill);
                c.drawText(t.text, x + pad, y + h - 7 * d, ink);
            }
            if (message != null) {
                float tw = ink.measureText(message), pad = 10 * d, h = 34 * d, x = (getWidth() - tw) / 2 - pad, y = getHeight() * 0.12f;
                fill.setColor(Color.parseColor("#E6241f35"));
                c.drawRoundRect(new RectF(x, y, x + tw + pad * 2, y + h), 12 * d, 12 * d, fill);
                c.drawText(message, x + pad, y + h - 12 * d, ink);
            }
        }
    }
}
