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
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
import java.util.concurrent.Future;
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
    private String ebayUrl = "", ebayKey = "", gKey = "", gModel = "";
    private View panel;

    static class Item { String name; double resale; Set<String> words; boolean you; }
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
                gKey = s.optString("gkey", "").trim(); gModel = s.optString("gmodel", "").trim();
            }
            JSONArray a = o.optJSONArray("catalog");
            List<Item> fresh = new ArrayList<>();
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject j = a.getJSONObject(i);
                Item it = new Item();
                it.name = j.optString("n"); it.resale = j.optDouble("r", 0); it.you = j.optBoolean("y", false); it.words = words(it.name);
                if (it.resale > 0 && it.words.size() >= 1) fresh.add(it);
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
        removePanel();
        tags.set(Collections.emptyList(), "Reading listings…");
        bubble.setAlpha(0.5f);
        main.postDelayed(() -> {
            Bitmap shot = grab();
            if (shot == null) { done(Collections.emptyList(), "Couldn't read the screen. Try again."); return; }
            recognizer.process(InputImage.fromBitmap(shot, 0))
                    .addOnSuccessListener(text -> pool.execute(() -> analyze(text, shot)))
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

    private void analyze(Text text, Bitmap shot) {
        List<Text.Line> lines = new ArrayList<>();
        for (Text.TextBlock b : text.getTextBlocks()) for (Text.Line l : b.getLines()) if (l.getBoundingBox() != null) lines.add(l);
        List<Tag> out = new ArrayList<>();
        readCondition(screenText(lines));
        List<String> unknownTitles = new ArrayList<>(); List<Tag> unknownTags = new ArrayList<>(); List<Double> unknownPrices = new ArrayList<>();
        int mainCount = 0; double mainPrice = 0; String mainTitle = "";
        for (Text.Line pl : lines) {
            Matcher mt = PRICE.matcher(pl.getText().trim());
            if (!mt.matches() || ITEM_AFTER.matcher(pl.getText().trim()).matches()) continue;
            double price;
            try { price = Double.parseDouble(mt.group(1).replace(",", "")); } catch (NumberFormatException e) { continue; }
            Rect pb = pl.getBoundingBox();
            String title = findTitle(lines, pl, pb);
            if (title.isEmpty()) continue;
            mainCount++; mainPrice = price; mainTitle = title;
            Tag t = new Tag(); t.box = new RectF(pb);
            Item best = match(title);
            t.query = best != null ? best.name : title;
            if (best != null) fill(t, price, adj(best), best.you ? "your sales" : shortName(best.name));
            else if (!ebayUrl.isEmpty() && unknownTitles.size() < 8) {
                t.text = "Checking eBay…"; t.color = Color.parseColor("#4b4560");
                unknownTitles.add(title); unknownTags.add(t); unknownPrices.add(price);
            } else { t.text = "? not in Scoutora"; t.color = Color.parseColor("#4b4560"); }
            out.add(t);
        }
        final boolean deep = !gKey.isEmpty() && (mainCount == 1 || (mainCount == 0 && hasDescription(lines)));
        // bulk lots: description lines like "Zelda BOTW - $40" or "$15 Pikachu plush"
        int inline = 0;
        for (Text.Line l : lines) {
            if (deep || inline >= 15) break;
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
            if (best != null) fill(t, price, adj(best), best.you ? "your sales" : shortName(best.name));
            else if (!ebayUrl.isEmpty() && unknownTitles.size() < 18) {
                t.text = "Checking eBay…"; t.color = Color.parseColor("#4b4560");
                unknownTitles.add(item); unknownTags.add(t); unknownPrices.add(price);
            } else { t.text = "? not in Scoutora"; t.color = Color.parseColor("#4b4560"); }
            out.add(t); inline++;
        }
        done(out, out.isEmpty() && !deep ? "No prices found. Tap \"See more\" to open the description, then tap the bubble." : null);
        if (deep) {
            final String t0 = mainTitle, scr = screenText(lines); final double ask = mainPrice;
            main.post(() -> showPanel(null, "Reading the photo, title and description…", 0));
            pool.execute(() -> breakdown(t0, ask, scr, shot));
        }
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

    // Scoutora's price guide is for new/sealed items: a used listing is worth less
    private double adj(Item it) { return it.you ? it.resale : it.resale * ("used".equals(listingCond) ? 0.7 * gradeMul : 1); }

    private Item match(String title) {
        Set<String> q = words(title);
        if (q.isEmpty()) return null;
        Item best = null; double bestScore = 0;
        for (Item it : catalog) {
            if (it.words.isEmpty()) continue;
            int hits = 0; boolean numOk = true;
            for (String w : it.words) { if (q.contains(w)) hits++; else if (w.matches(".*\\d.*")) numOk = false; }
            int need = Math.min(it.words.size(), 2);
            double score = hits / (double) Math.min(it.words.size(), 5);
            if (numOk && hits >= need && score > bestScore) { bestScore = score; best = it; }
        }
        return bestScore >= 0.75 ? best : null;   // when unsure, let eBay price the listing instead
    }

    // ---------- eBay pricing: same engine as the app's scanner ----------
    // fixed-price listings (Best Offer and stale listings adjusted) + auctions about to end, condition-matched,
    // with look-alikes (lots, empty boxes, for-parts, wrong model numbers) thrown out
    private final java.util.concurrent.ConcurrentHashMap<String, Double> estCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final ExecutorService net = Executors.newFixedThreadPool(6);
    private volatile String listingCond = "";      // "new", "used", or "" from the listing's Condition line
    private volatile double gradeMul = 1;          // Used - Like New / Good / Fair
    private static final Pattern LJUNK = Pattern.compile("(?i)\\b(lots?|bundle|bulk|wholesale|empty box|box only|case only|no cards|for parts|parts only|broken|not working|untested|as is|replica|inspired|dupe|custom|sticker|decal|poster|keychain|proxy|digital code|code only|read description|damaged|repack|mystery|you pick|pick one|choose)\\b");
    private static final Set<String> QSTOP = new HashSet<>(java.util.Arrays.asList("new the and for with in of a an sealed brand nib nwt nwb authentic genuine official edition set box size".split(" ")));
    private static final Pattern COND_USED = Pattern.compile("(?i)\\bused\\s*[-–—:]?\\s*(like new|good|fair)\\b");
    private static final Pattern COND_NEW = Pattern.compile("(?i)\\bcondition\\b[\\s:]*\\n?\\s*new\\b");

    private void readCondition(String screen) {
        Matcher m = COND_USED.matcher(screen);
        if (m.find()) { listingCond = "used"; String g = m.group(1).toLowerCase(Locale.US); gradeMul = g.contains("like") ? 1.0 : g.contains("good") ? 0.92 : 0.75; return; }
        if (COND_NEW.matcher(screen).find() || screen.matches("(?is).*\\b(brand new|sealed|new in box|nib|bnib|nwt|new with tags)\\b.*")) { listingCond = "new"; gradeMul = 1; return; }
        if (screen.matches("(?is).*\\b(used|pre-?owned|opened|worn)\\b.*")) { listingCond = "used"; gradeMul = 0.92; return; }
        listingCond = ""; gradeMul = 1;
    }

    private double ebayEstimate(String title) { return ebayEstimate(title, listingCond); }

    private double ebayEstimate(String title, String cond) {
        String clean = title.replaceAll("(\\.\\.\\.|…)$", "").replaceAll("[^A-Za-z0-9 .]", " ").replaceAll("\\s+", " ").trim();
        String[] w = clean.split(" ");
        String q9 = String.join(" ", java.util.Arrays.copyOf(w, Math.min(w.length, 9)));
        String key = cond + "|" + q9.toLowerCase(Locale.US);
        Double hit = estCache.get(key); if (hit != null) return hit;
        double r = ebayPrice(q9, cond);
        if (r == 0 && w.length > 5) r = ebayPrice(String.join(" ", java.util.Arrays.copyOf(w, 5)), cond);
        if (r > 0) estCache.put(key, r);
        return r;
    }

    private static final class Fetch { int code; JSONArray items; }

    private Fetch fetch(String q, String extra) {
        Fetch f = new Fetch();
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(ebayUrl + "/search?q=" + URLEncoder.encode(q, "UTF-8") + extra).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(10000);
            c.setRequestProperty("X-App-Key", ebayKey);
            c.setRequestProperty("Origin", "https://sxvyn.github.io");
            f.code = c.getResponseCode();
            if (f.code == 200) f.items = new JSONObject(readAll(c.getInputStream())).optJSONArray("items");
        } catch (Exception e) { f.code = -2; }
        return f;
    }

    private static List<String> qTokens(String q) {
        List<String> out = new ArrayList<>();
        for (String w : q.toLowerCase(Locale.US).replaceAll("[^a-z0-9.\\s]", " ").split("\\s+"))
            if (w.length() > 1 && !QSTOP.contains(w) && !out.contains(w)) out.add(w);
        return out;
    }

    // keep only listings that are really the same item
    private static List<JSONObject> relevant(String q, JSONArray arr) {
        List<JSONObject> out = new ArrayList<>();
        if (arr == null) return out;
        boolean qJunk = LJUNK.matcher(q).find();
        List<String> qt = qTokens(q);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i); if (it == null) continue;
            String t = " " + it.optString("title", "").toLowerCase(Locale.US).replaceAll("[^a-z0-9.\\s]", " ").replaceAll("\\s+", " ") + " ";
            if (!qJunk && LJUNK.matcher(t).find()) continue;
            int hits = 0; boolean ok = true;
            for (String w : qt) {
                if (t.contains(" " + w + " ") || t.contains(" " + w.replaceAll("s$", "") + " ") || (w.length() > 4 && t.contains(w))) hits++;
                else if (w.matches(".*\\d.*")) { ok = false; break; }   // model numbers, sizes and years must match
            }
            if (!ok || (!qt.isEmpty() && hits / (double) qt.size() < (qt.size() <= 2 ? 1 : 0.6))) continue;
            out.add(it);
        }
        return out;
    }

    private static boolean isNewListing(JSONObject it) {
        String t = (it.optString("cond", "") + " " + it.optString("title", "")).toLowerCase(Locale.US);
        if (t.matches(".*(pre-?owned|\\bused\\b|open box|new other|opened|refurb|for parts).*")) return false;
        return t.matches(".*(\\bnew\\b|sealed|nwt|bnib|nib).*");
    }

    private static double pctl(List<Double> a, double q) {
        if (a.isEmpty()) return 0;
        List<Double> b = new ArrayList<>(a); Collections.sort(b);
        double i = (b.size() - 1) * q; int lo = (int) Math.floor(i);
        return b.get(lo) + (b.get(Math.min(lo + 1, b.size() - 1)) - b.get(lo)) * (i - lo);
    }

    private static long ageDays(String iso) { try { return (System.currentTimeMillis() - java.time.Instant.parse(iso).toEpochMilli()) / 86_400_000L; } catch (Exception e) { return -1; } }
    private static double hoursLeft(String iso) { try { return (java.time.Instant.parse(iso).toEpochMilli() - System.currentTimeMillis()) / 3_600_000.0; } catch (Exception e) { return -1; } }

    private double ebayPrice(String q, String cond) {
        String c = "new".equals(cond) ? "&cond=new" : "used".equals(cond) ? "&cond=used" : "";
        Future<Fetch> fixedF = net.submit(() -> fetch(q, c));
        Future<Fetch> aucF = net.submit(() -> fetch(q, c + "&auction=1"));
        Fetch fixed, auc;
        try { fixed = fixedF.get(); auc = aucF.get(); } catch (Exception e) { return -2; }
        if (fixed.code == 401) return -1;
        if (fixed.code != 200 && auc.code != 200) return -2;
        double condFactor = 1;
        List<JSONObject> L = relevant(q, fixed.items);
        if (L.size() < 3 && !c.isEmpty()) {          // nothing in this condition: use every condition
            List<JSONObject> all = relevant(q, fetch(q, "").items);
            if ("used".equals(cond)) { List<JSONObject> nw = new ArrayList<>(); for (JSONObject it : all) if (isNewListing(it)) nw.add(it); if (nw.size() >= 3 && nw.size() == all.size()) condFactor = 0.7; }
            if (all.size() > L.size()) L = all;
        }
        // fixed price: Best Offer usually closes ~10% under ask; skip listings that sat 90+ days when there are fresh ones
        List<Double> fresh = new ArrayList<>(), any = new ArrayList<>();
        for (JSONObject it : L) {
            double v = (it.optDouble("price", 0) + it.optDouble("ship", 0)) * (it.optBoolean("offer", false) ? 0.9 : 1);
            if (v <= 0) continue;
            any.add(v); long age = ageDays(it.optString("created", "")); if (age < 0 || age <= 90) fresh.add(v);
        }
        List<Double> ps = fresh.size() >= 5 ? fresh : any;
        if (ps.size() >= 3) { double m = pctl(ps, .5); List<Double> core = new ArrayList<>(); for (double v : ps) if (v >= m * .35 && v <= m * 3) core.add(v); if (core.size() >= 3) ps = core; }
        double ask = ps.size() >= 3 ? pctl(ps, ps.size() >= 8 ? .4 : .45) * .95 : 0;
        // auctions ending within 48h with bids: current bid + a little for last-minute bidding
        List<Double> au = new ArrayList<>();
        for (JSONObject it : relevant(q, auc.items)) {
            double bid = it.optDouble("bid", 0); int bids = it.optInt("bids", 0); double h = hoursLeft(it.optString("end", ""));
            if (bid <= 0 || bids < 1 || h < 0 || h > 48) continue;
            au.add((bid + it.optDouble("ship", 0)) * (h < 2 ? 1.03 : h < 12 ? 1.08 : 1.15) * (bids >= 8 ? .98 : 1));
        }
        double auction = au.size() >= 2 ? pctl(au, .5) : 0;
        double est;
        if (ask > 0 && auction > 0 && auction > ask * .4 && auction < ask * 2.5) { double wa = au.size() >= 4 ? .6 : .45; est = auction * wa + ask * (1 - wa); }
        else est = ask > 0 ? ask : auction;
        return est > 0 ? est * condFactor * ("used".equals(cond) ? gradeMul : 1) : 0;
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


    // ---------- description breakdown (PC builds, bundles, lots) ----------
    static class Part { String name; int qty = 1; double listed = Double.NaN, est = 0; }
    static class Breakdown { String title, condition = ""; double asking, total, profit; List<Part> parts = new ArrayList<>(); List<String> notes = new ArrayList<>(); }

    private static final Pattern DESC_HEAD = Pattern.compile("(?i)^(description|details|about this item|seller.?s description|specs?|specifications)\\b.*");

    private boolean hasDescription(List<Text.Line> lines) {
        int chars = 0;
        for (Text.Line l : lines) {
            String t = l.getText().trim();
            if (DESC_HEAD.matcher(t).matches()) return true;
            if (titleLike(t)) chars += t.length();
        }
        return chars > 160;
    }

    private String screenText(List<Text.Line> lines) {
        List<Text.Line> sorted = new ArrayList<>(lines);
        sorted.sort((a, b) -> a.getBoundingBox().top != b.getBoundingBox().top ? a.getBoundingBox().top - b.getBoundingBox().top : a.getBoundingBox().left - b.getBoundingBox().left);
        StringBuilder sb = new StringBuilder();
        for (Text.Line l : sorted) { if (sb.length() > 3500) break; sb.append(l.getText().trim()).append('\n'); }
        return sb.toString();
    }

    private void breakdown(String title, double asking, String screen, Bitmap shot) {
        String prompt = "The image is a screenshot of a Facebook Marketplace listing, and below is the text read from it. Listing title: \"" + title + "\". Asking price: " + (asking > 0 ? "$" + Math.round(asking) : "unknown")
                + ". Work out what is actually being sold using all three: the listing photo (look closely at brands, model names, logos, boxes, labels and visible parts), the title, and the description. "
                + "If the photo shows something the text doesn't mention, include it. Ignore app buttons, seller name, location, ratings and other listings.\n"
                + "Reply with JSON only: {\"items\":[{\"name\": a short eBay search query for one sellable item or component, e.g. \"RTX 3070 Founders Edition\", \"Ryzen 7 5800X\", \"32GB DDR4 3200 RAM 2x16GB\", \"1TB NVMe SSD\", \"750W 80+ Gold power supply\", \"qty\": number, \"price\": the price the description gives for this item, or null}], "
                + "\"condition\": short phrase or \"\", \"notes\": [up to 4 short facts that change the value, from the photo or text (e.g. \"photo shows RTX 3080, not 3070 as titled\", \"box included\"), also e.g. \"does not power on\", \"missing charger\", \"cracked screen\", \"sealed\"]}.\n"
                + "For a built PC or bundle, list each part that has resale value separately (GPU, CPU, motherboard, RAM, storage, power supply, case, cooler, monitor, accessories). For a lot, list each item. For a single item, list just that item with its exact model. At most 12 items.\n\nScreen text:\n" + screen;
        String img = null;
        try {
            Bitmap small = shot;
            int mx = Math.max(shot.getWidth(), shot.getHeight());
            if (mx > 1024) { float k = 1024f / mx; small = Bitmap.createScaledBitmap(shot, Math.round(shot.getWidth() * k), Math.round(shot.getHeight() * k), true); }
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            small.compress(Bitmap.CompressFormat.JPEG, 75, bo);
            img = android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (Exception ignored) { }
        JSONObject r = geminiJson(prompt, img);
        if (r == null) { main.post(() -> showPanel(null, "Couldn't read the description. The AI may be busy, or check your Gemini key in Settings.", 0)); return; }
        Breakdown b = new Breakdown(); b.title = title; b.asking = asking; b.condition = r.optString("condition", "");
        JSONArray notes = r.optJSONArray("notes");
        for (int i = 0; notes != null && i < notes.length() && i < 4; i++) { String n = notes.optString(i, "").trim(); if (!n.isEmpty()) b.notes.add(n); }
        JSONArray items = r.optJSONArray("items");
        for (int i = 0; items != null && i < items.length() && b.parts.size() < 12; i++) {
            JSONObject o = items.optJSONObject(i); if (o == null) continue;
            Part pt = new Part(); pt.name = o.optString("name", "").trim(); if (pt.name.length() < 2) continue;
            pt.qty = Math.max(1, Math.min(50, o.optInt("qty", 1)));
            if (!o.isNull("price")) { double v = o.optDouble("price", Double.NaN); if (v > 0) pt.listed = v; }
            b.parts.add(pt);
        }
        if (b.parts.isEmpty()) { main.post(() -> showPanel(null, "No items found in the description.", 0)); return; }
        main.post(() -> showPanel(null, "Pricing " + b.parts.size() + " item" + (b.parts.size() > 1 ? "s" : "") + " on eBay…", 0));
        final String cl = (b.condition + " " + String.join(" ", b.notes)).toLowerCase(Locale.US);
        final String partCond = cl.matches(".*(sealed|brand new|new in box|\\bnib\\b|unopened).*") ? "new" : cl.matches(".*(used|pre-?owned|opened|worn|tested|works).*") || b.parts.size() > 1 ? "used" : listingCond;
        if (!ebayUrl.isEmpty()) {
            ExecutorService ex = Executors.newFixedThreadPool(4);
            List<Future<?>> fs = new ArrayList<>();
            for (Part pt : b.parts) fs.add(ex.submit(() -> { Item known = match(pt.name); pt.est = known != null ? known.resale : Math.max(0, ebayEstimate(pt.name, partCond)); }));
            for (Future<?> fu : fs) try { fu.get(); } catch (Exception ignored) { }
            ex.shutdown();
        }
        int priced = 0;
        for (Part pt : b.parts) if (pt.est > 0) { b.total += pt.est * pt.qty; priced++; }
        b.profit = b.total * (1 - feePct / 100.0) - ship * Math.max(1, priced) - asking;
        main.post(() -> showPanel(b, null, 0));
    }

    private JSONObject geminiJson(String prompt, String imgB64) {
        List<String> models = new ArrayList<>();
        for (String m : new String[]{"gemini-flash-lite-latest", gModel, "gemini-flash-latest"}) if (m != null && !m.isEmpty() && !models.contains(m)) models.add(m);
        for (String m : models) {
            for (int think = 1; think >= 0; think--) {
                try {
                    JSONObject cfg = new JSONObject().put("responseMimeType", "application/json");
                    if (think == 1) cfg.put("thinkingConfig", new JSONObject().put("thinkingBudget", 0));
                    JSONObject body = new JSONObject()
                            .put("contents", new JSONArray().put(new JSONObject().put("parts", partsFor(prompt, imgB64))))
                            .put("generationConfig", cfg);
                    HttpURLConnection c = (HttpURLConnection) new URL("https://generativelanguage.googleapis.com/v1beta/models/" + URLEncoder.encode(m, "UTF-8") + ":generateContent").openConnection();
                    c.setRequestMethod("POST"); c.setDoOutput(true); c.setConnectTimeout(8000); c.setReadTimeout(20000);
                    c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-goog-api-key", gKey);
                    c.getOutputStream().write(body.toString().getBytes(StandardCharsets.UTF_8));
                    int code = c.getResponseCode();
                    if (code == 400 && think == 1) continue;   // model doesn't take the speed setting: ask again without it
                    if (code != 200) break;                    // busy or unavailable: next model
                    String txt = readAll(c.getInputStream());
                    JSONArray parts = new JSONObject(txt).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts");
                    StringBuilder t = new StringBuilder();
                    for (int i = 0; i < parts.length(); i++) t.append(parts.getJSONObject(i).optString("text", ""));
                    String clean = t.toString().trim().replaceAll("^```(json)?", "").replaceAll("```$", "").trim();
                    return new JSONObject(clean);
                } catch (Exception e) { break; }
            }
        }
        return null;
    }

    private static JSONArray partsFor(String prompt, String imgB64) throws org.json.JSONException {
        JSONArray a = new JSONArray();
        if (imgB64 != null) a.put(new JSONObject().put("inline_data", new JSONObject().put("mime_type", "image/jpeg").put("data", imgB64)));
        return a.put(new JSONObject().put("text", prompt));
    }

    private static String readAll(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] chunk = new byte[8192]; int n;
        while ((n = in.read(chunk)) > 0) bo.write(chunk, 0, n);
        return bo.toString("UTF-8");
    }

    static class MaxScroll extends ScrollView {
        int max; MaxScroll(Context c, int max) { super(c); this.max = max; }
        @Override protected void onMeasure(int w, int h) { super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST)); }
    }

    private void removePanel() { if (panel != null) { try { wm.removeView(panel); } catch (Exception ignored) { } panel = null; } }

    private TextView label(String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(this); tv.setText(text); tv.setTextSize(sp); tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private static String money(double v) { return (v < 0 ? "-$" : "$") + (Math.abs(v) >= 100 ? String.valueOf(Math.round(Math.abs(v))) : String.format(Locale.US, "%.2f", Math.abs(v))); }

    /** Card at the bottom of the screen: what's in the listing, what each part sells for, and the part-out profit. */
    private void showPanel(Breakdown b, String status, int unused) {
        removePanel();
        float d = getResources().getDisplayMetrics().density;
        int dim = Color.parseColor("#b9b3cc");
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (14 * d); box.setPadding(pad, (int) (10 * d), pad, pad);
        GradientDrawable bg = new GradientDrawable(); bg.setColor(Color.parseColor("#F2161226")); bg.setCornerRadius(16 * d);
        bg.setStroke((int) (1.5f * d), Color.parseColor("#a78bfa")); box.setBackground(bg);

        LinearLayout head = new LinearLayout(this); head.setOrientation(LinearLayout.HORIZONTAL); head.setGravity(Gravity.CENTER_VERTICAL);
        TextView ttl = label(b == null ? "Scoutora" : "What's in this listing", 15, Color.WHITE, true);
        head.addView(ttl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView x = label("✕", 18, dim, true); x.setPadding((int) (12 * d), (int) (4 * d), (int) (4 * d), (int) (4 * d));
        x.setOnClickListener(v -> removePanel()); head.addView(x);
        box.addView(head);

        if (b == null) {
            TextView st = label(status, 14, dim, false); st.setPadding(0, (int) (6 * d), 0, 0); box.addView(st);
        } else {
            boolean anyPrice = b.total > 0;
            TextView sum = label(anyPrice ? "Part-out value " + money(b.total) + "  ·  asking " + money(b.asking) : "No eBay prices found for these parts", 14, Color.WHITE, true);
            sum.setPadding(0, (int) (6 * d), 0, 0); box.addView(sum);
            if (anyPrice) {
                int col = b.profit >= Math.max(10, b.asking * 0.3) ? Color.parseColor("#4ade80") : b.profit > 0 ? Color.parseColor("#facc15") : Color.parseColor("#f87171");
                box.addView(label((b.profit >= 0 ? "+" : "") + money(b.profit) + " profit if you part it out (after " + Math.round(feePct) + "% fees and shipping)", 13, col, true));
            }
            if (!b.condition.isEmpty() || !b.notes.isEmpty()) {
                StringBuilder n = new StringBuilder();
                if (!b.condition.isEmpty()) n.append("Condition: ").append(b.condition);
                for (String s : b.notes) n.append(n.length() > 0 ? "\n" : "").append("• ").append(s);
                TextView nt = label(n.toString(), 13, Color.parseColor("#fde68a"), false); nt.setPadding(0, (int) (6 * d), 0, 0); box.addView(nt);
            }
            for (Part pt : b.parts) {
                LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, (int) (9 * d), 0, (int) (9 * d));
                String left = (pt.qty > 1 ? pt.qty + "× " : "") + pt.name + (Double.isNaN(pt.listed) ? "" : "  (listed " + money(pt.listed) + ")");
                TextView nm = label(left, 14, Color.WHITE, false);
                row.addView(nm, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
                TextView val = label(pt.est > 0 ? money(pt.est * pt.qty) + "  Sold ›" : "Sold ›", 14, pt.est > 0 ? Color.parseColor("#4ade80") : dim, true);
                val.setPadding((int) (10 * d), 0, 0, 0); row.addView(val);
                final String q = pt.name; row.setOnClickListener(v -> openSoldQuery(q));
                View line = new View(this); line.setBackgroundColor(Color.parseColor("#2a2540"));
                box.addView(line, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, (int) d)));
                box.addView(row);
            }
            TextView foot = label("Values are eBay asking prices × 85%. Tap a part for sold listings.", 11, dim, false);
            foot.setPadding(0, (int) (6 * d), 0, 0); box.addView(foot);
        }
        MaxScroll sv = new MaxScroll(this, (int) (height * 0.45f)); sv.addView(box);
        WindowManager.LayoutParams p = params(width - (int) (20 * d), WindowManager.LayoutParams.WRAP_CONTENT, 0);
        p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL; p.y = (int) (70 * d);
        try { wm.addView(sv, p); panel = sv; } catch (Exception ignored) { }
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

    private void openSold(Tag t) { if (t.query != null) openSoldQuery(t.query); }

    private void openSoldQuery(String query) {
        try {
            String q = query.replaceAll("(\\.\\.\\.|…)$", "").replaceAll("[^A-Za-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
            String[] w = q.split(" ");
            q = String.join(" ", java.util.Arrays.copyOf(w, Math.min(w.length, 9)));
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.ebay.com/sch/i.html?_nkw=" + URLEncoder.encode(q, "UTF-8")
                    + "&LH_Sold=1&LH_Complete=1&_sop=13"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) { Toast.makeText(this, "Couldn't open eBay", Toast.LENGTH_SHORT).show(); }
    }

    // words every product in a category shares: they can't tell two Pokémon boxes apart, so they don't count
    static final Set<String> GENERIC = new HashSet<>(java.util.Arrays.asList(("the and for new with pokemon tcg trading card cards game premium collection box boxes elite trainer etb booster bundle pack packs "
            + "blister tin tins set sealed english scarlet violet sword shield edition special deluxe ultra ex gx vmax vstar figure mini display case kit "
            + "official authentic brand nib nwt nwb size men mens women womens").split(" ")));

    static Set<String> words(String s) {
        Set<String> out = new HashSet<>();
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        for (String w : n.toLowerCase(Locale.US).replaceAll("[^a-z0-9 ]", " ").split("\\s+"))
            if ((w.length() > 2 || w.matches("\\d+")) && !GENERIC.contains(w)) out.add(w);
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
        removePanel();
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
