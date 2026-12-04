package io.github.sxvyn.scoutora;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Keeps a connection open to your private alert topic and shows each restock or deal as a Scoutora notification.
 * The topic is filled by your Cloudflare worker (Best Buy restocks, eBay deals, test alerts).
 */
public class AlertService extends Service {
    static final String PREFS = "alerts", LISTEN = "listen", ALERTS = "alerts_v1";
    static volatile boolean running = false;
    private volatile boolean stop = false;
    private Thread worker;
    private HttpURLConnection conn;

    static void start(Context c, String topic) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("topic", topic).putBoolean("on", true).apply();
        Intent i = new Intent(c, AlertService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    static void stop(Context c) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("on", false).apply();
        c.stopService(new Intent(c, AlertService.class));
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        channels();
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, LISTEN)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("Scoutora is watching for restocks")
                .setContentText("You'll get an alert here when something comes back in stock.")
                .setContentIntent(pi).setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(11, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
        else startForeground(11, n);
        running = true;
        if (worker == null || !worker.isAlive()) { stop = false; worker = new Thread(this::loop, "scoutora-alerts"); worker.start(); }
        return START_STICKY;
    }

    private void channels() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(LISTEN, "Watching for restocks", NotificationManager.IMPORTANCE_MIN));
        NotificationChannel a = new NotificationChannel(ALERTS, "Restock and deal alerts", NotificationManager.IMPORTANCE_HIGH);
        a.enableVibration(true);
        nm.createNotificationChannel(a);
    }

    private void loop() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        int wait = 3;
        while (!stop) {
            String topic = p.getString("topic", "");
            if (topic.isEmpty()) { stopSelf(); return; }
            String since = p.getString("since", "");
            try {
                URL u = new URL("https://ntfy.sh/" + topic + "/json" + (since.isEmpty() ? "" : "?since=" + since));
                conn = (HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(15000); conn.setReadTimeout(90000);   // ntfy sends a keepalive about every 45 s
                BufferedReader in = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                wait = 3;
                String line;
                while (!stop && (line = in.readLine()) != null) {
                    JSONObject m = new JSONObject(line);
                    if (!"message".equals(m.optString("event"))) continue;
                    p.edit().putString("since", m.optString("id")).apply();
                    show(m.optString("title", "Scoutora"), m.optString("message", ""), m.optString("click", ""), m.optString("id").hashCode());
                }
            } catch (Exception ignored) {
            } finally { if (conn != null) conn.disconnect(); }
            if (stop) break;
            try { Thread.sleep(wait * 1000L); } catch (InterruptedException e) { break; }
            wait = Math.min(wait * 2, 60);
        }
    }

    private void show(String title, String msg, String click, int id) {
        Intent i = click.startsWith("http") ? new Intent(Intent.ACTION_VIEW, Uri.parse(click)) : new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, id, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, ALERTS)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title).setContentText(msg)
                .setStyle(new Notification.BigTextStyle().bigText(msg))
                .setContentIntent(pi).setAutoCancel(true).build();
        getSystemService(NotificationManager.class).notify(id, n);
    }

    @Override public void onDestroy() {
        stop = true; running = false;
        if (worker != null) worker.interrupt();
        new Thread(() -> { try { if (conn != null) conn.disconnect(); } catch (Exception ignored) { } }).start();
        super.onDestroy();
    }
}
