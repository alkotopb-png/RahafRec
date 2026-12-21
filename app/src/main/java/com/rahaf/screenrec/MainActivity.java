package com.rahaf.screenrec;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.*;

public class MainActivity extends Activity {
    static final String[] RES = {"الأصلية", "2160 (4K)", "1440", "1080", "720"};
    static final int[] RES_V = {0, 2160, 1440, 1080, 720};
    static final String[] FPS = {"30", "60", "90"};
    static final String[] BR = {"8", "16", "24", "40", "60", "100"};
    static final String[] AUD = {"الصوت الداخلي", "المايك", "بدون صوت"};
    Spinner sRes, sFps, sBr, sAud;
    CheckBox land, ovl;
    Button btn;
    Handler h = new Handler(Looper.getMainLooper());

    Spinner spin(LinearLayout p, String label, String[] v, int def) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(this);
        t.setText(label); t.setTextColor(Color.WHITE); t.setTextSize(16);
        r.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        Spinner s = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, v);
        s.setAdapter(a); s.setSelection(def);
        r.addView(s, new LinearLayout.LayoutParams(0, -2, 1));
        p.addView(r);
        return s;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(48, 96, 48, 48);
        p.setBackgroundColor(Color.parseColor("#14141c"));
        TextView title = new TextView(this);
        title.setText("🎥 Rahaf Rec"); title.setTextColor(Color.WHITE); title.setTextSize(26);
        title.setGravity(Gravity.CENTER); title.setPadding(0, 0, 0, 48);
        p.addView(title);
        sRes = spin(p, "الدقة", RES, 0);
        sFps = spin(p, "الفريمات", FPS, 1);
        sBr = spin(p, "البت ريت (Mbps)", BR, 2);
        sAud = spin(p, "الصوت", AUD, 0);
        land = new CheckBox(this);
        land.setText("أفقي (للألعاب)"); land.setTextColor(Color.WHITE);
        p.addView(land);
        ovl = new CheckBox(this);
        ovl.setText("أزرار عائمة (إيقاف مؤقت / إيقاف)"); ovl.setTextColor(Color.WHITE); ovl.setChecked(true);
        p.addView(ovl);
        btn = new Button(this);
        btn.setTextSize(20); btn.setTextColor(Color.WHITE);
        btn.setOnClickListener(v -> toggle());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 220);
        lp.topMargin = 64;
        p.addView(btn, lp);
        Button idle = new Button(this);
        idle.setText("إظهار الزر العائم فقط");
        idle.setOnClickListener(v -> {
            if (!android.provider.Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "فعّل «العرض فوق التطبيقات» ثم اضغط مرة ثانية", Toast.LENGTH_LONG).show();
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + getPackageName())));
            } else { startService(new Intent(this, RecorderService.class).setAction("SHOWIDLE")); moveTaskToBack(true); }
        });
        p.addView(idle);
        TextView n = new TextView(this);
        n.setText("يُحفظ في المعرض: Movies/RahafRec\nاختر «الشاشة كاملة» عند ظهور الإذن.\nبعض التطبيقات تمنع التقاط صوتها الداخلي.");
        n.setTextColor(Color.GRAY); n.setPadding(0, 48, 0, 0);
        p.addView(n);
        setContentView(new ScrollView(this) {{ addView(p); setFillViewport(true); setBackgroundColor(Color.parseColor("#14141c")); }});
        tick();
    }

    void tick() {
        boolean r = RecorderService.running;
        btn.setText(r ? "⏹  إيقاف وحفظ" : "⏺  ابدأ التسجيل");
        btn.setBackgroundColor(Color.parseColor(r ? "#2f9e5a" : "#e53950"));
        h.postDelayed(this::tick, 500);
    }

    void toggle() {
        if (RecorderService.running) {
            startService(new Intent(this, RecorderService.class).setAction("STOP"));
            return;
        }
        if (ovl.isChecked() && !android.provider.Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "فعّل «العرض فوق التطبيقات» لـ Rahaf Rec ثم ارجع واضغط ابدأ", Toast.LENGTH_LONG).show();
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + getPackageName())));
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else ask();
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED && sAud.getSelectedItemPosition() != 2) {
            Toast.makeText(this, "اسمح بإذن الصوت أو اختر «بدون صوت»", Toast.LENGTH_LONG).show();
            return;
        }
        ask();
    }

    void ask() {
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(m.createScreenCaptureIntent(), 7);
    }

    @Override protected void onActivityResult(int req, int code, Intent data) {
        if (req != 7 || code != RESULT_OK) return;
        Intent i = new Intent(this, RecorderService.class)
                .putExtra("code", code).putExtra("data", data)
                .putExtra("cap", RES_V[sRes.getSelectedItemPosition()])
                .putExtra("fps", Integer.parseInt(FPS[sFps.getSelectedItemPosition()]))
                .putExtra("br", Integer.parseInt(BR[sBr.getSelectedItemPosition()]))
                .putExtra("audio", sAud.getSelectedItemPosition())
                .putExtra("land", land.isChecked())
                .putExtra("overlay", ovl.isChecked());
        getSharedPreferences("s", 0).edit()
                .putInt("cap", RES_V[sRes.getSelectedItemPosition()])
                .putInt("fps", Integer.parseInt(FPS[sFps.getSelectedItemPosition()]))
                .putInt("br", Integer.parseInt(BR[sBr.getSelectedItemPosition()]))
                .putInt("audio", sAud.getSelectedItemPosition())
                .putBoolean("land", land.isChecked()).apply();
        startForegroundService(i);
        moveTaskToBack(true);
    }
}
