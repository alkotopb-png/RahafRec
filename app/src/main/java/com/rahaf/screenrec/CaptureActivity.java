package com.rahaf.screenrec;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

public class CaptureActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(m.createScreenCaptureIntent(), 7);
    }

    @Override protected void onActivityResult(int req, int code, Intent data) {
        if (req == 7 && code == RESULT_OK) {
            SharedPreferences sp = getSharedPreferences("s", 0);
            startForegroundService(new Intent(this, RecorderService.class)
                    .putExtra("code", code).putExtra("data", data)
                    .putExtra("cap", sp.getInt("cap", 0)).putExtra("fps", sp.getInt("fps", 60))
                    .putExtra("br", sp.getInt("br", 24)).putExtra("audio", sp.getInt("audio", 0))
                    .putExtra("land", sp.getBoolean("land", false)).putExtra("overlay", true));
        }
        finish();
    }
}
