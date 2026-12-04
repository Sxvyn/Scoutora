package io.github.sxvyn.scoutora;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Turns restock alerts back on after the phone restarts, if they were on. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())) return;
        String topic = c.getSharedPreferences(AlertService.PREFS, Context.MODE_PRIVATE).getString("topic", "");
        boolean on = c.getSharedPreferences(AlertService.PREFS, Context.MODE_PRIVATE).getBoolean("on", false);
        if (on && !topic.isEmpty()) try { AlertService.start(c, topic); } catch (Exception ignored) { }
    }
}
