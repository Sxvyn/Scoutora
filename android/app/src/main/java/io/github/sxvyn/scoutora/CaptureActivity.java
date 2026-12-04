package io.github.sxvyn.scoutora;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

/** Asks Android for screen-reading permission (the system dialog), then starts the overlay and opens Marketplace. */
public class CaptureActivity extends Activity {
    private static final int REQ = 11;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ && result == RESULT_OK && data != null) {
            Intent svc = new Intent(this, OverlayService.class).putExtra("code", result).putExtra("data", data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
            Intent fb = getPackageManager().getLaunchIntentForPackage("com.facebook.katana");
            if (fb == null) fb = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.facebook.com/marketplace/"));
            try { startActivity(fb); } catch (Exception ignored) { }
        } else {
            Toast.makeText(this, "Overlay needs screen access to read listings.", Toast.LENGTH_LONG).show();
        }
        finish();
    }
}
