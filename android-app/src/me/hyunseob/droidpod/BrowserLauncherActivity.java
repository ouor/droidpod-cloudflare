package me.hyunseob.droidpod;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Toast;

/** Public launcher only. Never forward a caller's intent, even on a warm launch. */
public final class BrowserLauncherActivity extends Activity {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        int reason = BrowserDisplay.launchBlockReason(this);
        if (reason == 0) BrowserActivity.open(this);
        else Toast.makeText(this, reason, Toast.LENGTH_SHORT).show();
        finish();
    }
}
